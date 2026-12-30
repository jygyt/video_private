package app.videoprivate.video_private.vault

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class UnlockOutcomeKind {
    SUCCESS,
    INVALID,
    UNINITIALIZED,
    CORRUPTED
}

data class VaultSnapshot(
    val storeStatus: StoreStatus,
    val displayName: String,
    val autoLockSeconds: Int,
    val locked: Boolean,
    val sessionId: String?,
    val role: SpaceRole?
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "status" to storeStatus.name.lowercase(),
        "displayName" to displayName,
        "autoLockSeconds" to autoLockSeconds,
        "locked" to locked,
        "sessionId" to sessionId,
        "role" to role?.name?.lowercase()
    )
}

data class UnlockResponse(
    val outcome: UnlockOutcomeKind,
    val snapshot: VaultSnapshot
)

data class PlaybackGrant(
    val itemId: String,
    val streamId: String,
    val media3Uri: String,
    val media3Subtitles: List<Map<String, Any?>>,
    val mpvUrl: String,
    val mpvToken: String,
    val mpvSubtitles: List<Map<String, Any?>>,
    val name: String,
    val ext: String,
    val mime: String,
    val plaintextSize: Long,
    val durationMs: Long
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "itemId" to itemId,
        "streamId" to streamId,
        "media3Uri" to media3Uri,
        "media3Subtitles" to media3Subtitles,
        "mpvUrl" to mpvUrl,
        "mpvToken" to mpvToken,
        "mpvSubtitles" to mpvSubtitles,
        "name" to name,
        "ext" to ext,
        "mime" to mime,
        "size" to plaintextSize,
        "durationMs" to durationMs
    )
}

data class ExportResult(
    val exportedSize: Long,
    val sha256Hex: String,
    val readbackVerified: Boolean
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "exportedSize" to exportedSize,
        "readbackVerified" to readbackVerified
    )
}

class VaultSessionManager(
    private val noBackupRoot: File,
    private val slotStore: SlotConfigStore = SlotConfigStore(noBackupRoot),
    private val dbOpener: VaultDatabaseOpener = { dbFile, dbKey ->
        SqlCipherSpaceDatabase.open(dbFile, dbKey)
    },
    private val delayHandler: (Long) -> Unit = { ms ->
        if (ms > 0) Thread.sleep(ms)
    }
) : Closeable {
    private class ActiveSession(
        val sessionId: String,
        val slotIndex: Int,
        val role: SpaceRole,
        val spaceId: String,
        val spaceDir: File,
        val vmk: ByteArray,
        val database: VaultSpaceDatabase
    ) {
        val activeReaders = ConcurrentHashMap.newKeySet<VprivReader>()
        val activeCancels = ConcurrentHashMap.newKeySet<AtomicBoolean>()

        fun closeAndWipe() {
            for (flag in activeCancels) flag.set(true)
            activeCancels.clear()
            for (reader in activeReaders) runCatching { reader.close() }
            activeReaders.clear()
            runCatching { database.closeAndCheckpoint() }
            VaultCrypto.wipe(vmk)
        }
    }

    private val lock = Any()
    private var active: ActiveSession? = null
    private var proxy: LocalMediaProxy? = null
    private var consecutiveFailures = 0

    fun status(): VaultSnapshot = synchronized(lock) {
        val inspection = slotStore.inspect()
        val session = active
        VaultSnapshot(
            storeStatus = inspection.status,
            displayName = inspection.displayName,
            autoLockSeconds = inspection.autoLockSeconds,
            locked = session == null,
            sessionId = session?.sessionId,
            role = session?.role
        )
    }

    fun setup(displayName: String, password: CharArray): VaultSnapshot {
        return try {
            synchronized(lock) {
                lockLocked()
                val unlocked = slotStore.initialize(displayName, password)
                try {
                    activateUnlockedSlot(unlocked)
                } catch (e: Exception) {
                    unlocked.wipe()
                    throw e
                }
                consecutiveFailures = 0
                status()
            }
        } finally {
            VaultCrypto.wipe(password)
        }
    }

    fun unlock(password: CharArray): UnlockResponse {
        var delayMs = 0L
        val response: UnlockResponse
        try {
            synchronized(lock) {
                lockLocked()
                when (val outcome = slotStore.unlock(password)) {
                    is UnlockOutcome.Success -> {
                        try {
                            activateUnlockedSlot(outcome.slot)
                        } catch (e: Exception) {
                            outcome.slot.wipe()
                            throw e
                        }
                        consecutiveFailures = 0
                        response = UnlockResponse(UnlockOutcomeKind.SUCCESS, status())
                    }
                    UnlockOutcome.InvalidCredentials -> {
                        consecutiveFailures++
                        delayMs = FAILURE_BACKOFF_MS[
                            (consecutiveFailures - 1).coerceAtMost(FAILURE_BACKOFF_MS.lastIndex)
                        ]
                        response = UnlockResponse(UnlockOutcomeKind.INVALID, status())
                    }
                    UnlockOutcome.Uninitialized -> {
                        response = UnlockResponse(UnlockOutcomeKind.UNINITIALIZED, status())
                    }
                    UnlockOutcome.Corrupted -> {
                        response = UnlockResponse(UnlockOutcomeKind.CORRUPTED, status())
                    }
                }
            }
        } finally {
            VaultCrypto.wipe(password)
        }
        if (delayMs > 0) delayHandler(delayMs)
        return response
    }

    fun changePassword(
        sessionId: String,
        currentPassword: CharArray,
        newPassword: CharArray
    ): VaultSnapshot {
        return try {
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                slotStore.changePassword(session.slotIndex, currentPassword, newPassword)
                status()
            }
        } finally {
            VaultCrypto.wipe(currentPassword)
            VaultCrypto.wipe(newPassword)
        }
    }

    fun setAutoLockSeconds(sessionId: String, seconds: Int): VaultSnapshot = synchronized(lock) {
        requireSessionLocked(sessionId)
        slotStore.updateAutoLockSeconds(seconds)
        status()
    }

    fun lock(): VaultSnapshot = synchronized(lock) {
        lockLocked()
        status()
    }

    fun isSessionValid(sessionId: String): Boolean = synchronized(lock) {
        active?.sessionId == sessionId
    }

    fun saveHistory(sessionId: String, keyHash: String, positionMs: Long, durationMs: Long) =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.database.savePlaybackHistory(keyHash, positionMs, durationMs)
        }

    fun getHistory(sessionId: String, keyHash: String): Long = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.getPlaybackHistory(keyHash)
    }

    fun clearHistory(sessionId: String) = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.clearPlaybackHistory()
    }

    /**
     * Phase 1C copy-only import: streams encryption to an exclusive temp file inside the
     * internal space directory, performs full readback verification, atomically promotes
     * to <uuid>.vpriv, commits SQLCipher index, and re-opens the committed file to verify.
     * Never deletes or modifies the original source file.
     */
    fun importCopyOnly(
        sessionId: String,
        videoStream: InputStream,
        metadata: VprivWriteMeta,
        thumbnailBytes: ByteArray? = null,
        subtitles: List<VprivSubtitleInput> = emptyList(),
        cancelled: AtomicBoolean? = null
    ): VaultItemRecord {
        val jobId = UUID.randomUUID().toString()
        val fileUuid = UUID.randomUUID().toString()
        val itemId = UUID.randomUUID().toString()
        val opCancel = cancelled ?: AtomicBoolean(false)

        val spaceDir: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            spaceDir = session.spaceDir
            vmkCopy = session.vmk.copyOf()
            session.activeCancels.add(opCancel)
            session.database.upsertImportJob(jobId, fileUuid, "ENCRYPTING", null, null)
        }

        val tmpFile = File(spaceDir, "$fileUuid.vpriv.tmp")
        val finalFile = File(spaceDir, "$fileUuid.vpriv")
        try {
            val writeResult = VprivWriter.writeToFile(
                targetFile = tmpFile,
                vmk = vmkCopy,
                videoStream = videoStream,
                metadata = metadata,
                thumbnailBytes = thumbnailBytes,
                subtitles = subtitles,
                cancelled = opCancel
            )
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.upsertImportJob(
                    jobId,
                    fileUuid,
                    "VERIFYING",
                    writeResult.videoSha256Hex,
                    writeResult.plaintextSize
                )
            }

            // Full readback verification of header, thumbnail, subtitles, and every video chunk.
            val verified = VprivVerifier.verifyFullReadback(tmpFile, vmkCopy, writeResult, opCancel)
            if (opCancel.get()) throw VprivFormatException("Import cancelled")

            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.upsertImportJob(
                    jobId,
                    fileUuid,
                    "COMMITTING",
                    verified.videoSha256Hex,
                    verified.plaintextSize
                )
            }

            try {
                Files.move(
                    tmpFile.toPath(),
                    finalFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(tmpFile.toPath(), finalFile.toPath())
            }
            syncDirectory(spaceDir)

            val record = VaultItemRecord(
                id = itemId,
                fileUuid = fileUuid,
                displayName = verified.metadata.originalName,
                ext = verified.metadata.ext,
                mime = verified.metadata.mime,
                plaintextSize = verified.plaintextSize,
                durationMs = verified.metadata.durationMs,
                width = verified.metadata.width,
                height = verified.metadata.height,
                subtitleCount = verified.metadata.subtitles.size,
                hasThumbnail = verified.thumbnailSha256Hex != null,
                sha256Hex = verified.videoSha256Hex,
                createdAt = System.currentTimeMillis()
            )
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.commitVaultItem(jobId, record)
            }

            // Final post-commit open check.
            VprivReader.open(finalFile, vmkCopy).use { reader ->
                if (reader.plaintextSize != record.plaintextSize) {
                    throw VprivFormatException("Post-commit length check failed")
                }
            }
            return record
        } catch (e: Exception) {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            synchronized(lock) {
                val session = active
                if (session != null && session.sessionId == sessionId) {
                    runCatching {
                        session.database.upsertImportJob(jobId, fileUuid, "FAILED", null, null)
                    }
                }
            }
            throw e
        } finally {
            VaultCrypto.wipe(vmkCopy)
            synchronized(lock) {
                active?.activeCancels?.remove(opCancel)
            }
        }
    }

    fun listVaultItems(sessionId: String): List<VaultItemRecord> = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.listVaultItems()
    }

    fun getVaultItem(sessionId: String, itemId: String): VaultItemRecord = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.getVaultItem(itemId)
            ?: throw IllegalArgumentException("Vault item not found")
    }

    fun readThumbnail(sessionId: String, itemId: String): ByteArray? {
        val file: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val item = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            if (!item.hasThumbnail) return null
            file = File(session.spaceDir, "${item.fileUuid}.vpriv")
            vmkCopy = session.vmk.copyOf()
        }
        return try {
            VprivReader.open(file, vmkCopy).use { it.readThumbnail() }
        } finally {
            VaultCrypto.wipe(vmkCopy)
        }
    }

    fun readSubtitleBytes(sessionId: String, itemId: String, subIndex: Int): ByteArray {
        val file: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val item = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            file = File(session.spaceDir, "${item.fileUuid}.vpriv")
            vmkCopy = session.vmk.copyOf()
        }
        return try {
            VprivReader.open(file, vmkCopy).use { it.readSubtitle(subIndex) }
        } finally {
            VaultCrypto.wipe(vmkCopy)
        }
    }

    fun openDirectVprivReader(sessionId: String, itemId: String): VprivReader {
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val item = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            val file = File(session.spaceDir, "${item.fileUuid}.vpriv")
            val reader = VprivReader.open(file, session.vmk)
            session.activeReaders.add(reader)
            return reader
        }
    }

    fun releaseDirectVprivReader(reader: VprivReader) {
        synchronized(lock) {
            active?.activeReaders?.remove(reader)
        }
        runCatching { reader.close() }
    }

    fun createPlaybackGrant(sessionId: String, itemId: String): PlaybackGrant {
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val item = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            val file = File(session.spaceDir, "${item.fileUuid}.vpriv")
            val activeProxy = proxy ?: LocalMediaProxy().also { proxy = it }
            val reg = activeProxy.registerVprivStream(sessionId, file, session.vmk)
            val media3Subs = reg.subtitleEntries.mapIndexed { idx, entry ->
                mapOf(
                    "uri" to "vpriv-sub://$sessionId/$itemId/$idx",
                    "name" to entry.name,
                    "format" to entry.format,
                    "language" to entry.language
                )
            }
            val mpvSubs = reg.subtitleEntries.mapIndexed { idx, entry ->
                mapOf(
                    "url" to reg.subtitleUrls[idx],
                    "name" to entry.name,
                    "format" to entry.format,
                    "language" to entry.language
                )
            }
            return PlaybackGrant(
                itemId = item.id,
                streamId = reg.streamId,
                media3Uri = "vpriv://$sessionId/$itemId",
                media3Subtitles = media3Subs,
                mpvUrl = reg.videoUrl,
                mpvToken = reg.token,
                mpvSubtitles = mpvSubs,
                name = item.displayName,
                ext = item.ext,
                mime = item.mime,
                plaintextSize = item.plaintextSize,
                durationMs = item.durationMs
            )
        }
    }

    fun closePlaybackGrant(streamId: String) {
        synchronized(lock) {
            proxy?.revokeStream(streamId)
        }
    }

    /**
     * Streams decrypted plaintext bytes directly to the user-selected destination without
     * staging any intermediate plaintext file on disk. Verifies exported SHA-256 and, when
     * destination supports readback, re-reads destination to confirm byte-for-byte match.
     */
    fun exportDecrypted(
        sessionId: String,
        itemId: String,
        outputSupplier: () -> OutputStream,
        readbackInputSupplier: (() -> InputStream?)? = null,
        cancelled: AtomicBoolean? = null
    ): ExportResult {
        val opCancel = cancelled ?: AtomicBoolean(false)
        val item: VaultItemRecord
        val file: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            item = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            file = File(session.spaceDir, "${item.fileUuid}.vpriv")
            vmkCopy = session.vmk.copyOf()
            session.activeCancels.add(opCancel)
        }

        return try {
            val writeDigest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            VprivReader.open(file, vmkCopy).use { reader ->
                outputSupplier().use { out ->
                    val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
                    var pos = 0L
                    while (pos < reader.plaintextSize) {
                        if (opCancel.get()) throw IOException("Export cancelled")
                        val n = reader.readVideoRange(pos, buf.size, buf, 0)
                        if (n <= 0) throw VprivFormatException("Unexpected EOF during export")
                        out.write(buf, 0, n)
                        writeDigest.update(buf, 0, n)
                        pos += n.toLong()
                        written += n.toLong()
                    }
                    out.flush()
                }
            }
            val writtenSha = VprivFormat.toHex(writeDigest.digest())
            if (written != item.plaintextSize ||
                (item.sha256Hex.isNotEmpty() && writtenSha != item.sha256Hex)
            ) {
                throw VprivFormatException("Exported stream digest mismatch")
            }

            var readbackVerified = false
            val readbackStream = readbackInputSupplier?.invoke()
            if (readbackStream != null) {
                val readDigest = MessageDigest.getInstance("SHA-256")
                var readCount = 0L
                readbackStream.use { input ->
                    val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
                    while (true) {
                        if (opCancel.get()) throw IOException("Export verification cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        readDigest.update(buf, 0, n)
                        readCount += n.toLong()
                    }
                }
                val readSha = VprivFormat.toHex(readDigest.digest())
                if (readCount != written || readSha != writtenSha) {
                    throw VprivFormatException("Export readback verification failed")
                }
                readbackVerified = true
            }
            ExportResult(written, writtenSha, readbackVerified)
        } finally {
            VaultCrypto.wipe(vmkCopy)
            synchronized(lock) {
                active?.activeCancels?.remove(opCancel)
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            lockLocked()
            proxy?.close()
            proxy = null
        }
    }

    private fun activateUnlockedSlot(unlocked: UnlockedSlot) {
        val spaceDir = File(File(noBackupRoot, "spaces"), unlocked.spaceId)
        if (!spaceDir.exists() && !spaceDir.mkdirs()) {
            throw IllegalStateException("Cannot create internal space directory")
        }
        val nomedia = File(spaceDir, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }

        val dbKey = VaultCrypto.hkdfSha256(unlocked.vmk, DB_HKDF_INFO, 32)
        val db = try {
            dbOpener(File(spaceDir, "vault.db"), dbKey)
        } finally {
            VaultCrypto.wipe(dbKey)
        }
        active = ActiveSession(
            sessionId = UUID.randomUUID().toString(),
            slotIndex = unlocked.slotIndex,
            role = unlocked.role,
            spaceId = unlocked.spaceId,
            spaceDir = spaceDir,
            vmk = unlocked.vmk,
            database = db
        )
    }

    private fun requireSessionLocked(sessionId: String): ActiveSession {
        val current = active
        if (current == null || current.sessionId != sessionId) {
            throw SecurityException("Vault session is locked or expired")
        }
        return current
    }

    private fun lockLocked() {
        val previous = active
        active = null
        if (previous != null) {
            proxy?.revokeVaultSession(previous.sessionId)
            previous.closeAndWipe()
        } else {
            proxy?.revokeAll()
        }
    }

    private fun syncDirectory(dir: File) {
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        }
    }

    companion object {
        private val DB_HKDF_INFO = "db".toByteArray(StandardCharsets.UTF_8)
        private val FAILURE_BACKOFF_MS = longArrayOf(300L, 800L, 1500L, 3000L, 5000L)

        fun sanitizeExportFileName(raw: String, fallbackExt: String): String {
            val cleaned = raw
                .replace('/', '_')
                .replace('\\', '_')
                .replace("..", "_")
                .filter { it.code >= 0x20 && it != '\u007F' }
                .trim()
            val base = cleaned.ifEmpty { "video_export" }
            val bounded = if (base.length > 120) base.substring(base.length - 120) else base
            return if (bounded.contains('.') || fallbackExt.isBlank()) bounded else "$bounded.$fallbackExt"
        }
    }
}
