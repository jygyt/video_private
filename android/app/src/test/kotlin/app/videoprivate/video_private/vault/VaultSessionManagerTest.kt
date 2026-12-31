package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

private class FastTestArgon2 : Argon2Kdf {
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

private class FakeSpaceDatabase(
    val dbFile: File,
    val openedKeyCopy: ByteArray
) : VaultSpaceDatabase {
    override var pendingPickerId: String? = null
    var closedAndCheckpointed: Boolean = false
        private set
    private val history = mutableMapOf<String, Long>()

    override fun savePlaybackHistory(keyHash: String, positionMs: Long, durationMs: Long) {
        check(!closedAndCheckpointed) { "Database already closed" }
        if (durationMs > 0 && durationMs - positionMs <= 2000) {
            history.remove(keyHash)
        } else {
            history[keyHash] = positionMs
        }
    }

    override fun getPlaybackHistory(keyHash: String): Long {
        check(!closedAndCheckpointed) { "Database already closed" }
        return history[keyHash] ?: 0L
    }

    override fun clearPlaybackHistory() {
        check(!closedAndCheckpointed) { "Database already closed" }
        history.clear()
    }

    override fun upsertImportJob(
        jobId: String,
        targetUuid: String,
        state: String,
        sha256Hex: String?,
        expectedSize: Long?
    ) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun listPendingImportJobs(): List<ImportJobRecord> {
        check(!closedAndCheckpointed) { "Database already closed" }
        return emptyList()
    }

    override fun commitVaultItem(jobId: String, item: VaultItemRecord) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun upsertRebuiltVaultItem(item: VaultItemRecord) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun updateVaultItemStatus(itemId: String, status: String) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun updateVaultItemDeleteState(itemId: String, deleteState: String, indexState: String) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun renameVaultItem(itemId: String, newDisplayName: String): Boolean {
        check(!closedAndCheckpointed) { "Database already closed" }
        return false
    }

    override fun deleteVaultItem(itemId: String): Boolean {
        check(!closedAndCheckpointed) { "Database already closed" }
        return false
    }

    override fun listVaultFolders(): List<String> = emptyList()
    override fun createVaultFolder(name: String) {}
    override fun renameVaultFolder(oldName: String, newName: String) {}
    override fun deleteVaultFolder(name: String) {}
    override fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int = 0

    override fun listVaultItems(): List<VaultItemRecord> {
        check(!closedAndCheckpointed) { "Database already closed" }
        return emptyList()
    }

    override fun listAllVaultItems(): List<VaultItemRecord> {
        check(!closedAndCheckpointed) { "Database already closed" }
        return emptyList()
    }

    override fun getVaultItem(itemId: String): VaultItemRecord? {
        check(!closedAndCheckpointed) { "Database already closed" }
        return null
    }

    override fun findCommittedBySha256AndSize(sha256Hex: String, plaintextSize: Long): VaultItemRecord? {
        check(!closedAndCheckpointed) { "Database already closed" }
        return null
    }

    override fun upsertDeleteRequest(request: DeleteRequestRecord) {
        check(!closedAndCheckpointed) { "Database already closed" }
    }

    override fun getDeleteRequest(requestId: String): DeleteRequestRecord? {
        check(!closedAndCheckpointed) { "Database already closed" }
        return null
    }

    override fun listPendingDeleteRequests(): List<DeleteRequestRecord> {
        check(!closedAndCheckpointed) { "Database already closed" }
        return emptyList()
    }

    override fun listNasServers(): List<app.videoprivate.video_private.nas.NasServerConfig> = emptyList()
    override fun getNasServer(serverId: String): app.videoprivate.video_private.nas.NasServerConfig? = null
    override fun upsertNasServer(server: app.videoprivate.video_private.nas.NasServerConfig) {}
    override fun deleteNasServer(serverId: String) {}

    override fun closeAndCheckpoint() {
        closedAndCheckpointed = true
    }
}

class VaultSessionManagerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun finishingWithNoPickerCallbackCannotLeaveTheNextLaunchUnlocked() {
        val root = tempFolder.newFolder("abandoned_picker")
        val manager = VaultSessionManager(
            root, SlotConfigStore(root, FastTestArgon2()),
            dbOpener = { file, key -> FakeSpaceDatabase(file, key.copyOf()) }
        )
        val runtime = VaultAppRuntimeHolder(root, vaultManager = manager)
        try {
            val sid = manager.setup("私密空间", "Passphrase#2026".toCharArray()).sessionId!!
            assertTrue(manager.isSessionValid(sid))
            runtime.onActivityDestroyed(isFinishing = true, isChangingConfigurations = false, pickerAbandoned = true)
            assertTrue(runtime.vaultManager.status().locked)
            assertFalse(manager.isSessionValid(sid))
            val next = manager.unlock("Passphrase#2026".toCharArray()).snapshot.sessionId!!
            runtime.onActivityDestroyed(isFinishing = false, isChangingConfigurations = true, pickerAbandoned = true)
            assertFalse(manager.isSessionValid(next))
        } finally {
            runtime.shutdownForTests()
        }
    }

    @Test
    fun setupUnlockLockInvalidatesOldSessionCheckpointsDbAndWipesVmk() {
        val root = tempFolder.newFolder("no_backup_session")
        val openedDbs = mutableListOf<FakeSpaceDatabase>()
        val delays = mutableListOf<Long>()

        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, FastTestArgon2()),
            dbOpener = { dbFile, dbKey ->
                val db = FakeSpaceDatabase(dbFile, dbKey.copyOf())
                openedDbs.add(db)
                db
            },
            delayHandler = { ms -> delays.add(ms) }
        )

        val initial = manager.status()
        assertEquals(StoreStatus.UNINITIALIZED, initial.storeStatus)
        assertTrue(initial.locked)
        assertNull(initial.sessionId)

        val setup = manager.setup("私密空间", "Passphrase#2026".toCharArray())
        assertEquals(StoreStatus.READY, setup.storeStatus)
        assertFalse(setup.locked)
        val sid1 = setup.sessionId!!
        assertEquals(1, openedDbs.size)
        assertTrue(openedDbs[0].dbFile.canonicalPath.startsWith(File(root, "spaces").canonicalPath))
        assertTrue(File(openedDbs[0].dbFile.parentFile, ".nomedia").exists())

        // Active session can persist history into space DB.
        manager.saveHistory(sid1, "hash-a", 45_000L, 120_000L)
        assertEquals(45_000L, manager.getHistory(sid1, "hash-a"))

        // Locking must close & checkpoint DB and reject any stale sessionId calls (A01).
        manager.lock()
        assertTrue(openedDbs[0].closedAndCheckpointed)
        assertTrue(manager.status().locked)
        assertNull(manager.status().sessionId)
        assertFalse(manager.isSessionValid(sid1))

        assertThrowsSecurity { manager.getHistory(sid1, "hash-a") }
        assertThrowsSecurity { manager.saveHistory(sid1, "hash-a", 10_000L, 120_000L) }
        assertThrowsSecurity { manager.setAutoLockSeconds(sid1, 30) }
        assertThrowsSecurity {
            manager.changePassword(sid1, "Passphrase#2026".toCharArray(), "NewPass#999".toCharArray())
        }

        // Wrong password triggers progressive backoff and stays locked.
        val bad1 = manager.unlock("wrong1".toCharArray())
        assertEquals(UnlockOutcomeKind.INVALID, bad1.outcome)
        val bad2 = manager.unlock("wrong2".toCharArray())
        assertEquals(UnlockOutcomeKind.INVALID, bad2.outcome)
        assertTrue(delays.size == 2 && delays[1] >= delays[0] && delays[1] > 0)

        // Unlock again yields a fresh sessionId with identical HKDF dbKey.
        val unlocked = manager.unlock("Passphrase#2026".toCharArray())
        assertEquals(UnlockOutcomeKind.SUCCESS, unlocked.outcome)
        val sid2 = unlocked.snapshot.sessionId!!
        assertNotEquals(sid1, sid2)
        assertEquals(2, openedDbs.size)
        assertArrayEquals(openedDbs[0].openedKeyCopy, openedDbs[1].openedKeyCopy)
    }

    @Test
    fun changePasswordThroughSessionKeepsSessionAndDbKeyStable() {
        val root = tempFolder.newFolder("no_backup_pwchange")
        val openedDbs = mutableListOf<FakeSpaceDatabase>()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, FastTestArgon2()),
            dbOpener = { dbFile, dbKey ->
                val db = FakeSpaceDatabase(dbFile, dbKey.copyOf())
                openedDbs.add(db)
                db
            },
            delayHandler = {}
        )

        val setup = manager.setup("影院", "OldPass!123".toCharArray())
        val sid = setup.sessionId!!
        manager.changePassword(sid, "OldPass!123".toCharArray(), "NewPass!456".toCharArray())
        assertTrue(manager.isSessionValid(sid))

        manager.lock()
        assertEquals(UnlockOutcomeKind.INVALID, manager.unlock("OldPass!123".toCharArray()).outcome)
        val relogged = manager.unlock("NewPass!456".toCharArray())
        assertEquals(UnlockOutcomeKind.SUCCESS, relogged.outcome)
        assertArrayEquals(openedDbs[0].openedKeyCopy, openedDbs[1].openedKeyCopy)
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected SecurityException for stale session", threw)
    }
}
