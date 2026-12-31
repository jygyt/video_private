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
    val folders = linkedSetOf<String>()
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

    override fun listVaultFolders(): List<String> {
        check(!closed)
        val merged = linkedSetOf<String>()
        merged.addAll(folders)
        items.values.filter { it.status == "COMMITTED" && it.folderName.isNotEmpty() }
            .forEach { merged.add(it.folderName) }
        return merged.sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    override fun createVaultFolder(name: String) {
        check(!closed)
        folders.add(name)
    }

    override fun renameVaultFolder(oldName: String, newName: String) {
        check(!closed)
        folders.remove(oldName)
        folders.add(newName)
        for ((k, v) in items.toMap()) {
            if (v.folderName == oldName) items[k] = v.copy(folderName = newName)
        }
    }

    override fun deleteVaultFolder(name: String) {
        check(!closed)
        folders.remove(name)
        for ((k, v) in items.toMap()) {
            if (v.folderName == name) items[k] = v.copy(folderName = "")
        }
    }

    override fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int {
        check(!closed)
        if (folderName.isNotEmpty()) folders.add(folderName)
        var moved = 0
        for (id in itemIds) {
            val cur = items[id]?.takeIf { it.status == "COMMITTED" } ?: continue
            items[id] = cur.copy(folderName = folderName)
            moved++
        }
        return moved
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

    @Test
    fun renameAndBatchDeleteVaultItemsSanitizesNamesRemovesEncryptedFilesAndIsolatesSpaces() {
        val root = tempFolder.newFolder("vault_manage")
        val dbs = mutableMapOf<String, Phase2SpaceMemoryDb>()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { dbFile, _ ->
                val prev = dbs[dbFile.canonicalPath]
                val opened = if (prev == null) {
                    Phase2SpaceMemoryDb(dbFile)
                } else if (prev.closed) {
                    Phase2SpaceMemoryDb(dbFile).apply { items.putAll(prev.items) }
                } else {
                    prev
                }
                dbs[dbFile.canonicalPath] = opened
                opened
            },
            delayHandler = {}
        )
        try {
            val realSid = manager.setup("主空间", "RealManage#1".toCharArray()).sessionId!!
            manager.configureDecoyPassword(realSid, "RealManage#1".toCharArray(), "DecoyManage#1".toCharArray())

            val a = manager.importCopyOnly(
                realSid,
                ByteArrayInputStream(Random(1).nextBytes(70_000)),
                VprivWriteMeta("alpha.mp4", "mp4", "video/mp4")
            )
            val b = manager.importCopyOnly(
                realSid,
                ByteArrayInputStream(Random(2).nextBytes(70_000)),
                VprivWriteMeta("beta.mkv", "mkv", "video/x-matroska")
            )

            // Rename strips unsafe path traversal chars and preserves extension when omitted.
            val renamed = manager.renameVaultItem(realSid, a.id, "../旅行/片段 01")
            assertEquals("__旅行_片段 01.mp4", renamed.displayName)
            assertEquals("__旅行_片段 01.mp4", manager.getVaultItem(realSid, a.id).displayName)

            // Switch to decoy space and try deleting real space's item -> must delete 0!
            val decoySid = manager.unlock("DecoyManage#1".toCharArray()).snapshot.sessionId!!
            assertEquals(0, manager.deleteVaultItems(decoySid, listOf(a.id, b.id)))

            // Switch back to real space, open a playback grant, then batch delete both items.
            val realSid2 = manager.unlock("RealManage#1".toCharArray()).snapshot.sessionId!!
            manager.createPlaybackGrant(realSid2, a.id)
            val removed = manager.deleteVaultItems(realSid2, listOf(a.id, b.id, "non-existent"))
            assertEquals(2, removed)
            assertTrue(manager.listVaultItems(realSid2).isEmpty())

            val remainingVpriv = File(root, "spaces").walkTopDown()
                .filter { it.isFile && it.name.endsWith(".vpriv") }
                .toList()
            assertTrue("Deleted .vpriv files must be removed from disk", remainingVpriv.isEmpty())
        } finally {
            manager.close()
        }
    }

    @Test
    fun biometricBlobRoundTripActivateAndAutoInvalidateOnCredentialChange() {
        val root = tempFolder.newFolder("bio_vault")
        var invalidations = 0
        val dbs = mutableMapOf<String, Phase2SpaceMemoryDb>()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { dbFile, _ ->
                val prev = dbs[dbFile.canonicalPath]
                val opened = if (prev == null || prev.closed) {
                    Phase2SpaceMemoryDb(dbFile).apply { if (prev != null) items.putAll(prev.items) }
                } else {
                    prev
                }
                dbs[dbFile.canonicalPath] = opened
                opened
            },
            delayHandler = {},
            onBiometricInvalidated = {
                invalidations++
                BiometricBlobCodec.deleteBlob(root)
            }
        )
        try {
            val sid = manager.setup("私密空间", "BioPass#2026".toCharArray()).sessionId!!
            val exported = manager.exportActiveBiometricPayload(sid)
            val plain = BiometricBlobCodec.encodePlaintext(exported)
            val wrapKey = ByteArray(32) { (it + 7).toByte() }
            val iv = ByteArray(12) { (it + 3).toByte() }
            val ct = VaultCrypto.aesGcmEncrypt(wrapKey, iv, plain, ByteArray(0))
            BiometricBlobCodec.writeBlob(root, iv, ct)
            assertTrue(BiometricBlobCodec.hasBlob(root))

            manager.lock()
            assertTrue(manager.status().locked)

            // Unwrap and activate directly via biometric slot without Argon2id.
            val (readIv, readCt) = BiometricBlobCodec.readBlob(root)
            val decoded = BiometricBlobCodec.decodePlaintext(
                VaultCrypto.aesGcmDecrypt(wrapKey, readIv, readCt, ByteArray(0))
            )
            val unlocked = manager.activateBiometricSlot(decoded)
            assertFalse(unlocked.locked)
            assertEquals(SpaceRole.REAL, unlocked.role)

            // Changing password must automatically invalidate & wipe bio_wrap.bin!
            manager.changePassword(
                unlocked.sessionId!!,
                "BioPass#2026".toCharArray(),
                "BioPassV2#2026".toCharArray()
            )
            assertEquals(1, invalidations)
            assertFalse("bio_wrap.bin must be wiped on password change", BiometricBlobCodec.hasBlob(root))
        } finally {
            manager.close()
        }
    }

    @Test
    fun vaultFoldersSupportCreateMoveRenameDeleteWithoutRemovingVideosAndStaySpaceIsolated() {
        val root = tempFolder.newFolder("vault_folders")
        val dbs = mutableMapOf<String, Phase2SpaceMemoryDb>()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, Phase2FastArgon2()),
            dbOpener = { dbFile, _ ->
                val prev = dbs[dbFile.canonicalPath]
                val opened = if (prev == null || prev.closed) {
                    Phase2SpaceMemoryDb(dbFile).apply {
                        if (prev != null) {
                            items.putAll(prev.items)
                            folders.addAll(prev.folders)
                        }
                    }
                } else {
                    prev
                }
                dbs[dbFile.canonicalPath] = opened
                opened
            },
            delayHandler = {}
        )
        try {
            val realSid = manager.setup("主空间", "Folder#2026".toCharArray()).sessionId!!
            manager.configureDecoyPassword(realSid, "Folder#2026".toCharArray(), "DecoyFolder#2026".toCharArray())

            val v1 = manager.importCopyOnly(realSid, ByteArrayInputStream(Random(11).nextBytes(70_000)), VprivWriteMeta("a.mp4", "mp4", "video/mp4"))
            val v2 = manager.importCopyOnly(realSid, ByteArrayInputStream(Random(12).nextBytes(70_000)), VprivWriteMeta("b.mp4", "mp4", "video/mp4"))

            assertEquals(listOf("收藏"), manager.createVaultFolder(realSid, "收藏"))
            assertEquals(2, manager.moveVaultItemsToFolder(realSid, listOf(v1.id, v2.id), "收藏"))
            assertEquals("收藏", manager.getVaultItem(realSid, v1.id).folderName)

            assertEquals(listOf("精选"), manager.renameVaultFolder(realSid, "收藏", "精选"))
            assertEquals("精选", manager.getVaultItem(realSid, v1.id).folderName)
            assertEquals("精选", manager.getVaultItem(realSid, v2.id).folderName)

            // Decoy space must see zero folders from real space!
            val decoySid = manager.unlock("DecoyFolder#2026".toCharArray()).snapshot.sessionId!!
            assertTrue(manager.listVaultFolders(decoySid).isEmpty())

            // Deleting folder in real space preserves both videos and moves them back to ungrouped ("")!
            val realSid2 = manager.unlock("Folder#2026".toCharArray()).snapshot.sessionId!!
            assertTrue(manager.deleteVaultFolder(realSid2, "精选").isEmpty())
            assertEquals(2, manager.listVaultItems(realSid2).size)
            assertEquals("", manager.getVaultItem(realSid2, v1.id).folderName)
        } finally {
            manager.close()
        }
    }
}
