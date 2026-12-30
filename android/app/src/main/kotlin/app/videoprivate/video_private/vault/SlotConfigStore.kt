package app.videoprivate.video_private.vault

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

class InvalidCurrentPasswordException : RuntimeException("Current password is invalid")

enum class StoreStatus {
    UNINITIALIZED,
    READY,
    CORRUPTED
}

enum class SpaceRole(val code: Byte) {
    REAL(1),
    DECOY(2);

    companion object {
        fun fromCode(code: Byte): SpaceRole? = entries.firstOrNull { it.code == code }
    }
}

data class StoreInspection(
    val status: StoreStatus,
    val displayName: String,
    val autoLockSeconds: Int
)

class UnlockedSlot(
    val slotIndex: Int,
    val role: SpaceRole,
    val spaceId: String,
    val vmk: ByteArray
) {
    fun wipe() {
        VaultCrypto.wipe(vmk)
    }
}

sealed class UnlockOutcome {
    data class Success(val slot: UnlockedSlot) : UnlockOutcome()
    data object InvalidCredentials : UnlockOutcome()
    data object Uninitialized : UnlockOutcome()
    data object Corrupted : UnlockOutcome()
}

class SlotConfigStore(
    private val noBackupRoot: File,
    private val kdf: Argon2Kdf = NativeArgon2Kdf()
) {
    private val vaultDir = File(noBackupRoot, "vault")
    private val spacesDir = File(noBackupRoot, "spaces")
    private val configFile = File(vaultDir, "slots.bin")
    private val tempFile = File(vaultDir, "slots.bin.tmp")

    private val lock = Any()

    fun inspect(): StoreInspection = synchronized(lock) {
        if (!configFile.exists()) {
            val hasExistingSpaces = spacesDir.exists() &&
                (spacesDir.listFiles()?.isNotEmpty() == true)
            return if (hasExistingSpaces) {
                StoreInspection(StoreStatus.CORRUPTED, "", 0)
            } else {
                StoreInspection(StoreStatus.UNINITIALIZED, "", 0)
            }
        }
        val parsed = runCatching { parseConfig(configFile.readBytes()) }.getOrNull()
            ?: return StoreInspection(StoreStatus.CORRUPTED, "", 0)
        // Best-effort cleanup of stale temp file when committed config is intact.
        if (tempFile.exists()) runCatching { tempFile.delete() }
        StoreInspection(StoreStatus.READY, parsed.displayName, parsed.autoLockSeconds)
    }

    fun initialize(displayName: String, password: CharArray): UnlockedSlot = synchronized(lock) {
        val current = inspect()
        if (current.status != StoreStatus.UNINITIALIZED) {
            throw IllegalStateException("Vault cannot be initialized in state: ${current.status}")
        }
        require(password.isNotEmpty()) { "Password must not be empty" }
        val normalizedName = normalizeDisplayName(displayName)
        val spaceUuid = UUID.randomUUID()
        val vmk = VaultCrypto.randomBytes(32)
        val slot0 = buildEncryptedSlot(
            slotIndex = 0,
            password = password,
            role = SpaceRole.REAL,
            spaceUuid = spaceUuid,
            vmk = vmk
        )
        val slot1 = buildPlaceholderSlot()
        val bytes = serializeConfig(
            displayName = normalizedName,
            autoLockSeconds = 0,
            slots = listOf(slot0, slot1)
        )
        writeAtomicAndVerify(
            bytes = bytes,
            verifyCandidate = { candidate ->
                val outcome = evaluateSlots(candidate, password)
                if (outcome !is UnlockOutcome.Success) {
                    throw IllegalStateException("Candidate verification failed")
                }
                try {
                    if (outcome.slot.slotIndex != 0 ||
                        outcome.slot.spaceId != spaceUuid.toString() ||
                        !outcome.slot.vmk.contentEquals(vmk)
                    ) {
                        throw IllegalStateException("Candidate VMK mismatch")
                    }
                } finally {
                    outcome.slot.wipe()
                }
            },
            beforeAtomicReplace = null
        )
        UnlockedSlot(0, SpaceRole.REAL, spaceUuid.toString(), vmk)
    }

    fun unlock(password: CharArray): UnlockOutcome = synchronized(lock) {
        val status = inspect().status
        if (status == StoreStatus.UNINITIALIZED) return UnlockOutcome.Uninitialized
        if (status == StoreStatus.CORRUPTED) return UnlockOutcome.Corrupted
        val parsed = runCatching { parseConfig(configFile.readBytes()) }.getOrNull()
            ?: return UnlockOutcome.Corrupted
        evaluateSlots(parsed, password)
    }

    fun changePassword(
        slotIndex: Int,
        currentPassword: CharArray,
        newPassword: CharArray,
        beforeAtomicReplace: (() -> Unit)? = null
    ) = synchronized(lock) {
        require(slotIndex in 0 until SLOT_COUNT) { "Invalid slotIndex: $slotIndex" }
        require(newPassword.isNotEmpty()) { "New password must not be empty" }
        val status = inspect().status
        if (status != StoreStatus.READY) {
            throw IllegalStateException("Vault is not ready: $status")
        }
        val existingBytes = configFile.readBytes()
        val existing = parseConfig(existingBytes)

        val currentOutcome = evaluateSlots(existing, currentPassword)
        if (currentOutcome !is UnlockOutcome.Success || currentOutcome.slot.slotIndex != slotIndex) {
            if (currentOutcome is UnlockOutcome.Success) currentOutcome.slot.wipe()
            throw InvalidCurrentPasswordException()
        }
        val unlocked = currentOutcome.slot
        try {
            // Reject duplicate password across the two slots.
            val otherCheck = evaluateSlots(existing, newPassword)
            if (otherCheck is UnlockOutcome.Success) {
                val otherSlotIndex = otherCheck.slot.slotIndex
                otherCheck.slot.wipe()
                if (otherSlotIndex != slotIndex) {
                    throw IllegalArgumentException("New password conflicts with the other space")
                }
            }

            val spaceUuid = UUID.fromString(unlocked.spaceId)
            val updatedSlot = buildEncryptedSlot(
                slotIndex = slotIndex,
                password = newPassword,
                role = unlocked.role,
                spaceUuid = spaceUuid,
                vmk = unlocked.vmk
            )
            val otherIndex = 1 - slotIndex
            val otherOriginalBytes = existing.slots[otherIndex].rawBytes.copyOf()
            val newSlots = existing.slots.toMutableList()
            newSlots[slotIndex] = updatedSlot

            val newBytes = serializeConfig(
                displayName = existing.displayName,
                autoLockSeconds = existing.autoLockSeconds,
                slots = newSlots
            )
            val samePassword = currentPassword.contentEquals(newPassword)
            writeAtomicAndVerify(
                bytes = newBytes,
                verifyCandidate = { candidate ->
                    if (!candidate.slots[otherIndex].rawBytes.contentEquals(otherOriginalBytes)) {
                        throw IllegalStateException("Other slot mutated unexpectedly")
                    }
                    val verifyNew = evaluateSlots(candidate, newPassword)
                    if (verifyNew !is UnlockOutcome.Success) {
                        throw IllegalStateException("New password failed verification")
                    }
                    try {
                        if (verifyNew.slot.slotIndex != slotIndex ||
                            verifyNew.slot.spaceId != unlocked.spaceId ||
                            !verifyNew.slot.vmk.contentEquals(unlocked.vmk)
                        ) {
                            throw IllegalStateException("Updated VMK mismatch")
                        }
                    } finally {
                        verifyNew.slot.wipe()
                    }
                    if (!samePassword) {
                        val verifyOld = evaluateSlots(candidate, currentPassword)
                        if (verifyOld is UnlockOutcome.Success) {
                            verifyOld.slot.wipe()
                            throw IllegalStateException("Old password still unlocks updated config")
                        }
                    }
                },
                beforeAtomicReplace = beforeAtomicReplace
            )
        } finally {
            unlocked.wipe()
        }
    }

    fun updateAutoLockSeconds(seconds: Int) = synchronized(lock) {
        require(seconds in ALLOWED_AUTO_LOCK_SECONDS) { "Unsupported auto-lock grace: $seconds" }
        if (inspect().status != StoreStatus.READY) {
            throw IllegalStateException("Vault is not ready")
        }
        val existing = parseConfig(configFile.readBytes())
        val updatedBytes = serializeConfig(
            displayName = existing.displayName,
            autoLockSeconds = seconds,
            slots = existing.slots
        )
        writeAtomicAndVerify(
            bytes = updatedBytes,
            verifyCandidate = { candidate ->
                if (candidate.autoLockSeconds != seconds) {
                    throw IllegalStateException("Auto-lock update verification failed")
                }
            },
            beforeAtomicReplace = null
        )
    }

    fun configureDecoyPassword(realPassword: CharArray, decoyPassword: CharArray) = synchronized(lock) {
        require(decoyPassword.isNotEmpty()) { "Decoy password must not be empty" }
        if (realPassword.contentEquals(decoyPassword)) {
            throw IllegalArgumentException("Decoy password must differ from primary password")
        }
        if (inspect().status != StoreStatus.READY) {
            throw IllegalStateException("Vault is not ready")
        }
        val existing = parseConfig(configFile.readBytes())
        val realOutcome = evaluateSlots(existing, realPassword)
        if (realOutcome !is UnlockOutcome.Success || realOutcome.slot.slotIndex != 0 || realOutcome.slot.role != SpaceRole.REAL) {
            if (realOutcome is UnlockOutcome.Success) realOutcome.slot.wipe()
            throw InvalidCurrentPasswordException()
        }
        val realSlot = realOutcome.slot
        val decoySpaceUuid = UUID.randomUUID()
        val decoyVmk = VaultCrypto.randomBytes(32)
        try {
            val slot0Original = existing.slots[0].rawBytes.copyOf()
            val slot1 = buildEncryptedSlot(
                slotIndex = 1,
                password = decoyPassword,
                role = SpaceRole.DECOY,
                spaceUuid = decoySpaceUuid,
                vmk = decoyVmk
            )
            val updatedBytes = serializeConfig(
                displayName = existing.displayName,
                autoLockSeconds = existing.autoLockSeconds,
                slots = listOf(existing.slots[0], slot1)
            )
            writeAtomicAndVerify(
                bytes = updatedBytes,
                verifyCandidate = { candidate ->
                    if (!candidate.slots[0].rawBytes.contentEquals(slot0Original)) {
                        throw IllegalStateException("Primary slot mutated unexpectedly")
                    }
                    val verifyReal = evaluateSlots(candidate, realPassword)
                    if (verifyReal !is UnlockOutcome.Success || !verifyReal.slot.vmk.contentEquals(realSlot.vmk)) {
                        if (verifyReal is UnlockOutcome.Success) verifyReal.slot.wipe()
                        throw IllegalStateException("Primary verification failed after decoy update")
                    }
                    verifyReal.slot.wipe()
                    val verifyDecoy = evaluateSlots(candidate, decoyPassword)
                    if (verifyDecoy !is UnlockOutcome.Success ||
                        verifyDecoy.slot.slotIndex != 1 ||
                        verifyDecoy.slot.role != SpaceRole.DECOY ||
                        !verifyDecoy.slot.vmk.contentEquals(decoyVmk)
                    ) {
                        if (verifyDecoy is UnlockOutcome.Success) verifyDecoy.slot.wipe()
                        throw IllegalStateException("Decoy verification failed")
                    }
                    verifyDecoy.slot.wipe()
                },
                beforeAtomicReplace = null
            )
        } finally {
            realSlot.wipe()
            VaultCrypto.wipe(decoyVmk)
        }
    }

    fun disableDecoySpace(realPassword: CharArray) = synchronized(lock) {
        if (inspect().status != StoreStatus.READY) {
            throw IllegalStateException("Vault is not ready")
        }
        val existing = parseConfig(configFile.readBytes())
        val realOutcome = evaluateSlots(existing, realPassword)
        if (realOutcome !is UnlockOutcome.Success || realOutcome.slot.slotIndex != 0 || realOutcome.slot.role != SpaceRole.REAL) {
            if (realOutcome is UnlockOutcome.Success) realOutcome.slot.wipe()
            throw InvalidCurrentPasswordException()
        }
        val realSlot = realOutcome.slot
        try {
            val slot0Original = existing.slots[0].rawBytes.copyOf()
            val placeholder = buildPlaceholderSlot()
            val updatedBytes = serializeConfig(
                displayName = existing.displayName,
                autoLockSeconds = existing.autoLockSeconds,
                slots = listOf(existing.slots[0], placeholder)
            )
            writeAtomicAndVerify(
                bytes = updatedBytes,
                verifyCandidate = { candidate ->
                    if (!candidate.slots[0].rawBytes.contentEquals(slot0Original)) {
                        throw IllegalStateException("Primary slot mutated unexpectedly")
                    }
                    val verifyReal = evaluateSlots(candidate, realPassword)
                    if (verifyReal !is UnlockOutcome.Success || !verifyReal.slot.vmk.contentEquals(realSlot.vmk)) {
                        if (verifyReal is UnlockOutcome.Success) verifyReal.slot.wipe()
                        throw IllegalStateException("Primary verification failed after disabling decoy")
                    }
                    verifyReal.slot.wipe()
                },
                beforeAtomicReplace = null
            )
        } finally {
            realSlot.wipe()
        }
    }

    private fun evaluateSlots(parsed: ParsedConfig, password: CharArray): UnlockOutcome {
        val matches = mutableListOf<UnlockedSlot>()
        for (slotIndex in 0 until SLOT_COUNT) {
            val slot = parsed.slots[slotIndex]
            val kek = kdf.deriveKey(
                password = password,
                salt = slot.salt,
                memoryKiB = slot.memoryKiB,
                iterations = slot.iterations,
                parallelism = slot.parallelism,
                hashLength = 32
            )
            try {
                val aad = slotAad(slotIndex, slot.salt, slot.memoryKiB, slot.iterations, slot.parallelism)
                val plaintext = runCatching {
                    VaultCrypto.aesGcmDecrypt(kek, slot.nonce, slot.ciphertext, aad)
                }.getOrNull()
                if (plaintext != null) {
                    val decoded = decodeSlotPayload(slotIndex, plaintext)
                    VaultCrypto.wipe(plaintext)
                    if (decoded != null) matches.add(decoded)
                }
            } finally {
                VaultCrypto.wipe(kek)
            }
        }
        return when (matches.size) {
            0 -> UnlockOutcome.InvalidCredentials
            1 -> UnlockOutcome.Success(matches[0])
            else -> {
                matches.forEach { it.wipe() }
                UnlockOutcome.Corrupted
            }
        }
    }

    private fun buildEncryptedSlot(
        slotIndex: Int,
        password: CharArray,
        role: SpaceRole,
        spaceUuid: UUID,
        vmk: ByteArray
    ): ParsedSlot {
        val salt = VaultCrypto.randomBytes(SALT_SIZE)
        val nonce = VaultCrypto.randomBytes(NONCE_SIZE)
        val memoryKiB = DEFAULT_MEMORY_KIB
        val iterations = DEFAULT_ITERATIONS
        val parallelism = DEFAULT_PARALLELISM
        val payload = encodeSlotPayload(role, spaceUuid, vmk)
        val kek = kdf.deriveKey(password, salt, memoryKiB, iterations, parallelism, 32)
        return try {
            val aad = slotAad(slotIndex, salt, memoryKiB, iterations, parallelism)
            val ciphertext = VaultCrypto.aesGcmEncrypt(kek, nonce, payload, aad)
            val raw = serializeSlot(salt, memoryKiB, iterations, parallelism, nonce, ciphertext)
            ParsedSlot(salt, memoryKiB, iterations, parallelism, nonce, ciphertext, raw)
        } finally {
            VaultCrypto.wipe(payload, kek)
        }
    }

    private fun buildPlaceholderSlot(): ParsedSlot {
        val salt = VaultCrypto.randomBytes(SALT_SIZE)
        val nonce = VaultCrypto.randomBytes(NONCE_SIZE)
        val ciphertext = VaultCrypto.randomBytes(CIPHERTEXT_SIZE)
        val raw = serializeSlot(
            salt,
            DEFAULT_MEMORY_KIB,
            DEFAULT_ITERATIONS,
            DEFAULT_PARALLELISM,
            nonce,
            ciphertext
        )
        return ParsedSlot(
            salt,
            DEFAULT_MEMORY_KIB,
            DEFAULT_ITERATIONS,
            DEFAULT_PARALLELISM,
            nonce,
            ciphertext,
            raw
        )
    }

    private fun encodeSlotPayload(role: SpaceRole, spaceUuid: UUID, vmk: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(PAYLOAD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(SLOT_MAGIC)
        buf.put(role.code)
        buf.put(ByteArray(3))
        buf.order(ByteOrder.BIG_ENDIAN)
        buf.putLong(spaceUuid.mostSignificantBits)
        buf.putLong(spaceUuid.leastSignificantBits)
        buf.put(vmk)
        buf.put(ByteArray(8))
        return buf.array()
    }

    private fun decodeSlotPayload(slotIndex: Int, plaintext: ByteArray): UnlockedSlot? {
        if (plaintext.size != PAYLOAD_SIZE) return null
        for (i in 0 until 4) {
            if (plaintext[i] != SLOT_MAGIC[i]) return null
        }
        val role = SpaceRole.fromCode(plaintext[4]) ?: return null
        val uuidBuf = ByteBuffer.wrap(plaintext, 8, 16).order(ByteOrder.BIG_ENDIAN)
        val uuid = UUID(uuidBuf.long, uuidBuf.long)
        val vmk = plaintext.copyOfRange(24, 56)
        return UnlockedSlot(slotIndex, role, uuid.toString(), vmk)
    }

    private fun slotAad(
        slotIndex: Int,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int
    ): ByteArray {
        val buf = ByteBuffer.allocate(4 + 2 + 1 + SALT_SIZE + 12).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(FILE_MAGIC)
        buf.putShort(VERSION.toShort())
        buf.put(slotIndex.toByte())
        buf.put(salt)
        buf.putInt(memoryKiB)
        buf.putInt(iterations)
        buf.putInt(parallelism)
        return buf.array()
    }

    private fun serializeSlot(
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        nonce: ByteArray,
        ciphertext: ByteArray
    ): ByteArray {
        val buf = ByteBuffer.allocate(SLOT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(salt)
        buf.putInt(memoryKiB)
        buf.putInt(iterations)
        buf.putInt(parallelism)
        buf.put(nonce)
        buf.put(ciphertext)
        return buf.array()
    }

    private fun serializeConfig(
        displayName: String,
        autoLockSeconds: Int,
        slots: List<ParsedSlot>
    ): ByteArray {
        require(slots.size == SLOT_COUNT)
        val nameBytes = displayName.toByteArray(StandardCharsets.UTF_8)
        require(nameBytes.size <= MAX_NAME_BYTES)
        val buf = ByteBuffer.allocate(FILE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(FILE_MAGIC)
        buf.putShort(VERSION.toShort())
        buf.putShort(nameBytes.size.toShort())
        val paddedName = ByteArray(MAX_NAME_BYTES)
        System.arraycopy(nameBytes, 0, paddedName, 0, nameBytes.size)
        buf.put(paddedName)
        buf.putInt(autoLockSeconds)
        buf.put(SLOT_COUNT.toByte())
        buf.put(ByteArray(3))
        for (slot in slots) {
            buf.put(slot.rawBytes)
        }
        return buf.array()
    }

    private fun parseConfig(bytes: ByteArray): ParsedConfig {
        require(bytes.size == FILE_SIZE) { "Invalid slot config size" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        require(magic.contentEquals(FILE_MAGIC)) { "Invalid magic" }
        val version = buf.short.toInt() and 0xFFFF
        require(version == VERSION) { "Unsupported version" }
        val nameLen = buf.short.toInt() and 0xFFFF
        require(nameLen in 0..MAX_NAME_BYTES) { "Invalid displayName length" }
        val paddedName = ByteArray(MAX_NAME_BYTES)
        buf.get(paddedName)
        val displayName = String(paddedName, 0, nameLen, StandardCharsets.UTF_8)
        val autoLockSeconds = buf.int
        require(autoLockSeconds in ALLOWED_AUTO_LOCK_SECONDS) { "Invalid autoLockSeconds" }
        val slotCount = buf.get().toInt() and 0xFF
        require(slotCount == SLOT_COUNT) { "Invalid slot count" }
        buf.position(buf.position() + 3) // reserved

        val slots = ArrayList<ParsedSlot>(SLOT_COUNT)
        for (i in 0 until SLOT_COUNT) {
            val start = buf.position()
            val salt = ByteArray(SALT_SIZE)
            buf.get(salt)
            val memoryKiB = buf.int
            val iterations = buf.int
            val parallelism = buf.int
            require(memoryKiB > 0 && iterations > 0 && parallelism > 0) { "Invalid KDF params" }
            val nonce = ByteArray(NONCE_SIZE)
            buf.get(nonce)
            val ciphertext = ByteArray(CIPHERTEXT_SIZE)
            buf.get(ciphertext)
            val raw = bytes.copyOfRange(start, start + SLOT_SIZE)
            slots.add(ParsedSlot(salt, memoryKiB, iterations, parallelism, nonce, ciphertext, raw))
        }
        return ParsedConfig(displayName, autoLockSeconds, slots)
    }

    private fun writeAtomicAndVerify(
        bytes: ByteArray,
        verifyCandidate: (ParsedConfig) -> Unit,
        beforeAtomicReplace: (() -> Unit)?
    ) {
        if (!vaultDir.exists() && !vaultDir.mkdirs()) {
            throw IllegalStateException("Cannot create vault config directory")
        }
        RandomAccessFile(tempFile, "rw").use { raf ->
            raf.setLength(0)
            raf.write(bytes)
            raf.fd.sync()
        }
        val rereadTemp = parseConfig(tempFile.readBytes())
        verifyCandidate(rereadTemp)

        beforeAtomicReplace?.invoke()

        try {
            Files.move(
                tempFile.toPath(),
                configFile.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: Exception) {
            Files.move(
                tempFile.toPath(),
                configFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
        syncDirectory(vaultDir)

        // Final verification after commit.
        val rereadFinal = parseConfig(configFile.readBytes())
        verifyCandidate(rereadFinal)
    }

    private fun syncDirectory(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        }
    }

    private fun normalizeDisplayName(raw: String): String {
        val trimmed = raw.trim().ifEmpty { "本地空间" }
        val bytes = trimmed.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= MAX_NAME_BYTES) return trimmed
        var end = trimmed.length
        while (end > 0 && trimmed.substring(0, end).toByteArray(StandardCharsets.UTF_8).size > MAX_NAME_BYTES) {
            end--
        }
        return trimmed.substring(0, end)
    }

    private data class ParsedConfig(
        val displayName: String,
        val autoLockSeconds: Int,
        val slots: List<ParsedSlot>
    )

    private data class ParsedSlot(
        val salt: ByteArray,
        val memoryKiB: Int,
        val iterations: Int,
        val parallelism: Int,
        val nonce: ByteArray,
        val ciphertext: ByteArray,
        val rawBytes: ByteArray
    )

    companion object {
        private val FILE_MAGIC = byteArrayOf('V'.code.toByte(), 'P'.code.toByte(), 'S'.code.toByte(), 'L'.code.toByte())
        private val SLOT_MAGIC = byteArrayOf('S'.code.toByte(), 'L'.code.toByte(), 'O'.code.toByte(), 'T'.code.toByte())
        const val VERSION = 1
        const val MAX_NAME_BYTES = 128
        const val SLOT_COUNT = 2
        const val SALT_SIZE = 16
        const val NONCE_SIZE = 12
        const val PAYLOAD_SIZE = 64
        const val TAG_SIZE = 16
        const val CIPHERTEXT_SIZE = PAYLOAD_SIZE + TAG_SIZE
        const val HEADER_SIZE = 4 + 2 + 2 + MAX_NAME_BYTES + 4 + 1 + 3 // 144
        const val SLOT_SIZE = SALT_SIZE + 12 + NONCE_SIZE + CIPHERTEXT_SIZE // 120
        const val FILE_SIZE = HEADER_SIZE + SLOT_COUNT * SLOT_SIZE // 384

        const val DEFAULT_MEMORY_KIB = 65536
        const val DEFAULT_ITERATIONS = 3
        const val DEFAULT_PARALLELISM = 1

        val ALLOWED_AUTO_LOCK_SECONDS = setOf(0, 30, 60, 300)
    }
}
