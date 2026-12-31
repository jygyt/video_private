package app.videoprivate.video_private.vault

import app.videoprivate.video_private.nas.BoundedChunkCacheSource
import app.videoprivate.video_private.nas.NasMediaEntry
import app.videoprivate.video_private.nas.NasProtocol
import app.videoprivate.video_private.nas.NasSecurityPolicy
import app.videoprivate.video_private.nas.NasServerConfig
import app.videoprivate.video_private.nas.NasSubtitleRef
import app.videoprivate.video_private.nas.RemoteRandomAccessSource
import app.videoprivate.video_private.nas.SmbNasClient
import app.videoprivate.video_private.nas.SmbRemoteSource
import app.videoprivate.video_private.nas.WebDavHttpClient
import app.videoprivate.video_private.nas.WebDavRemoteSource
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
import java.util.concurrent.CompletableFuture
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

data class ImportCheckResult(
    val record: VaultItemRecord,
    val duplicateSkipped: Boolean
)

// The selected URI stays in the Activity. Only the random request ID is saved.
class ReturnedPickerResult(val requestId: String, val uri: String?)

data class PickerRecovery(val requestId: String, val canResume: Boolean)

class VaultSessionManager(
    private val noBackupRoot: File,
    private val slotStore: SlotConfigStore = SlotConfigStore(noBackupRoot),
    private val dbOpener: VaultDatabaseOpener = { dbFile, dbKey ->
        SqlCipherSpaceDatabase.open(dbFile, dbKey)
    },
    private val delayHandler: (Long) -> Unit = { ms ->
        if (ms > 0) Thread.sleep(ms)
    },
    private val onBiometricInvalidated: (() -> Unit)? = null
) : Closeable {
    private class ActiveNasStream(
        val source: RemoteRandomAccessSource,
        val subtitleFetcher: (Int) -> ByteArray
    )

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
        val transferStreams = mutableSetOf<Closeable>()
        var rebuilding = false
        val activeNasStreams = ConcurrentHashMap<String, ActiveNasStream>()

        fun closeAndWipe() {
            for (flag in activeCancels) flag.set(true)
            activeCancels.clear()
            // A provider pipe may be blocked in read/write. Never wait on its
            // close callback under the session lock or on the Activity thread.
            for (stream in transferStreams) {
                CompletableFuture.runAsync { runCatching { stream.close() } }
            }
            transferStreams.clear()
            for (reader in activeReaders) runCatching { reader.close() }
            activeReaders.clear()
            for (nas in activeNasStreams.values) runCatching { nas.source.close() }
            activeNasStreams.clear()
            runCatching { database.closeAndCheckpoint() }
            VaultCrypto.wipe(vmk)
        }
    }

    private val lock = Any()
    private var active: ActiveSession? = null
    private var proxy: LocalMediaProxy? = null
    private var consecutiveFailures = 0

    private inline fun <T : Closeable, R> T.useForTransfer(sessionId: String, block: (T) -> R): R =
        use { stream ->
            synchronized(lock) { requireSessionLocked(sessionId).transferStreams.add(stream) }
            try {
                block(stream)
            } finally {
                synchronized(lock) { active?.transferStreams?.remove(stream) }
            }
        }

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
                onBiometricInvalidated?.invoke()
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

    fun configureDecoyPassword(
        sessionId: String,
        realPassword: CharArray,
        decoyPassword: CharArray
    ): VaultSnapshot {
        return try {
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                if (session.role != SpaceRole.REAL) {
                    throw SecurityException("Decoy management restricted to primary space")
                }
                slotStore.configureDecoyPassword(realPassword, decoyPassword)
                onBiometricInvalidated?.invoke()
                status()
            }
        } finally {
            VaultCrypto.wipe(realPassword)
            VaultCrypto.wipe(decoyPassword)
        }
    }

    fun disableDecoySpace(
        sessionId: String,
        realPassword: CharArray
    ): VaultSnapshot {
        return try {
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                if (session.role != SpaceRole.REAL) {
                    throw SecurityException("Decoy management restricted to primary space")
                }
                slotStore.disableDecoySpace(realPassword)
                onBiometricInvalidated?.invoke()
                status()
            }
        } finally {
            VaultCrypto.wipe(realPassword)
        }
    }

    fun lock(): VaultSnapshot = synchronized(lock) {
        lockLocked()
        status()
    }

    fun isSessionValid(sessionId: String): Boolean = synchronized(lock) {
        active?.sessionId == sessionId
    }

    fun exportActiveBiometricPayload(sessionId: String): BiometricWrappedPayload = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        BiometricWrappedPayload(
            slotIndex = session.slotIndex,
            role = session.role,
            spaceId = session.spaceId,
            vmk = session.vmk.copyOf()
        )
    }

    fun activateBiometricSlot(payload: BiometricWrappedPayload): VaultSnapshot = synchronized(lock) {
        val inspection = slotStore.inspect()
        if (inspection.status != StoreStatus.READY) {
            payload.wipe()
            onBiometricInvalidated?.invoke()
            throw IllegalStateException("Vault config unavailable")
        }
        lockLocked()
        val unlocked = UnlockedSlot(
            slotIndex = payload.slotIndex,
            role = payload.role,
            spaceId = payload.spaceId,
            vmk = payload.vmk
        )
        try {
            activateUnlockedSlot(unlocked)
        } catch (e: Exception) {
            unlocked.wipe()
            throw e
        }
        consecutiveFailures = 0
        status()
    }

    fun beginPickerImport(sessionId: String): String = synchronized(lock) {
        val db = requireSessionLocked(sessionId).database
        UUID.randomUUID().toString().also { db.pendingPickerId = it }
    }

    fun pickerRecovery(sessionId: String, returned: ReturnedPickerResult?): PickerRecovery? = synchronized(lock) {
        val db = requireSessionLocked(sessionId).database
        val requestId = db.pendingPickerId ?: return null
        val matched = returned?.takeIf { it.requestId == requestId }
        if (matched != null && matched.uri == null) {
            // A cancellation can arrive while this space is locked.
            db.pendingPickerId = null
            return null
        }
        PickerRecovery(requestId, matched != null)
    }

    // Check and consume together: an old callback must never consume a newer
    // request or authorize an import into another unlocked space.
    fun finishPickerImport(
        sessionId: String,
        requestId: String,
        returned: ReturnedPickerResult? = null
    ): String? = synchronized(lock) {
        val db = requireSessionLocked(sessionId).database
        check(db.pendingPickerId == requestId)
        if (returned != null) check(returned.requestId == requestId && returned.uri != null)
        db.pendingPickerId = null
        returned?.uri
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
     * Copy-only encrypted import: writes exclusive temp file inside internal space dir,
     * runs full readback verification, atomically renames to <uuid>.vpriv, commits SQLCipher
     * index, and re-opens committed file to confirm readability. Original file is kept untouched.
     */
    fun importCopyOnly(
        sessionId: String,
        videoStream: InputStream,
        metadata: VprivWriteMeta,
        thumbnailBytes: ByteArray? = null,
        subtitles: List<VprivSubtitleInput> = emptyList(),
        sourceUri: String? = null,
        cancelled: AtomicBoolean? = null
    ): VaultItemRecord = importCopyOnlyChecked(
        sessionId = sessionId,
        videoStream = videoStream,
        metadata = metadata,
        thumbnailBytes = thumbnailBytes,
        subtitles = subtitles,
        sourceUri = sourceUri,
        skipIfDuplicate = false,
        cancelled = cancelled
    ).record

    fun importCopyOnlyChecked(
        sessionId: String,
        videoStream: InputStream,
        metadata: VprivWriteMeta,
        thumbnailBytes: ByteArray? = null,
        subtitles: List<VprivSubtitleInput> = emptyList(),
        sourceUri: String? = null,
        skipIfDuplicate: Boolean = false,
        cancelled: AtomicBoolean? = null,
        expectedSize: Long? = null,
        onProgress: ((TransferProgress) -> Unit)? = null
    ): ImportCheckResult {
        val jobId = UUID.randomUUID().toString()
        val fileUuid = UUID.randomUUID().toString()
        val itemId = UUID.randomUUID().toString()
        val opCancel = cancelled ?: AtomicBoolean(false)

        val spaceDir: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            spaceDir = session.spaceDir
            check(!session.rebuilding) { "Index rebuild in progress" }
            session.database.upsertImportJob(jobId, fileUuid, "ENCRYPTING", null, null)
            vmkCopy = session.vmk.copyOf()
            session.activeCancels.add(opCancel)
            session.transferStreams.add(videoStream)
        }

        val tmpFile = File(spaceDir, "$fileUuid.vpriv.tmp")
        val finalFile = File(spaceDir, "$fileUuid.vpriv")
        try {
            onProgress?.invoke(TransferProgress(TransferStage.ENCRYPTING, 0, expectedSize))
            val writeResult = VprivWriter.writeToFile(
                targetFile = tmpFile,
                vmk = vmkCopy,
                videoStream = videoStream,
                metadata = metadata,
                thumbnailBytes = thumbnailBytes,
                subtitles = subtitles,
                cancelled = opCancel,
                onProgress = { bytes ->
                    if (expectedSize != null && bytes > expectedSize) {
                        throw VprivFormatException("Source grew during import")
                    }
                    onProgress?.invoke(TransferProgress(TransferStage.ENCRYPTING, bytes, expectedSize))
                }
            )
            synchronized(lock) { active?.transferStreams?.remove(videoStream) }
            val size = writeResult.plaintextSize
            if (expectedSize != null && size != expectedSize) {
                throw VprivFormatException("Source length mismatch")
            }
            if (opCancel.get()) throw VprivFormatException("Import cancelled")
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

            onProgress?.invoke(TransferProgress(TransferStage.VERIFYING_IMPORT, 0, size))
            val verified = VprivVerifier.verifyFullReadback(tmpFile, vmkCopy, writeResult, opCancel) { bytes ->
                onProgress?.invoke(TransferProgress(TransferStage.VERIFYING_IMPORT, bytes, size))
            }
            if (opCancel.get()) throw VprivFormatException("Import cancelled")

            if (skipIfDuplicate) {
                val existing = synchronized(lock) {
                    val session = requireSessionLocked(sessionId)
                    session.database.findCommittedBySha256AndSize(
                        verified.videoSha256Hex,
                        verified.plaintextSize
                    )
                }
                if (existing != null) {
                    runCatching { tmpFile.delete() }
                    synchronized(lock) {
                        val session = requireSessionLocked(sessionId)
                        session.database.upsertImportJob(
                            jobId,
                            existing.fileUuid,
                            "COMPLETED",
                            existing.sha256Hex,
                            existing.plaintextSize
                        )
                    }
                    return ImportCheckResult(existing, duplicateSkipped = true)
                }
            }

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
                createdAt = System.currentTimeMillis(),
                status = "COMMITTED",
                sourceUri = sourceUri,
                sourceDeleteState = "KEPT",
                sourceIndexState = "NOT_APPLICABLE"
            )
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.commitVaultItem(jobId, record)
            }

            VprivReader.open(finalFile, vmkCopy).use { reader ->
                if (reader.plaintextSize != record.plaintextSize) {
                    throw VprivFormatException("Post-commit length check failed")
                }
            }
            return ImportCheckResult(record, duplicateSkipped = false)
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
                active?.transferStreams?.remove(videoStream)
                active?.activeCancels?.remove(opCancel)
            }
        }
    }

    /**
     * Phase 1D R01/R02: Recovers interrupted jobs, audits committed items against disk,
     * cleans incomplete job temp files, rebuilds index for valid orphan .vpriv files
     * (never inheriting source delete authorization), and preserves corrupted files untouched.
     */
    fun runHealthCheckAndRebuild(sessionId: String): HealthReport {
        val spaceDir: File
        val vmkCopy: ByteArray
        val pendingJobs: List<ImportJobRecord>
        val existingItems: List<VaultItemRecord>
        val pendingDeletes: Int
        val opCancel = AtomicBoolean(false)
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            check(!session.rebuilding && session.activeCancels.isEmpty()) { "Vault busy" }
            spaceDir = session.spaceDir
            pendingJobs = session.database.listPendingImportJobs()
            existingItems = session.database.listAllVaultItems()
            pendingDeletes = session.database.listPendingDeleteRequests().size
            vmkCopy = session.vmk.copyOf()
            session.rebuilding = true
            session.activeCancels.add(opCancel)
        }

        var tempCleaned = 0
        var healthy = 0
        var rebuilt = 0
        var missing = 0
        var corrupted = 0

        try {
            // 1. Clean incomplete job temp leftovers (never touching unknown or committed files).
            for (job in pendingJobs) {
                val tmp = File(spaceDir, "${job.targetUuid}.vpriv.tmp")
                val finalFile = File(spaceDir, "${job.targetUuid}.vpriv")
                if (tmp.exists() && !finalFile.exists()) {
                    val tmpValid = runCatching {
                        VprivVerifier.verifyFullReadback(tmp, vmkCopy, cancelled = opCancel)
                    }.getOrNull()
                    if (opCancel.get()) throw SecurityException("Rebuild interrupted")
                    if (tmpValid != null && job.state == "COMMITTING") {
                        runCatching {
                            Files.move(tmp.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        }.onFailure {
                            runCatching { Files.move(tmp.toPath(), finalFile.toPath()) }
                        }
                        syncDirectory(spaceDir)
                    } else if (tmp.delete()) {
                        tempCleaned++
                        synchronized(lock) {
                            val session = requireSessionLocked(sessionId)
                            session.database.upsertImportJob(job.jobId, job.targetUuid, "FAILED", null, null)
                        }
                    }
                }
            }

            // 2. Verify all tracked DB items against disk.
            val knownUuids = mutableSetOf<String>()
            for (item in existingItems) {
                knownUuids.add(item.fileUuid)
                if (item.status != "COMMITTED") continue
                val file = File(spaceDir, "${item.fileUuid}.vpriv")
                if (!file.isFile) {
                    missing++
                    synchronized(lock) {
                        val session = requireSessionLocked(sessionId)
                        session.database.updateVaultItemStatus(item.id, "MISSING")
                    }
                    continue
                }
                val verified = runCatching {
                    VprivVerifier.verifyFullReadback(file, vmkCopy, cancelled = opCancel)
                }.getOrNull()
                if (opCancel.get()) throw SecurityException("Rebuild interrupted")
                if (verified == null ||
                    verified.plaintextSize != item.plaintextSize ||
                    (item.sha256Hex.isNotEmpty() && verified.videoSha256Hex != item.sha256Hex)
                ) {
                    corrupted++
                    synchronized(lock) {
                        val session = requireSessionLocked(sessionId)
                        session.database.updateVaultItemStatus(item.id, "CORRUPTED")
                    }
                } else {
                    healthy++
                }
            }

            // 3. Scan disk for orphan .vpriv files (DB lost / crash before DB commit).
            val diskVprivFiles = spaceDir.listFiles { f ->
                f.isFile && f.name.endsWith(".vpriv")
            }.orEmpty()
            for (file in diskVprivFiles) {
                val uuid = file.name.removeSuffix(".vpriv")
                if (uuid in knownUuids) continue
                val verified = runCatching {
                    VprivVerifier.verifyFullReadback(file, vmkCopy, cancelled = opCancel)
                }.getOrNull()
                if (opCancel.get()) throw SecurityException("Rebuild interrupted")
                if (verified == null) {
                    // Corrupted or wrong-space file: preserve untouched on disk!
                    corrupted++
                    continue
                }
                val rebuiltItem = VaultItemRecord(
                    id = UUID.randomUUID().toString(),
                    fileUuid = uuid,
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
                    createdAt = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                    status = "COMMITTED",
                    sourceUri = null,
                    sourceDeleteState = "KEPT",
                    sourceIndexState = "NOT_APPLICABLE"
                )
                synchronized(lock) {
                    val session = requireSessionLocked(sessionId)
                    session.database.upsertRebuiltVaultItem(rebuiltItem)
                    for (job in pendingJobs) {
                        if (job.targetUuid == uuid) {
                            session.database.upsertImportJob(
                                job.jobId,
                                uuid,
                                "COMMITTED",
                                verified.videoSha256Hex,
                                verified.plaintextSize
                            )
                        }
                    }
                }
                rebuilt++
            }

            return HealthReport(
                healthyCount = healthy,
                rebuiltCount = rebuilt,
                missingCount = missing,
                corruptedCount = corrupted,
                tempCleanedCount = tempCleaned,
                pendingDeleteCount = pendingDeletes
            )
        } finally {
            VaultCrypto.wipe(vmkCopy)
            synchronized(lock) {
                active?.takeIf { it.sessionId == sessionId }?.let {
                    it.rebuilding = false
                    it.activeCancels.remove(opCancel)
                }
            }
        }
    }

    /**
     * Phase 1D D01-D04 & R03: Permanently deletes the verified original source file ONLY after:
     * 1) Full readback re-verification of the committed .vpriv copy in the vault;
     * 2) Full source byte-length & SHA-256 verification against the committed benchmark;
     * 3) Durable persistence of DELETE_UNKNOWN request before invoking the OS delete API once;
     * 4) Independent post-delete existence & MediaStore index verification.
     */
    fun deleteOriginalVerified(
        sessionId: String,
        itemId: String,
        accessor: SourceFileAccessor,
        onProgress: ((TransferProgress) -> Unit)? = null
    ): DeleteOutcome {
        val opCancel = AtomicBoolean(false)
        val item: VaultItemRecord
        val vprivFile: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            item = session.database.getVaultItem(itemId)
                ?: return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "item_not_committed")
            vprivFile = File(session.spaceDir, "${item.fileUuid}.vpriv")
            vmkCopy = session.vmk.copyOf()
            session.activeCancels.add(opCancel)
        }

        try {
            val sourceUri = item.sourceUri
            if (sourceUri.isNullOrBlank() || item.sha256Hex.isEmpty()) {
                return DeleteOutcome(itemId, null, DeleteStatus.NOT_SUPPORTED, MediaIndexStatus.NOT_APPLICABLE, "no_source_ref")
            }
            if (item.sourceDeleteState == "DELETED") {
                return DeleteOutcome(itemId, null, DeleteStatus.DELETED, MediaIndexStatus.SYNCED, "already_deleted")
            }

            // Step 1 (D03): Full readback verification of the committed vault copy.
            val vaultVerified = runCatching {
                onProgress?.invoke(TransferProgress(TransferStage.CHECKING_COPY, 0, item.plaintextSize))
                VprivVerifier.verifyFullReadback(vprivFile, vmkCopy, cancelled = opCancel) { bytes ->
                    onProgress?.invoke(TransferProgress(TransferStage.CHECKING_COPY, bytes, item.plaintextSize))
                }
            }.getOrNull()
            if (opCancel.get()) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "cancelled")
            }
            if (vaultVerified == null ||
                vaultVerified.plaintextSize != item.plaintextSize ||
                vaultVerified.videoSha256Hex != item.sha256Hex
            ) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "vault_copy_invalid")
            }

            // Step 2 (D01, D02): Inspect source capability and recompute full source SHA-256.
            val probe = accessor.inspect(sourceUri)
            if (probe == null || !probe.exists) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "source_unreadable")
            }
            if (!probe.supportsDirectDelete && !probe.isMediaStoreUri) {
                synchronized(lock) {
                    val session = requireSessionLocked(sessionId)
                    session.database.updateVaultItemDeleteState(itemId, "NOT_SUPPORTED", "NOT_APPLICABLE")
                }
                return DeleteOutcome(itemId, null, DeleteStatus.NOT_SUPPORTED, MediaIndexStatus.NOT_APPLICABLE, "source_not_deletable")
            }
            if (probe.size != null && probe.size != item.plaintextSize) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "source_mismatch")
            }
            val sourceStream = accessor.openInputStream(sourceUri)
                ?: return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "source_unreadable")
            val (actualLen, actualSha) = try {
                hashStream(sessionId, sourceStream, opCancel) { bytes ->
                    onProgress?.invoke(TransferProgress(TransferStage.CHECKING_ORIGINAL, bytes, item.plaintextSize))
                }
            } catch (_: Exception) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "source_unreadable")
            }
            if (actualLen != item.plaintextSize || actualSha != item.sha256Hex) {
                return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "source_mismatch")
            }

            // Step 3 (R03): Persist DELETE_UNKNOWN BEFORE invoking the permanent delete API once.
            val requestId = UUID.randomUUID().toString()
            val pendingReq = DeleteRequestRecord(
                requestId = requestId,
                itemId = itemId,
                sourceUri = sourceUri,
                state = "DELETE_UNKNOWN",
                deleteOutcome = DeleteStatus.UNKNOWN.name,
                indexOutcome = MediaIndexStatus.PENDING.name,
                reason = "delete_in_flight",
                updatedAt = System.currentTimeMillis()
            )
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.upsertDeleteRequest(pendingReq)
                session.database.updateVaultItemDeleteState(itemId, "UNKNOWN", "PENDING")
            }

            val execution = try {
                if (opCancel.get()) {
                    return DeleteOutcome(itemId, requestId, DeleteStatus.KEPT, MediaIndexStatus.PENDING, "cancelled")
                }
                accessor.executePermanentDelete(sourceUri)
            } catch (_: Exception) {
                // Leave DELETE_UNKNOWN persisted for query-only reconciliation after recovery.
                return DeleteOutcome(itemId, requestId, DeleteStatus.UNKNOWN, MediaIndexStatus.PENDING, "execution_unknown")
            }

            return finalizeDeleteExecution(
                sessionId = sessionId,
                request = pendingReq,
                execution = execution,
                isMediaStore = probe.isMediaStoreUri,
                accessor = accessor
            )
        } finally {
            VaultCrypto.wipe(vmkCopy)
            synchronized(lock) { active?.activeCancels?.remove(opCancel) }
        }
    }

    /**
     * Phase 1D R03: Query-only reconciliation for pending DELETE_UNKNOWN requests.
     * Never issues another delete call.
     */
    fun reconcilePendingDeleteRequests(
        sessionId: String,
        accessor: SourceFileAccessor
    ): List<DeleteOutcome> {
        val pending: List<DeleteRequestRecord>
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            pending = session.database.listPendingDeleteRequests()
        }
        val outcomes = mutableListOf<DeleteOutcome>()
        for (req in pending) {
            val existence = accessor.queryExists(req.sourceUri)
            val isMediaStore = req.sourceUri.startsWith("content://media/")
            val indexState = when {
                !isMediaStore -> MediaIndexStatus.UNVERIFIABLE
                else -> when (accessor.queryMediaIndexExists(req.sourceUri)) {
                    SourceExistence.GONE -> MediaIndexStatus.SYNCED
                    SourceExistence.EXISTS -> MediaIndexStatus.PENDING
                    SourceExistence.UNKNOWN -> MediaIndexStatus.UNVERIFIABLE
                }
            }
            val (delStatus, reqState, reason) = when (existence) {
                SourceExistence.GONE -> Triple(DeleteStatus.DELETED, "COMPLETED", "reconciled_deleted")
                SourceExistence.EXISTS -> Triple(DeleteStatus.KEPT, "COMPLETED", "reconciled_kept")
                SourceExistence.UNKNOWN -> Triple(DeleteStatus.UNKNOWN, "DELETE_UNKNOWN", "reconciled_unknown")
            }
            synchronized(lock) {
                val session = requireSessionLocked(sessionId)
                session.database.upsertDeleteRequest(
                    req.copy(
                        state = reqState,
                        deleteOutcome = delStatus.name,
                        indexOutcome = indexState.name,
                        reason = reason,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                session.database.updateVaultItemDeleteState(req.itemId, delStatus.name, indexState.name)
            }
            outcomes.add(DeleteOutcome(req.itemId, req.requestId, delStatus, indexState, reason))
        }
        return outcomes
    }

    private fun finalizeDeleteExecution(
        sessionId: String,
        request: DeleteRequestRecord,
        execution: NativeDeleteExecution,
        isMediaStore: Boolean,
        accessor: SourceFileAccessor
    ): DeleteOutcome {
        val (delStatus, indexStatus, reqState, reason) = when (execution) {
            NativeDeleteExecution.USER_CANCELLED ->
                Quad(DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "COMPLETED", "user_cancelled")
            NativeDeleteExecution.NOT_SUPPORTED ->
                Quad(DeleteStatus.NOT_SUPPORTED, MediaIndexStatus.NOT_APPLICABLE, "COMPLETED", "source_not_deletable")
            NativeDeleteExecution.FAILED ->
                Quad(DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "COMPLETED", "delete_failed")
            NativeDeleteExecution.EXECUTED,
            NativeDeleteExecution.EXECUTED_WITH_VENDOR_SHADOW -> {
                val fileState = accessor.queryExists(request.sourceUri)
                val idxState = if (!isMediaStore) {
                    MediaIndexStatus.UNVERIFIABLE
                } else {
                    when (accessor.queryMediaIndexExists(request.sourceUri)) {
                        SourceExistence.GONE -> MediaIndexStatus.SYNCED
                        SourceExistence.EXISTS -> MediaIndexStatus.PENDING
                        SourceExistence.UNKNOWN -> MediaIndexStatus.UNVERIFIABLE
                    }
                }
                val deletedReason = if (execution == NativeDeleteExecution.EXECUTED_WITH_VENDOR_SHADOW) {
                    "deleted_vendor_recycle_shadow"
                } else {
                    "deleted_verified"
                }
                when (fileState) {
                    SourceExistence.GONE -> Quad(DeleteStatus.DELETED, idxState, "COMPLETED", deletedReason)
                    SourceExistence.EXISTS -> Quad(DeleteStatus.KEPT, idxState, "COMPLETED", "still_exists_after_delete")
                    SourceExistence.UNKNOWN -> Quad(DeleteStatus.UNKNOWN, idxState, "DELETE_UNKNOWN", "post_delete_unverified")
                }
            }
        }
        synchronized(lock) {
            val session = active
            if (session != null && session.sessionId == sessionId) {
                session.database.upsertDeleteRequest(
                    request.copy(
                        state = reqState,
                        deleteOutcome = delStatus.name,
                        indexOutcome = indexStatus.name,
                        reason = reason,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                session.database.updateVaultItemDeleteState(request.itemId, delStatus.name, indexStatus.name)
            }
        }
        return DeleteOutcome(request.itemId, request.requestId, delStatus, indexStatus, reason)
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun hashStream(
        sessionId: String, input: InputStream, cancelled: AtomicBoolean, progress: (Long) -> Unit
    ): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
        var total = 0L
        input.useForTransfer(sessionId) { stream ->
            progress(0)
            while (true) {
                if (cancelled.get()) throw IOException("Source check cancelled")
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) throw IOException("Source check stalled")
                digest.update(buf, 0, n)
                total += n.toLong()
                progress(total)
            }
        }
        return total to VprivFormat.toHex(digest.digest())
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

    fun renameVaultItem(sessionId: String, itemId: String, newName: String): VaultItemRecord =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            check(!session.rebuilding) { "Index rebuild in progress" }
            val existing = session.database.getVaultItem(itemId)
                ?: throw IllegalArgumentException("Vault item not found")
            val sanitized = sanitizeVaultDisplayName(newName, existing.ext)
            if (!session.database.renameVaultItem(itemId, sanitized)) {
                throw IllegalStateException("Failed to rename vault item")
            }
            session.database.getVaultItem(itemId) ?: existing.copy(displayName = sanitized)
        }

    fun deleteVaultItems(sessionId: String, itemIds: List<String>): Int = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        check(!session.rebuilding && session.activeCancels.isEmpty()) { "Vault busy" }
        val uniqueIds = itemIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
        if (uniqueIds.isEmpty()) return 0
        // Revoke active streams/readers in this session before unlinking .vpriv files.
        proxy?.revokeVaultSession(session.sessionId)
        for (reader in session.activeReaders) runCatching { reader.close() }
        session.activeReaders.clear()

        var deleted = 0
        for (id in uniqueIds) {
            val item = session.database.getVaultItem(id) ?: continue
            val vprivFile = File(session.spaceDir, "${item.fileUuid}.vpriv")
            if (vprivFile.exists() && !vprivFile.delete()) {
                continue
            }
            if (session.database.deleteVaultItem(id)) {
                deleted++
            }
        }
        if (deleted > 0) syncDirectory(session.spaceDir)
        deleted
    }

    fun listVaultFolders(sessionId: String): List<String> = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.listVaultFolders()
    }

    fun createVaultFolder(sessionId: String, name: String): List<String> = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        val clean = sanitizeVaultFolderName(name, allowEmpty = false)
        session.database.createVaultFolder(clean)
        session.database.listVaultFolders()
    }

    fun renameVaultFolder(sessionId: String, oldName: String, newName: String): List<String> =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val cleanOld = sanitizeVaultFolderName(oldName, allowEmpty = false)
            val cleanNew = sanitizeVaultFolderName(newName, allowEmpty = false)
            session.database.renameVaultFolder(cleanOld, cleanNew)
            session.database.listVaultFolders()
        }

    fun deleteVaultFolder(sessionId: String, name: String): List<String> = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        val clean = sanitizeVaultFolderName(name, allowEmpty = false)
        session.database.deleteVaultFolder(clean)
        session.database.listVaultFolders()
    }

    fun moveVaultItemsToFolder(sessionId: String, itemIds: List<String>, folderName: String): Int =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val clean = sanitizeVaultFolderName(folderName, allowEmpty = true)
            val unique = itemIds.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()
            session.database.moveVaultItemsToFolder(unique, clean)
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
            active?.activeNasStreams?.remove(streamId)?.let { runCatching { it.source.close() } }
        }
    }

    fun listNasServers(sessionId: String): List<NasServerConfig> = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.listNasServers()
    }

    fun saveNasServer(sessionId: String, server: NasServerConfig): NasServerConfig = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        val existing = if (server.id.isNotBlank()) session.database.getNasServer(server.id) else null
        val effectivePassword = if (server.password.isEmpty() && existing != null) {
            existing.password
        } else {
            server.password
        }
        val toSave = server.copy(
            id = server.id.ifBlank { UUID.randomUUID().toString() },
            name = server.name.trim().ifEmpty { server.baseUrl.trim() },
            baseUrl = server.baseUrl.trim(),
            shareName = server.shareName.trim(),
            password = effectivePassword
        )
        NasSecurityPolicy.validateServerEndpoint(
            protocol = toSave.protocol,
            baseUrl = toSave.baseUrl,
            username = toSave.username,
            password = toSave.password,
            allowPlaintextNoAuth = toSave.allowPlaintextNoAuth,
            shareName = toSave.shareName
        )
        session.database.upsertNasServer(toSave)
        toSave
    }

    fun deleteNasServer(sessionId: String, serverId: String) = synchronized(lock) {
        val session = requireSessionLocked(sessionId)
        session.database.deleteNasServer(serverId)
    }

    fun browseNasDirectory(
        sessionId: String,
        serverId: String,
        subPath: String = ""
    ): List<NasMediaEntry> {
        val server = synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.database.getNasServer(serverId)
                ?: throw IllegalArgumentException("NAS server not found")
        }
        return when (server.protocol) {
            NasProtocol.WEBDAV -> WebDavHttpClient.listDirectory(server, subPath)
            NasProtocol.SMB -> SmbNasClient.listDirectory(server, subPath)
        }
    }

    fun createNasPlaybackGrant(
        sessionId: String,
        serverId: String,
        remotePath: String,
        displayName: String,
        mime: String,
        subtitles: List<NasSubtitleRef>
    ): PlaybackGrant {
        val server = synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.database.getNasServer(serverId)
                ?: throw IllegalArgumentException("NAS server not found")
        }
        val rawSource: RemoteRandomAccessSource = when (server.protocol) {
            NasProtocol.WEBDAV -> {
                val url = WebDavHttpClient.resolveUrl(server.baseUrl, remotePath)
                WebDavRemoteSource.open(url, mime, server)
            }
            NasProtocol.SMB -> SmbRemoteSource.open(server, remotePath, mime)
        }
        val cachedSource = BoundedChunkCacheSource(rawSource)
        val subFetcher: (Int) -> ByteArray = { idx ->
            val ref = subtitles[idx]
            when (server.protocol) {
                NasProtocol.WEBDAV -> WebDavHttpClient.readSubtitleBytes(server, ref.path)
                NasProtocol.SMB -> SmbNasClient.readSubtitleBytes(server, ref.path)
            }
        }
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            val activeProxy = proxy ?: LocalMediaProxy().also { proxy = it }
            val reg = activeProxy.registerRemoteStream(
                vaultSessionId = sessionId,
                source = cachedSource,
                subtitles = subtitles,
                subtitleFetcher = subFetcher
            )
            session.activeNasStreams[reg.streamId] = ActiveNasStream(cachedSource, subFetcher)
            val media3Subs = subtitles.mapIndexed { idx, ref ->
                mapOf(
                    "uri" to "nas-sub://$sessionId/${reg.streamId}/$idx",
                    "name" to ref.name,
                    "format" to ref.format,
                    "language" to null
                )
            }
            val mpvSubs = subtitles.mapIndexed { idx, ref ->
                mapOf(
                    "url" to reg.subtitleUrls[idx],
                    "name" to ref.name,
                    "format" to ref.format,
                    "language" to null
                )
            }
            val ext = displayName.substringAfterLast('.', "").lowercase()
            return PlaybackGrant(
                itemId = "nas:$serverId:$remotePath",
                streamId = reg.streamId,
                media3Uri = "nas://$sessionId/${reg.streamId}",
                media3Subtitles = media3Subs,
                mpvUrl = reg.videoUrl,
                mpvToken = reg.token,
                mpvSubtitles = mpvSubs,
                name = displayName,
                ext = ext,
                mime = cachedSource.mimeType,
                plaintextSize = cachedSource.length,
                durationMs = 0L
            )
        }
    }

    fun getDirectNasSource(sessionId: String, streamId: String): RemoteRandomAccessSource =
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.activeNasStreams[streamId]?.source
                ?: throw IOException("NAS playback stream closed or unauthorized")
        }

    fun readNasSubtitleBytes(sessionId: String, streamId: String, subIndex: Int): ByteArray {
        val fetcher = synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            session.activeNasStreams[streamId]?.subtitleFetcher
                ?: throw IOException("NAS subtitle stream closed or unauthorized")
        }
        return fetcher(subIndex)
    }

    fun exportDecrypted(
        sessionId: String,
        itemId: String,
        outputSupplier: () -> OutputStream,
        readbackInputSupplier: (() -> InputStream?)? = null,
        cancelled: AtomicBoolean? = null,
        onProgress: ((TransferProgress) -> Unit)? = null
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
            onProgress?.invoke(TransferProgress(TransferStage.EXPORTING, 0, item.plaintextSize))
            VprivReader.open(file, vmkCopy).use { reader ->
                if (opCancel.get()) throw IOException("Export cancelled")
                outputSupplier().useForTransfer(sessionId) { out ->
                    val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
                    var pos = 0L
                    while (pos < reader.plaintextSize) {
                        if (opCancel.get()) throw IOException("Export cancelled")
                        val n = reader.readVideoRange(pos, buf.size, buf, 0)
                        if (n <= 0) throw VprivFormatException("Unexpected EOF during export")
                        if (opCancel.get()) throw IOException("Export cancelled")
                        out.write(buf, 0, n)
                        writeDigest.update(buf, 0, n)
                        pos += n.toLong()
                        written += n.toLong()
                        onProgress?.invoke(TransferProgress(TransferStage.EXPORTING, written, item.plaintextSize))
                    }
                    if (opCancel.get()) throw IOException("Export cancelled")
                    out.flush()
                }
            }
            if (opCancel.get()) throw IOException("Export cancelled")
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
                readbackStream.useForTransfer(sessionId) { input ->
                    onProgress?.invoke(TransferProgress(TransferStage.VERIFYING_EXPORT, 0, written))
                    val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
                    while (true) {
                        if (opCancel.get()) throw IOException("Export verification cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0 || readCount + n > written) throw VprivFormatException("Invalid export readback")
                        readDigest.update(buf, 0, n)
                        readCount += n.toLong()
                        onProgress?.invoke(TransferProgress(TransferStage.VERIFYING_EXPORT, readCount, written))
                    }
                }
                val readSha = VprivFormat.toHex(readDigest.digest())
                if (readCount != written || readSha != writtenSha) {
                    throw VprivFormatException("Export readback verification failed")
                }
                readbackVerified = true
            }
            synchronized(lock) {
                if (opCancel.get()) throw IOException("Export cancelled")
                requireSessionLocked(sessionId)
                ExportResult(written, writtenSha, readbackVerified)
            }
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

        fun sanitizeVaultFolderName(raw: String, allowEmpty: Boolean = false): String {
            val cleaned = raw
                .replace('/', '_')
                .replace('\\', '_')
                .replace("..", "_")
                .filter { it.code >= 0x20 && it != '\u007F' }
                .trim()
            if (cleaned.isEmpty()) {
                if (allowEmpty) return ""
                throw IllegalArgumentException("Folder name must not be empty")
            }
            return if (cleaned.length > 40) cleaned.substring(0, 40).trim() else cleaned
        }

        fun sanitizeVaultDisplayName(raw: String, fallbackExt: String): String {
            val cleaned = raw
                .replace('/', '_')
                .replace('\\', '_')
                .replace("..", "_")
                .filter { it.code >= 0x20 && it != '\u007F' }
                .trim()
            require(cleaned.isNotEmpty()) { "Display name must not be empty" }
            val bounded = if (cleaned.length > 120) cleaned.substring(0, 120).trim() else cleaned
            require(bounded.isNotEmpty()) { "Display name must not be empty" }
            return if (bounded.contains('.') || fallbackExt.isBlank()) bounded else "$bounded.$fallbackExt"
        }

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
