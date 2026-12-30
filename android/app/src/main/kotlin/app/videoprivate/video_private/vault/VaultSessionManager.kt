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
        val activeNasStreams = ConcurrentHashMap<String, ActiveNasStream>()

        fun closeAndWipe() {
            for (flag in activeCancels) flag.set(true)
            activeCancels.clear()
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
        cancelled: AtomicBoolean? = null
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

            val verified = VprivVerifier.verifyFullReadback(tmpFile, vmkCopy, writeResult, opCancel)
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
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            spaceDir = session.spaceDir
            vmkCopy = session.vmk.copyOf()
            pendingJobs = session.database.listPendingImportJobs()
            existingItems = session.database.listAllVaultItems()
            pendingDeletes = session.database.listPendingDeleteRequests().size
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
                        VprivVerifier.verifyFullReadback(tmp, vmkCopy)
                    }.getOrNull()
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
                    VprivVerifier.verifyFullReadback(file, vmkCopy)
                }.getOrNull()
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
                    VprivVerifier.verifyFullReadback(file, vmkCopy)
                }.getOrNull()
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
        accessor: SourceFileAccessor
    ): DeleteOutcome {
        val item: VaultItemRecord
        val vprivFile: File
        val vmkCopy: ByteArray
        synchronized(lock) {
            val session = requireSessionLocked(sessionId)
            item = session.database.getVaultItem(itemId)
                ?: return DeleteOutcome(itemId, null, DeleteStatus.KEPT, MediaIndexStatus.NOT_APPLICABLE, "item_not_committed")
            vprivFile = File(session.spaceDir, "${item.fileUuid}.vpriv")
            vmkCopy = session.vmk.copyOf()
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
                VprivVerifier.verifyFullReadback(vprivFile, vmkCopy)
            }.getOrNull()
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
                hashStream(sourceStream)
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
            NativeDeleteExecution.EXECUTED -> {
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
                when (fileState) {
                    SourceExistence.GONE -> Quad(DeleteStatus.DELETED, idxState, "COMPLETED", "deleted_verified")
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

    private fun hashStream(input: InputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
        var total = 0L
        input.use { stream ->
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                total += n.toLong()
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
