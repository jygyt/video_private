package app.videoprivate.video_private.vault

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class BiometricWrappedPayload(
    val slotIndex: Int,
    val role: SpaceRole,
    val spaceId: String,
    val vmk: ByteArray
) {
    fun wipe() {
        VaultCrypto.wipe(vmk)
    }
}

/**
 * Pure-JVM codec & atomic file store for the Keystore-wrapped biometric VMK blob.
 * Stored strictly under internal no_backup/vault/bio_wrap.bin. Never stores plaintext passwords.
 */
object BiometricBlobCodec {
    private val MAGIC = byteArrayOf('V'.code.toByte(), 'P'.code.toByte(), 'B'.code.toByte(), 'I'.code.toByte())
    private const val VERSION: Byte = 1
    private const val FILE_NAME = "bio_wrap.bin"

    fun blobFile(noBackupRoot: File): File = File(File(noBackupRoot, "vault"), FILE_NAME)

    fun hasBlob(noBackupRoot: File): Boolean = blobFile(noBackupRoot).let { it.isFile && it.length() > 24L }

    fun deleteBlob(noBackupRoot: File) {
        val f = blobFile(noBackupRoot)
        if (f.exists()) runCatching { f.delete() }
    }

    fun encodePlaintext(payload: BiometricWrappedPayload): ByteArray {
        require(payload.vmk.size == 32) { "VMK must be 32 bytes" }
        val spaceIdBytes = payload.spaceId.toByteArray(StandardCharsets.UTF_8)
        require(spaceIdBytes.size in 1..127) { "Invalid spaceId length" }
        val out = ByteArrayOutputStream(4 + spaceIdBytes.size + 32)
        out.write(VERSION.toInt())
        out.write(payload.slotIndex and 0xFF)
        out.write(if (payload.role == SpaceRole.DECOY) 1 else 0)
        out.write(spaceIdBytes.size and 0xFF)
        out.write(spaceIdBytes)
        out.write(payload.vmk)
        return out.toByteArray()
    }

    fun decodePlaintext(plain: ByteArray): BiometricWrappedPayload {
        if (plain.size < 4 + 1 + 32) throw IllegalArgumentException("Truncated biometric payload")
        if (plain[0] != VERSION) throw IllegalArgumentException("Unsupported biometric payload version")
        val slotIndex = plain[1].toInt() and 0xFF
        val role = if ((plain[2].toInt() and 0xFF) == 1) SpaceRole.DECOY else SpaceRole.REAL
        val idLen = plain[3].toInt() and 0xFF
        if (idLen <= 0 || plain.size != 4 + idLen + 32) {
            throw IllegalArgumentException("Malformed biometric payload length")
        }
        val spaceId = String(plain, 4, idLen, StandardCharsets.UTF_8)
        val vmk = plain.copyOfRange(4 + idLen, plain.size)
        return BiometricWrappedPayload(slotIndex, role, spaceId, vmk)
    }

    fun writeBlob(noBackupRoot: File, iv: ByteArray, ciphertextWithTag: ByteArray) {
        require(iv.size == 12) { "GCM IV must be 12 bytes" }
        require(ciphertextWithTag.size >= 16) { "Ciphertext too short" }
        val target = blobFile(noBackupRoot)
        val parent = target.parentFile ?: throw IllegalStateException("Missing vault dir")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("Cannot create vault dir")
        val tmp = File(parent, "$FILE_NAME.tmp")
        val header = ByteBuffer.allocate(6).put(MAGIC).put(VERSION).put(iv.size.toByte()).array()
        FileOutputStream(tmp).use { out ->
            out.write(header)
            out.write(iv)
            out.write(ciphertextWithTag)
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun readBlob(noBackupRoot: File): Pair<ByteArray, ByteArray> {
        val bytes = blobFile(noBackupRoot).readBytes()
        if (bytes.size < 6 + 12 + 16) throw IllegalArgumentException("Corrupted biometric blob")
        for (i in 0 until 4) {
            if (bytes[i] != MAGIC[i]) throw IllegalArgumentException("Invalid biometric blob magic")
        }
        if (bytes[4] != VERSION) throw IllegalArgumentException("Unsupported biometric blob version")
        val ivLen = bytes[5].toInt() and 0xFF
        if (ivLen != 12 || bytes.size < 6 + ivLen + 16) {
            throw IllegalArgumentException("Invalid biometric blob IV")
        }
        val iv = bytes.copyOfRange(6, 6 + ivLen)
        val cipher = bytes.copyOfRange(6 + ivLen, bytes.size)
        return iv to cipher
    }
}

/**
 * Hardware-backed Android Keystore + Framework BiometricPrompt (API 28+).
 * Works directly with FlutterActivity (no FragmentActivity dependency).
 */
class AndroidBiometricGate(private val noBackupRoot: File) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "vp_bio_wrap_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }

    fun isAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bm = context.getSystemService(BiometricManager::class.java) ?: return false
            bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                BiometricManager.BIOMETRIC_SUCCESS
        } else {
            val pm = context.packageManager
            pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    pm.hasSystemFeature(PackageManager.FEATURE_FACE))
        }
    }

    fun isEnabled(context: Context): Boolean {
        if (!isAvailable(context) || !BiometricBlobCodec.hasBlob(noBackupRoot)) return false
        return runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            ks.containsAlias(KEY_ALIAS)
        }.getOrDefault(false)
    }

    fun clearAll() {
        BiometricBlobCodec.deleteBlob(noBackupRoot)
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS)
        }
    }

    fun authenticateAndWrap(
        activity: Activity,
        payload: BiometricWrappedPayload,
        onResult: (Result<Unit>) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isAvailable(activity)) {
            payload.wipe()
            onResult(Result.failure(UnsupportedOperationException("Biometric unavailable")))
            return
        }
        val cipher = try {
            val key = generateHardwareKey()
            Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
        } catch (e: Exception) {
            payload.wipe()
            clearAll()
            onResult(Result.failure(e))
            return
        }
        showPrompt(
            activity = activity,
            title = "启用生物识别快捷解锁",
            subtitle = "验证指纹或面容以将当前空间绑定至硬件密钥",
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                val plain = BiometricBlobCodec.encodePlaintext(payload)
                try {
                    val ct = authedCipher.doFinal(plain)
                    BiometricBlobCodec.writeBlob(noBackupRoot, authedCipher.iv, ct)
                    onResult(Result.success(Unit))
                } catch (e: Exception) {
                    clearAll()
                    onResult(Result.failure(e))
                } finally {
                    VaultCrypto.wipe(plain)
                    payload.wipe()
                }
            },
            onFailed = { err ->
                payload.wipe()
                onResult(Result.failure(err))
            }
        )
    }

    fun authenticateAndUnwrap(
        activity: Activity,
        onResult: (Result<BiometricWrappedPayload>) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isEnabled(activity)) {
            onResult(Result.failure(IllegalStateException("biometric_disabled")))
            return
        }
        val iv: ByteArray
        val ciphertext: ByteArray
        val cipher: Cipher
        try {
            val pair = BiometricBlobCodec.readBlob(noBackupRoot)
            iv = pair.first
            ciphertext = pair.second
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val key = ks.getKey(KEY_ALIAS, null) as? SecretKey
                ?: throw KeyPermanentlyInvalidatedException("Biometric key missing")
            cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            }
        } catch (e: KeyPermanentlyInvalidatedException) {
            clearAll()
            onResult(Result.failure(IllegalStateException("biometric_invalidated", e)))
            return
        } catch (e: Exception) {
            clearAll()
            onResult(Result.failure(IllegalStateException("biometric_invalidated", e)))
            return
        }

        showPrompt(
            activity = activity,
            title = "解锁 Video Private",
            subtitle = "验证指纹或面容以进入本地空间",
            cipher = cipher,
            onAuthenticated = { authedCipher ->
                var plain: ByteArray? = null
                try {
                    plain = authedCipher.doFinal(ciphertext)
                    val payload = BiometricBlobCodec.decodePlaintext(plain)
                    onResult(Result.success(payload))
                } catch (e: Exception) {
                    clearAll()
                    onResult(Result.failure(IllegalStateException("biometric_invalidated", e)))
                } finally {
                    VaultCrypto.wipe(plain)
                }
            },
            onFailed = { err -> onResult(Result.failure(err)) }
        )
    }

    private fun generateHardwareKey(): SecretKey {
        clearAll()
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        keyGen.init(builder.build())
        return keyGen.generateKey()
    }

    private fun showPrompt(
        activity: Activity,
        title: String,
        subtitle: String,
        cipher: Cipher,
        onAuthenticated: (Cipher) -> Unit,
        onFailed: (Throwable) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            onFailed(UnsupportedOperationException("Biometric requires API 28+"))
            return
        }
        val cancel = CancellationSignal()
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButton("改用密码", activity.mainExecutor) { _, _ ->
                onFailed(IllegalStateException("biometric_cancelled"))
            }
            .build()
        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            cancel,
            activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher
                    if (c != null) onAuthenticated(c)
                    else onFailed(IllegalStateException("biometric_error"))
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    val code = if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                    ) {
                        "biometric_cancelled"
                    } else {
                        "biometric_error"
                    }
                    onFailed(IllegalStateException(code))
                }
            }
        )
    }
}
