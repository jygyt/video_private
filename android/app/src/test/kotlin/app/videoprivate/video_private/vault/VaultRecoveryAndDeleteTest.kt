package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import kotlin.random.Random

private class Phase1DTestArgon2 : Argon2Kdf {
    override fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int,
        hashLength: Int
    ): ByteArray {
        val byteBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password))
        val pwdBytes = ByteArray(byteBuf.remaining())
        byteBuf.get(pwdBytes)
        try {
            val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt)
                .withMemoryAsKB(1024)
                .withIterations(1)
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

private class Phase1DMemoryDb : VaultSpaceDatabase {
    override var pendingPickerId: String? = null
    private val history = mutableMapOf<String, Long>()
    val items = linkedMapOf<String, VaultItemRecord>()
    val jobs = linkedMapOf<String, ImportJobRecord>()
    val deleteRequests = linkedMapOf<String, DeleteRequestRecord>()
    var closed = false
        private set

    override fun savePlaybackHistory(keyHash: String, positionMs: Long, durationMs: Long) {
        check(!closed)
        history[keyHash] = positionMs
    }

    override fun getPlaybackHistory(keyHash: String): Long {
        check(!closed)
        return history[keyHash] ?: 0L
    }

    override fun clearPlaybackHistory() {
        check(!closed)
        history.clear()
    }

    override fun upsertImportJob(
        jobId: String,
        targetUuid: String,
        state: String,
        sha256Hex: String?,
        expectedSize: Long?
    ) {
        check(!closed)
        jobs[jobId] = ImportJobRecord(jobId, targetUuid, state, sha256Hex, expectedSize, System.currentTimeMillis())
    }

    override fun listPendingImportJobs(): List<ImportJobRecord> {
        check(!closed)
        return jobs.values.filter { it.state != "COMMITTED" && it.state != "COMPLETED" }
    }

    override fun commitVaultItem(jobId: String, item: VaultItemRecord) {
        check(!closed)
        items[item.id] = item
        jobs[jobId] = ImportJobRecord(jobId, item.fileUuid, "COMMITTED", item.sha256Hex, item.plaintextSize, System.currentTimeMillis())
    }

    override fun upsertRebuiltVaultItem(item: VaultItemRecord) {
        check(!closed)
        items[item.id] = item.copy(sourceUri = null, sourceDeleteState = "KEPT", sourceIndexState = "NOT_APPLICABLE")
    }

    override fun updateVaultItemStatus(itemId: String, status: String) {
        check(!closed)
        val cur = items[itemId] ?: return
        items[itemId] = cur.copy(status = status)
    }

    override fun updateVaultItemDeleteState(itemId: String, deleteState: String, indexState: String) {
        check(!closed)
        val cur = items[itemId] ?: return
        items[itemId] = cur.copy(sourceDeleteState = deleteState, sourceIndexState = indexState)
    }

    override fun renameVaultItem(itemId: String, newDisplayName: String): Boolean {
        check(!closed)
        val cur = items[itemId]?.takeIf { it.status == "COMMITTED" } ?: return false
        items[itemId] = cur.copy(displayName = newDisplayName)
        return true
    }

    override fun deleteVaultItem(itemId: String): Boolean {
        check(!closed)
        deleteRequests.entries.removeIf { it.value.itemId == itemId }
        return items.remove(itemId) != null
    }

    override fun listVaultFolders(): List<String> = emptyList()
    override fun createVaultFolder(name: String) {}
    override fun renameVaultFolder(oldName: String, newName: String) {}
    override fun deleteVaultFolder(name: String) {}
    override fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int = 0

    override fun listVaultItems(): List<VaultItemRecord> {
        check(!closed)
        return items.values.filter { it.status == "COMMITTED" }.toList().reversed()
    }

    override fun listAllVaultItems(): List<VaultItemRecord> {
        check(!closed)
        return items.values.toList().reversed()
    }

    override fun getVaultItem(itemId: String): VaultItemRecord? {
        check(!closed)
        return items[itemId]?.takeIf { it.status == "COMMITTED" }
    }

    override fun findCommittedBySha256AndSize(sha256Hex: String, plaintextSize: Long): VaultItemRecord? {
        check(!closed)
        return items.values.firstOrNull {
            it.status == "COMMITTED" && it.sha256Hex == sha256Hex && it.plaintextSize == plaintextSize
        }
    }

    override fun upsertDeleteRequest(request: DeleteRequestRecord) {
        check(!closed)
        deleteRequests[request.requestId] = request
    }

    override fun getDeleteRequest(requestId: String): DeleteRequestRecord? {
        check(!closed)
        return deleteRequests[requestId]
    }

    override fun listPendingDeleteRequests(): List<DeleteRequestRecord> {
        check(!closed)
        return deleteRequests.values.filter { it.state == "DELETE_UNKNOWN" || it.state == "DELETE_PENDING" }
    }

    override fun listNasServers(): List<app.videoprivate.video_private.nas.NasServerConfig> = emptyList()
    override fun getNasServer(serverId: String): app.videoprivate.video_private.nas.NasServerConfig? = null
    override fun upsertNasServer(server: app.videoprivate.video_private.nas.NasServerConfig) {}
    override fun deleteNasServer(serverId: String) {}

    override fun closeAndCheckpoint() {
        closed = true
    }
}

private class FakeSourceAccessor : SourceFileAccessor {
    val files = linkedMapOf<String, ByteArray>()
    val supportedDeleteUris = mutableSetOf<String>()
    val mediaStoreIndexedUris = mutableSetOf<String>()
    var deleteInvokeCount = 0
    var simulateUserCancel = false
    var simulateCrashAfterInvoke = false

    fun put(uri: String, bytes: ByteArray, deletable: Boolean = true, indexed: Boolean = true) {
        files[uri] = bytes
        if (deletable) supportedDeleteUris.add(uri) else supportedDeleteUris.remove(uri)
        if (indexed) mediaStoreIndexedUris.add(uri) else mediaStoreIndexedUris.remove(uri)
    }

    override fun inspect(uri: String): SourceFileProbe? {
        val bytes = files[uri] ?: return null
        return SourceFileProbe(
            uri = uri,
            exists = true,
            size = bytes.size.toLong(),
            supportsDirectDelete = uri in supportedDeleteUris,
            isMediaStoreUri = uri.startsWith("content://media/")
        )
    }

    override fun openInputStream(uri: String): InputStream? = files[uri]?.let { ByteArrayInputStream(it) }

    override fun executePermanentDelete(uri: String): NativeDeleteExecution {
        deleteInvokeCount++
        if (simulateCrashAfterInvoke) {
            files.remove(uri)
            mediaStoreIndexedUris.remove(uri)
            throw IllegalStateException("simulated crash right after OS delete")
        }
        if (simulateUserCancel) return NativeDeleteExecution.USER_CANCELLED
        if (uri !in supportedDeleteUris) return NativeDeleteExecution.NOT_SUPPORTED
        files.remove(uri)
        mediaStoreIndexedUris.remove(uri)
        return NativeDeleteExecution.EXECUTED
    }

    override fun queryExists(uri: String): SourceExistence {
        return if (files.containsKey(uri)) SourceExistence.EXISTS else SourceExistence.GONE
    }

    override fun queryMediaIndexExists(uri: String): SourceExistence {
        return if (uri in mediaStoreIndexedUris) SourceExistence.EXISTS else SourceExistence.GONE
    }
}

class VaultRecoveryAndDeleteTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun r01AndR02RecoverInterruptedCommitAndRebuildIndexWithoutInheritingDeleteAuth() {
        val root = tempFolder.newFolder("phase1d_recover")
        val db = Phase1DMemoryDb()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase1DTestArgon2()),
            dbOpener = { _, _ -> db },
            delayHandler = {}
        )
        try {
            val sid = manager.setup("私密空间", "Pass1D#Recover".toCharArray()).sessionId!!
            val video1 = Random(11).nextBytes(65536 + 500)
            val video2 = Random(22).nextBytes(40_000)

            // Normal committed item.
            val item1 = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(video1),
                metadata = VprivWriteMeta("v1.mp4", "mp4", "video/mp4"),
                sourceUri = "content://media/external/video/media/1"
            )
            val spaceDir = File(root, "spaces").listFiles()!!.single()

            // Simulate R01 crash: file was written and renamed to final <uuid>.vpriv, but DB commit crashed.
            val orphanUuid = "11111111-1111-4111-8111-111111111111"
            val orphanFile = File(spaceDir, "$orphanUuid.vpriv")
            val unlockedVmk = SlotConfigStore(root, Phase1DTestArgon2())
                .unlock("Pass1D#Recover".toCharArray()) as UnlockOutcome.Success
            VprivWriter.writeToFile(
                targetFile = orphanFile,
                vmk = unlockedVmk.slot.vmk,
                videoStream = ByteArrayInputStream(video2),
                metadata = VprivWriteMeta("recovered.mkv", "mkv", "video/x-matroska")
            )
            db.upsertImportJob("job-crash", orphanUuid, "COMMITTING", null, video2.size.toLong())

            // Simulate interrupted partial temp leftover & corrupted/wrong-space file.
            val staleTmp = File(spaceDir, "22222222-2222-4222-8222-222222222222.vpriv.tmp").apply {
                writeBytes(byteArrayOf(1, 2, 3))
            }
            db.upsertImportJob("job-tmp", "22222222-2222-4222-8222-222222222222", "ENCRYPTING", null, null)

            val corruptFile = File(spaceDir, "33333333-3333-4333-8333-333333333333.vpriv").apply {
                writeBytes("CORRUPT_DATA_NOT_VPRV".toByteArray())
            }
            unlockedVmk.slot.wipe()

            // Run health check + rebuild.
            val report = manager.runHealthCheckAndRebuild(sid)
            assertEquals(1, report.healthyCount)
            assertEquals(1, report.rebuiltCount)
            assertEquals(1, report.corruptedCount)
            assertEquals(1, report.tempCleanedCount)
            assertEquals(0, report.missingCount)

            // Corrupted file MUST be preserved on disk (never auto-deleted!), stale tmp cleaned.
            assertTrue(corruptFile.exists())
            assertFalse(staleTmp.exists())

            // Rebuilt item is now listed, playable, and has NO sourceUri (does not inherit delete auth!).
            val items = manager.listVaultItems(sid)
            assertEquals(2, items.size)
            val rebuilt = items.first { it.fileUuid == orphanUuid }
            assertEquals("recovered.mkv", rebuilt.displayName)
            assertNull(rebuilt.sourceUri)
            assertEquals("KEPT", rebuilt.sourceDeleteState)
            assertNotNull(items.firstOrNull { it.id == item1.id })
        } finally {
            manager.close()
        }
    }

    @Test
    fun lockDuringOriginalCheckStopsReadingAndNeverIssuesDelete() {
        val root = tempFolder.newFolder()
        val accessor = FakeSourceAccessor()
        VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase1DTestArgon2()),
            dbOpener = { _, _ -> Phase1DMemoryDb() },
            delayHandler = {}
        ).use { manager ->
            val sid = manager.setup("私密空间", "Pass1D#Delete".toCharArray()).sessionId!!
            val uri = "content://media/external/video/media/11"
            val video = Random(55).nextBytes(65536 * 3)
            accessor.put(uri, video)
            val item = manager.importCopyOnly(sid, video.inputStream(),
                VprivWriteMeta("video.mp4", "mp4", "video/mp4"), sourceUri = uri)
            var lastRead = 0L
            val result = manager.deleteOriginalVerified(sid, item.id, accessor) {
                if (it.stage == TransferStage.CHECKING_ORIGINAL && it.bytes > 0) {
                    lastRead = it.bytes
                    manager.lock()
                }
            }
            assertEquals(65536L, lastRead)
            assertEquals(DeleteStatus.KEPT, result.deleteStatus)
            assertEquals(0, accessor.deleteInvokeCount)
            assertTrue(accessor.files.containsKey(uri))
        }
    }

    @Test
    fun d01D02D03D04AndR03SafePermanentDeleteVerifiesVaultAndSourceAndReconcilesCrash() {
        val root = tempFolder.newFolder("phase1d_delete")
        val db = Phase1DMemoryDb()
        val accessor = FakeSourceAccessor()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase1DTestArgon2()),
            dbOpener = { _, _ -> db },
            delayHandler = {}
        )
        try {
            val sid = manager.setup("私密空间", "Pass1D#Delete".toCharArray()).sessionId!!

            // 1. D01: Same-length content overwrite after import MUST block deletion!
            val uriReplaced = "content://media/external/video/media/10"
            val origBytes = Random(50).nextBytes(70_000)
            accessor.put(uriReplaced, origBytes, deletable = true)
            val itemReplaced = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(origBytes),
                metadata = VprivWriteMeta("same_len.mp4", "mp4", "video/mp4"),
                sourceUri = uriReplaced
            )
            // Overwrite source with DIFFERENT bytes of EXACT SAME LENGTH!
            val overwrittenSameLen = Random(51).nextBytes(70_000)
            accessor.put(uriReplaced, overwrittenSameLen, deletable = true)
            val mismatchRes = manager.deleteOriginalVerified(sid, itemReplaced.id, accessor)
            assertEquals(DeleteStatus.KEPT, mismatchRes.deleteStatus)
            assertEquals("source_mismatch", mismatchRes.reason)
            assertEquals(0, accessor.deleteInvokeCount)
            assertTrue(accessor.files.containsKey(uriReplaced))

            // 2. D03: Corrupted vault copy MUST block deleting original!
            val uriVaultBad = "content://media/external/video/media/11"
            val bytes2 = Random(52).nextBytes(70_000)
            accessor.put(uriVaultBad, bytes2, deletable = true)
            val itemVaultBad = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(bytes2),
                metadata = VprivWriteMeta("corrupt_copy.mp4", "mp4", "video/mp4"),
                sourceUri = uriVaultBad
            )
            val spaceDir = File(root, "spaces").listFiles()!!.single()
            val vprivFile = File(spaceDir, "${itemVaultBad.fileUuid}.vpriv")
            val raw = vprivFile.readBytes()
            raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
            vprivFile.writeBytes(raw)
            val vaultBadRes = manager.deleteOriginalVerified(sid, itemVaultBad.id, accessor)
            assertEquals(DeleteStatus.KEPT, vaultBadRes.deleteStatus)
            assertEquals("vault_copy_invalid", vaultBadRes.reason)
            assertEquals(0, accessor.deleteInvokeCount)
            assertTrue(accessor.files.containsKey(uriVaultBad))

            // 3. D02: Read-only / unsupported source refuses deletion cleanly.
            val uriReadOnly = "content://browser.provider/share/12"
            val bytes3 = Random(53).nextBytes(40_000)
            accessor.put(uriReadOnly, bytes3, deletable = false, indexed = false)
            val itemReadOnly = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(bytes3),
                metadata = VprivWriteMeta("shared.mp4", "mp4", "video/mp4"),
                sourceUri = uriReadOnly
            )
            val unsupportedRes = manager.deleteOriginalVerified(sid, itemReadOnly.id, accessor)
            assertEquals(DeleteStatus.NOT_SUPPORTED, unsupportedRes.deleteStatus)
            assertEquals(0, accessor.deleteInvokeCount)

            // 4. D02: User cancel does NOT report deleted.
            val uriCancel = "content://media/external/video/media/13"
            val bytes4 = Random(54).nextBytes(40_000)
            accessor.put(uriCancel, bytes4, deletable = true)
            val itemCancel = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(bytes4),
                metadata = VprivWriteMeta("cancel.mp4", "mp4", "video/mp4"),
                sourceUri = uriCancel
            )
            accessor.simulateUserCancel = true
            val cancelRes = manager.deleteOriginalVerified(sid, itemCancel.id, accessor)
            assertEquals(DeleteStatus.KEPT, cancelRes.deleteStatus)
            assertEquals("user_cancelled", cancelRes.reason)
            assertTrue(accessor.files.containsKey(uriCancel))
            accessor.simulateUserCancel = false

            // 5. D04: Valid delete permanently removes source and independently reports MediaStore index sync.
            val okRes = manager.deleteOriginalVerified(sid, itemCancel.id, accessor)
            assertEquals(DeleteStatus.DELETED, okRes.deleteStatus)
            assertEquals(MediaIndexStatus.SYNCED, okRes.indexStatus)
            assertFalse(accessor.files.containsKey(uriCancel))
            assertEquals("DELETED", manager.getVaultItem(sid, itemCancel.id).sourceDeleteState)

            // 6. R03: Crash right after OS delete persists DELETE_UNKNOWN; reconciliation ONLY queries (never re-deletes!).
            val uriCrash = "content://media/external/video/media/14"
            val bytes5 = Random(55).nextBytes(40_000)
            accessor.put(uriCrash, bytes5, deletable = true)
            val itemCrash = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(bytes5),
                metadata = VprivWriteMeta("crash_del.mp4", "mp4", "video/mp4"),
                sourceUri = uriCrash
            )
            accessor.simulateCrashAfterInvoke = true
            val crashRes = manager.deleteOriginalVerified(sid, itemCrash.id, accessor)
            assertEquals(DeleteStatus.UNKNOWN, crashRes.deleteStatus)
            val invokeBeforeReconcile = accessor.deleteInvokeCount
            accessor.simulateCrashAfterInvoke = false

            // Reconcile pending DELETE_UNKNOWN requests: must query only, zero additional delete calls!
            val reconciled = manager.reconcilePendingDeleteRequests(sid, accessor)
            assertEquals(1, reconciled.size)
            assertEquals(DeleteStatus.DELETED, reconciled.single().deleteStatus)
            assertEquals(MediaIndexStatus.SYNCED, reconciled.single().indexStatus)
            assertEquals(invokeBeforeReconcile, accessor.deleteInvokeCount)
            assertEquals("DELETED", manager.getVaultItem(sid, itemCrash.id).sourceDeleteState)
        } finally {
            manager.close()
        }
    }
}
