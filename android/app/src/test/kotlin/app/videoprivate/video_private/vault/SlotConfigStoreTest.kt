package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

private class CountingBcArgon2Kdf(
    private val memoryOverrideKiB: Int = 1024,
    private val iterationsOverride: Int = 1
) : Argon2Kdf {
    var calls: Int = 0
        private set

    override fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        hashLength: Int
    ): ByteArray {
        calls++
        val byteBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password))
        val pwdBytes = ByteArray(byteBuf.remaining())
        byteBuf.get(pwdBytes)
        try {
            val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt)
                .withMemoryAsKB(memoryOverrideKiB)
                .withIterations(iterationsOverride)
                .withParallelism(parallelism)
                .build()
            val out = ByteArray(hashLength)
            val gen = Argon2BytesGenerator()
            gen.init(params)
            gen.generateBytes(pwdBytes, out)
            return out
        } finally {
            VaultCrypto.wipe(pwdBytes)
        }
    }
}

class SlotConfigStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun hkdfSha256MatchesRfc5869Vector1() {
        val ikm = hex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hex("000102030405060708090a0b0c")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")
        val expected = hex(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865"
        )
        val actual = VaultCrypto.hkdfSha256(ikm, info, 42, salt)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun aesGcmRejectsTamperedCiphertextAndAad() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val nonce = ByteArray(12) { (it + 5).toByte() }
        val aad = "slot-aad".toByteArray()
        val plain = "secret-vmk-payload".toByteArray()

        val cipher = VaultCrypto.aesGcmEncrypt(key, nonce, plain, aad)
        assertArrayEquals(plain, VaultCrypto.aesGcmDecrypt(key, nonce, cipher, aad))

        val badCipher = cipher.copyOf()
        badCipher[0] = (badCipher[0].toInt() xor 0x01).toByte()
        assertThrowsCrypto { VaultCrypto.aesGcmDecrypt(key, nonce, badCipher, aad) }

        val badAad = "slot-aad-x".toByteArray()
        assertThrowsCrypto { VaultCrypto.aesGcmDecrypt(key, nonce, cipher, badAad) }

        VaultCrypto.wipe(key)
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun initializeUnlockAndSequentialTwoSlotEvaluation() {
        val root = tempFolder.newFolder("no_backup_root")
        val kdf = CountingBcArgon2Kdf()
        val store = SlotConfigStore(root, kdf)

        assertEquals(StoreStatus.UNINITIALIZED, store.inspect().status)

        val init = store.initialize("我的私密影院", "CorrectHorseBattery99!".toCharArray())
        assertEquals(0, init.slotIndex)
        assertEquals(SpaceRole.REAL, init.role)
        assertEquals(32, init.vmk.size)
        assertTrue(init.vmk.any { it != 0.toByte() })

        val rawConfig = File(root, "vault/slots.bin").readBytes()
        assertEquals(SlotConfigStore.FILE_SIZE, rawConfig.size)
        assertFalse(String(rawConfig, StandardCharsets.ISO_8859_1).contains("CorrectHorseBattery99!"))

        val beforeUnlockCalls = kdf.calls
        val unlocked = store.unlock("CorrectHorseBattery99!".toCharArray())
        assertTrue(unlocked is UnlockOutcome.Success)
        val success = unlocked as UnlockOutcome.Success
        assertEquals(init.spaceId, success.slot.spaceId)
        assertArrayEquals(init.vmk, success.slot.vmk)
        // Both slots must be evaluated sequentially on every unlock.
        assertEquals(2, kdf.calls - beforeUnlockCalls)

        val beforeWrongCalls = kdf.calls
        val wrong = store.unlock("WrongPassword!".toCharArray())
        assertEquals(UnlockOutcome.InvalidCredentials, wrong)
        assertEquals(2, kdf.calls - beforeWrongCalls)
    }

    @Test
    fun changePasswordKeepsVmkAndSlot1IntactAndRecoversFromCrash() {
        val root = tempFolder.newFolder("no_backup_crash")
        val kdf = CountingBcArgon2Kdf()
        val store = SlotConfigStore(root, kdf)

        val init = store.initialize("本地空间", "OldStrongPass#1".toCharArray())
        val beforeBytes = File(root, "vault/slots.bin").readBytes()
        val slot1Before = beforeBytes.copyOfRange(
            SlotConfigStore.HEADER_SIZE + SlotConfigStore.SLOT_SIZE,
            SlotConfigStore.FILE_SIZE
        )

        // Crash right before atomic rename: old config must remain valid.
        var threw = false
        try {
            store.changePassword(
                slotIndex = 0,
                currentPassword = "OldStrongPass#1".toCharArray(),
                newPassword = "NewStrongPass#2".toCharArray(),
                beforeAtomicReplace = { throw IllegalStateException("simulated power loss") }
            )
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        val stillOld = store.unlock("OldStrongPass#1".toCharArray()) as UnlockOutcome.Success
        assertArrayEquals(init.vmk, stillOld.slot.vmk)
        assertEquals(UnlockOutcome.InvalidCredentials, store.unlock("NewStrongPass#2".toCharArray()))

        // Successful atomic update.
        store.changePassword(
            slotIndex = 0,
            currentPassword = "OldStrongPass#1".toCharArray(),
            newPassword = "NewStrongPass#2".toCharArray()
        )
        assertEquals(UnlockOutcome.InvalidCredentials, store.unlock("OldStrongPass#1".toCharArray()))
        val withNew = store.unlock("NewStrongPass#2".toCharArray()) as UnlockOutcome.Success
        assertEquals(init.spaceId, withNew.slot.spaceId)
        assertArrayEquals(init.vmk, withNew.slot.vmk)

        val afterBytes = File(root, "vault/slots.bin").readBytes()
        val slot1After = afterBytes.copyOfRange(
            SlotConfigStore.HEADER_SIZE + SlotConfigStore.SLOT_SIZE,
            SlotConfigStore.FILE_SIZE
        )
        assertArrayEquals(slot1Before, slot1After)
        assertNotEquals(
            beforeBytes.copyOfRange(SlotConfigStore.HEADER_SIZE, SlotConfigStore.HEADER_SIZE + 16).toList(),
            afterBytes.copyOfRange(SlotConfigStore.HEADER_SIZE, SlotConfigStore.HEADER_SIZE + 16).toList()
        )
    }

    @Test
    fun corruptedOrMissingConfigRefusesToOverwriteExistingSpaces() {
        val root = tempFolder.newFolder("no_backup_corrupt")
        val kdf = CountingBcArgon2Kdf()
        val store = SlotConfigStore(root, kdf)

        val init = store.initialize("本地空间", "MasterPass!88".toCharArray())
        File(root, "spaces/${init.spaceId}").mkdirs()

        // Corrupt slots.bin magic bytes.
        val configFile = File(root, "vault/slots.bin")
        val bytes = configFile.readBytes()
        bytes[0] = 'X'.code.toByte()
        configFile.writeBytes(bytes)

        assertEquals(StoreStatus.CORRUPTED, store.inspect().status)
        assertEquals(UnlockOutcome.Corrupted, store.unlock("MasterPass!88".toCharArray()))

        var refused = false
        try {
            store.initialize("覆盖空间", "AnotherPass!99".toCharArray())
        } catch (_: IllegalStateException) {
            refused = true
        }
        assertTrue(refused)

        // Even if slots.bin is deleted while spaces/ exists, refuse re-init.
        assertTrue(configFile.delete())
        assertEquals(StoreStatus.CORRUPTED, store.inspect().status)
    }

    @Test
    fun autoLockGracePersistsInSlotConfigAndValidatesAllowedValues() {
        val root = tempFolder.newFolder("no_backup_grace")
        val kdf = CountingBcArgon2Kdf()
        val store = SlotConfigStore(root, kdf)

        store.initialize("影院", "PassWord!2026".toCharArray())
        assertEquals(0, store.inspect().autoLockSeconds)

        store.updateAutoLockSeconds(60)
        assertEquals(60, store.inspect().autoLockSeconds)

        var rejected = false
        try {
            store.updateAutoLockSeconds(15)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun androidManifestAndSourcesEnforceBackupExclusionAndNoExternalVaultStorage() {
        val appDir = findAndroidAppDir()
        val manifest = File(appDir, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(manifest.contains("""android:usesCleartextTraffic="false""""))
        assertTrue(manifest.contains("""android:networkSecurityConfig="@xml/network_security_config""""))
        assertTrue(manifest.contains("""android.permission.INTERNET"""))
        assertFalse(manifest.contains("<provider"))

        val netSecXml = File(appDir, "src/main/res/xml/network_security_config.xml").readText()
        assertTrue(netSecXml.contains("""<base-config cleartextTrafficPermitted="false" />"""))
        assertTrue(netSecXml.contains("""<domain includeSubdomains="false">127.0.0.1</domain>"""))

        val singleItemSql = SqlCipherSpaceDatabase.buildQueryItemsSql(
            "WHERE id = ? AND status = 'COMMITTED'",
            limit = 1
        )
        assertTrue(singleItemSql.indexOf("ORDER BY created_at DESC") < singleItemSql.indexOf("LIMIT 1"))

        val backupXml = File(appDir, "src/main/res/xml/backup_rules.xml").readText()
        val extractXml = File(appDir, "src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(backupXml.contains("""<exclude domain="root" path="." />"""))
        assertTrue(extractXml.contains("""<cloud-backup>"""))
        assertTrue(extractXml.contains("""<device-transfer>"""))

        val kotlinSources = File(appDir, "src/main/kotlin").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        for (src in kotlinSources) {
            val content = src.readText()
            assertFalse("External files dir forbidden in ${src.name}", content.contains("getExternalFilesDir"))
            assertFalse("External cache dir forbidden in ${src.name}", content.contains("getExternalCacheDir"))
            assertFalse("SharedPreferences forbidden in ${src.name}", content.contains("getSharedPreferences"))
            assertFalse("MediaStore trash API forbidden in ${src.name}", content.contains("createTrashRequest"))
        }
    }

    private fun findAndroidAppDir(): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        if (File(dir, "src/main/AndroidManifest.xml").exists()) return dir
        if (File(dir, "android/app/src/main/AndroidManifest.xml").exists()) return File(dir, "android/app")
        if (File(dir, "app/src/main/AndroidManifest.xml").exists()) return File(dir, "app")
        throw IllegalStateException("Cannot locate android/app from ${dir.absolutePath}")
    }

    private fun assertThrowsCrypto(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("Expected crypto failure", threw)
    }

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
