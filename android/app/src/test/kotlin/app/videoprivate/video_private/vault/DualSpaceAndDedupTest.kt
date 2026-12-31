package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import kotlin.random.Random

private class Phase2FastArgon2 : Argon2Kdf {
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

private class Phase2SpaceMemoryDb(val dbFile: File) : VaultSpaceDatabase {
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
        items[itemId]?.let { items[itemId] = it.copy(status = status) }
    }

    override fun updateVaultItemDeleteState(itemId: String, deleteState: String, indexState: String) {
        check(!closed)
        items[itemId]?.let {
            items[itemId] = it.copy(sourceDeleteState = deleteState, sourceIndexState = indexState)
        }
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

class DualSpaceAndDedupTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pickerRecoveryAfterProcessDeathRequiresOriginalSpaceAndExplicitSingleUse() {
        val root = tempFolder.newFolder("picker_relaunch")
        val dbs = mutableMapOf<File, Phase2SpaceMemoryDb>()
        fun open() = VaultSessionManager(root, SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { file, _ ->
                val db = Phase2SpaceMemoryDb(file)
                db.pendingPickerId = dbs.put(file, db)?.pendingPickerId
                db
            }, delayHandler = {})
        val requestId = open().use { manager ->
            val sid = manager.setup("本地影院", "RealMaster#2026".toCharArray()).sessionId!!
            manager.configureDecoyPassword(sid, "RealMaster#2026".toCharArray(), "GuestPass#1234".toCharArray())
            manager.beginPickerImport(sid)
        }
        val result = ReturnedPickerResult(requestId, "content://media/video/42")
        open().use { manager ->
            assertThrows(SecurityException::class.java) { manager.pickerRecovery("expired", result) }
            val guest = manager.unlock("GuestPass#1234".toCharArray()).snapshot.sessionId!!
            assertNull(manager.pickerRecovery(guest, result))
            assertThrows(IllegalStateException::class.java) { manager.finishPickerImport(guest, requestId, result) }
            val sid = manager.unlock("RealMaster#2026".toCharArray()).snapshot.sessionId!!
            assertFalse(manager.pickerRecovery(sid, null)!!.canResume)
            assertTrue(manager.pickerRecovery(sid, result)!!.canResume)
            assertTrue(manager.listVaultItems(sid).isEmpty())
            assertEquals("content://media/video/42", manager.finishPickerImport(sid, requestId, result))
            assertNull(manager.pickerRecovery(sid, result))
            assertThrows(IllegalStateException::class.java) { manager.finishPickerImport(sid, requestId, result) }
        }
    }

    @Test
    fun stalePickerResultsCannotResumeOrDismissANewerSelection() {
        val root = tempFolder.newFolder("picker_replaced")
        VaultSessionManager(root, SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { file, _ -> Phase2SpaceMemoryDb(file) }).use { manager ->
            val sid = manager.setup("本地影院", "RealMaster#2026".toCharArray()).sessionId!!
            val old = manager.beginPickerImport(sid)
            val current = manager.beginPickerImport(sid)
            val late = ReturnedPickerResult(old, "content://media/video/1")
            assertFalse(manager.pickerRecovery(sid, late)!!.canResume)
            assertThrows(IllegalStateException::class.java) { manager.finishPickerImport(sid, old) }
            assertThrows(IllegalStateException::class.java) { manager.finishPickerImport(sid, current, late) }
            assertEquals(current, manager.pickerRecovery(sid, null)!!.requestId)
            assertNull(manager.pickerRecovery(sid, ReturnedPickerResult(current, null)))
            assertNull(manager.pickerRecovery(sid, null))
        }
    }

    @Test
    fun a04DualSpaceRejectsSamePasswordIsolatesDbsDirsAndBlocksDecoyAdmin() {
        val root = tempFolder.newFolder("phase2_dualspace")
        val dbsByPath = linkedMapOf<String, Phase2SpaceMemoryDb>()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { dbFile, _ ->
                dbsByPath.getOrPut(dbFile.canonicalPath) { Phase2SpaceMemoryDb(dbFile) }.also {
                    // Re-open resets closed flag for subsequent unlock sessions in memory test.
                    if (it.closed) {
                        val fresh = Phase2SpaceMemoryDb(dbFile)
                        fresh.items.putAll(it.items)
                        dbsByPath[dbFile.canonicalPath] = fresh
                    }
                }
                dbsByPath[dbFile.canonicalPath]!!
            },
            delayHandler = {}
        )

        try {
            val realSnap = manager.setup("本地影院", "RealMaster#2026".toCharArray())
            val realSid = realSnap.sessionId!!
            assertEquals(SpaceRole.REAL, realSnap.role)

            // File size must remain fixed 384 bytes before and after enabling decoy space.
            val sizeBefore = File(root, "vault/slots.bin").length()
            assertEquals(SlotConfigStore.FILE_SIZE.toLong(), sizeBefore)

            // A04: Reject setting identical password for decoy space!
            var rejectedSame = false
            try {
                manager.configureDecoyPassword(
                    sessionId = realSid,
                    realPassword = "RealMaster#2026".toCharArray(),
                    decoyPassword = "RealMaster#2026".toCharArray()
                )
            } catch (_: IllegalArgumentException) {
                rejectedSame = true
            }
            assertTrue("Decoy password equal to real password must be rejected", rejectedSame)

            // Configure distinct decoy password.
            manager.configureDecoyPassword(
                sessionId = realSid,
                realPassword = "RealMaster#2026".toCharArray(),
                decoyPassword = "GuestPass#1234".toCharArray()
            )
            assertEquals(sizeBefore, File(root, "vault/slots.bin").length())

            // Import a secret movie into REAL space.
            val realVideo = Random(700).nextBytes(50_000)
            manager.importCopyOnly(
                sessionId = realSid,
                videoStream = ByteArrayInputStream(realVideo),
                metadata = VprivWriteMeta("top_secret.mkv", "mkv", "video/x-matroska")
            )
            assertEquals(1, manager.listVaultItems(realSid).size)

            // Unlock with DECOY password: must close real space, mount separate DB/dir, show ZERO real items!
            val decoyRes = manager.unlock("GuestPass#1234".toCharArray())
            assertEquals(UnlockOutcomeKind.SUCCESS, decoyRes.outcome)
            assertEquals(SpaceRole.DECOY, decoyRes.snapshot.role)
            val decoySid = decoyRes.snapshot.sessionId!!
            assertNotEquals(realSid, decoySid)
            assertEquals(2, dbsByPath.size) // Physically separate DB files!

            // Stale REAL sessionId is strictly rejected while DECOY is active!
            var staleRejected = false
            try {
                manager.listVaultItems(realSid)
            } catch (_: SecurityException) {
                staleRejected = true
            }
            assertTrue(staleRejected)

            // Decoy sees zero real items.
            assertTrue(manager.listVaultItems(decoySid).isEmpty())

            // Decoy session is FORBIDDEN from modifying/configuring decoy settings!
            var decoyAdminBlocked = false
            try {
                manager.configureDecoyPassword(
                    sessionId = decoySid,
                    realPassword = "RealMaster#2026".toCharArray(),
                    decoyPassword = "Hacked#9999".toCharArray()
                )
            } catch (_: SecurityException) {
                decoyAdminBlocked = true
            }
            assertTrue("Decoy space must not access decoy management", decoyAdminBlocked)

            // Unlocking back with REAL password restores real space cleanly.
            val backReal = manager.unlock("RealMaster#2026".toCharArray())
            assertEquals(UnlockOutcomeKind.SUCCESS, backReal.outcome)
            assertEquals(SpaceRole.REAL, backReal.snapshot.role)
            assertEquals(1, manager.listVaultItems(backReal.snapshot.sessionId!!).size)

            // Disabling decoy invalidates decoy password while preserving real space.
            val backSid = backReal.snapshot.sessionId!!
            manager.disableDecoySpace(backSid, "RealMaster#2026".toCharArray())
            assertEquals(sizeBefore, File(root, "vault/slots.bin").length())
            assertEquals(UnlockOutcomeKind.INVALID, manager.unlock("GuestPass#1234".toCharArray()).outcome)
            assertEquals(UnlockOutcomeKind.SUCCESS, manager.unlock("RealMaster#2026".toCharArray()).outcome)
        } finally {
            manager.close()
        }
    }

    @Test
    fun i05DeduplicatesIdenticalVideoWithinSameSpaceWithoutDeletingOriginal() {
        val root = tempFolder.newFolder("phase2_dedup")
        val db = Phase2SpaceMemoryDb(File(root, "mem.db"))
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { _, _ -> db },
            delayHandler = {}
        )
        try {
            val sid = manager.setup("影院", "DedupPass#1".toCharArray()).sessionId!!
            val video = Random(999).nextBytes(70_000)

            val first = manager.importCopyOnlyChecked(
                sessionId = sid,
                videoStream = ByteArrayInputStream(video),
                metadata = VprivWriteMeta("movie.mp4", "mp4", "video/mp4"),
                skipIfDuplicate = true
            )
            assertFalse(first.duplicateSkipped)
            assertEquals(1, manager.listVaultItems(sid).size)

            val second = manager.importCopyOnlyChecked(
                sessionId = sid,
                videoStream = ByteArrayInputStream(video),
                metadata = VprivWriteMeta("movie_copy.mp4", "mp4", "video/mp4"),
                skipIfDuplicate = true
            )
            assertTrue(second.duplicateSkipped)
            assertEquals(first.record.id, second.record.id)
            assertEquals(1, manager.listVaultItems(sid).size)
            // No orphan .tmp or extra .vpriv file left on disk!
            val vprivFiles = File(root, "spaces").walkTopDown().filter { it.isFile && it.name.endsWith(".vpriv") }.toList()
            assertEquals(1, vprivFiles.size)
        } finally {
            manager.close()
        }
    }
}
