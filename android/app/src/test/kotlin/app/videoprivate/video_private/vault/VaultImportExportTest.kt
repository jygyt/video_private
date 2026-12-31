package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

private class ImportTestArgon2 : Argon2Kdf {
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

private class InMemoryVaultSpaceDb : VaultSpaceDatabase {
    override var pendingPickerId: String? = null
    private val history = mutableMapOf<String, Long>()
    private val items = linkedMapOf<String, VaultItemRecord>()
    val jobs = linkedMapOf<String, String>()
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
        jobs[jobId] = state
    }

    override fun listPendingImportJobs(): List<ImportJobRecord> {
        check(!closed)
        return emptyList()
    }

    override fun commitVaultItem(jobId: String, item: VaultItemRecord) {
        check(!closed)
        items[item.id] = item
        jobs[jobId] = "COMMITTED"
    }

    override fun upsertRebuiltVaultItem(item: VaultItemRecord) {
        check(!closed)
        items[item.id] = item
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
        return items.remove(itemId) != null
    }

    override fun listVaultFolders(): List<String> = emptyList()
    override fun createVaultFolder(name: String) {}
    override fun renameVaultFolder(oldName: String, newName: String) {}
    override fun deleteVaultFolder(name: String) {}
    override fun moveVaultItemsToFolder(itemIds: List<String>, folderName: String): Int = 0

    override fun listVaultItems(): List<VaultItemRecord> {
        check(!closed)
        return items.values.toList().reversed()
    }

    override fun listAllVaultItems(): List<VaultItemRecord> {
        check(!closed)
        return items.values.toList().reversed()
    }

    override fun getVaultItem(itemId: String): VaultItemRecord? {
        check(!closed)
        return items[itemId]
    }

    override fun findCommittedBySha256AndSize(sha256Hex: String, plaintextSize: Long): VaultItemRecord? {
        check(!closed)
        return items.values.firstOrNull { it.sha256Hex == sha256Hex && it.plaintextSize == plaintextSize }
    }

    override fun upsertDeleteRequest(request: DeleteRequestRecord) {
        check(!closed)
    }

    override fun getDeleteRequest(requestId: String): DeleteRequestRecord? {
        check(!closed)
        return null
    }

    override fun listPendingDeleteRequests(): List<DeleteRequestRecord> {
        check(!closed)
        return emptyList()
    }

    override fun listNasServers(): List<app.videoprivate.video_private.nas.NasServerConfig> = emptyList()
    override fun getNasServer(serverId: String): app.videoprivate.video_private.nas.NasServerConfig? = null
    override fun upsertNasServer(server: app.videoprivate.video_private.nas.NasServerConfig) {}
    override fun deleteNasServer(serverId: String) {}

    override fun closeAndCheckpoint() {
        closed = true
    }
}

class VaultImportExportTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val meta = VprivWriteMeta("large.mp4", "mp4", "video/mp4")

    private fun withSession(test: (VaultSessionManager, String) -> Unit) {
        val root = tempFolder.newFolder()
        VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, ImportTestArgon2()),
            dbOpener = { _, _ -> InMemoryVaultSpaceDb() },
            delayHandler = {}
        ).use { manager ->
            test(manager, manager.setup("私密空间", "StrongPass#1C".toCharArray()).sessionId!!)
        }
    }

    @Test
    fun notificationProgressCountsVerificationAndNeverClaimsSuccessBeforeCommit() {
        val size = 10L * 1024 * 1024 * 1024
        val half = TransferProgress(TransferStage.ENCRYPTING, size / 2, size)
        assertEquals(25, half.overallPercent(1, 1))
        assertEquals(75, half.copy(stage = TransferStage.VERIFYING_EXPORT).overallPercent(1, 1))
        assertEquals(62, half.overallPercent(2, 2))
        assertEquals(99, half.copy(stage = TransferStage.VERIFYING_IMPORT, bytes = size).overallPercent(1, 1))
        assertEquals(87, half.copy(stage = TransferStage.CHECKING_ORIGINAL).overallPercent(1, 1, true))
        assertEquals(null, half.copy(total = null).overallPercent(1, 1))
    }

    @Test
    fun progressTracksEachStreamIncludingFinalPartialChunkAndUnknownSourceSize() = withSession { manager, sid ->
        val bytes = Random(33).nextBytes(2 * VprivFormat.DEFAULT_CHUNK_SIZE + 7)
        val events = mutableListOf<TransferProgress>()
        val item = manager.importCopyOnlyChecked(
            sid, bytes.inputStream(), meta, onProgress = { events.add(it) }
        ).record
        val output = ByteArrayOutputStream()
        manager.exportDecrypted(
            sid, item.id, { output }, { output.toByteArray().inputStream() },
            onProgress = { events.add(it) }
        )
        val phases = listOf(TransferStage.ENCRYPTING, TransferStage.VERIFYING_IMPORT,
            TransferStage.EXPORTING, TransferStage.VERIFYING_EXPORT)
        assertEquals(phases, events.map { it.stage }.distinct())
        for (stage in phases) {
            val steps = events.filter { it.stage == stage }
            assertEquals(listOf(0L, 65536L, 131072L, bytes.size.toLong()), steps.map { it.bytes })
            val expected = if (stage == TransferStage.ENCRYPTING) null else bytes.size.toLong()
            assertTrue(steps.all { it.total == expected })
        }
        assertArrayEquals(bytes, output.toByteArray())
    }

    @Test
    fun declaredSizeMismatchAndStalledReadNeverCommitOrLeaveTemporaryFiles() = withSession { manager, sid ->
        val bytes = ByteArray(1234)
        for (declared in listOf(1233L, 1235L)) {
            assertThrows(VprivFormatException::class.java) {
                manager.importCopyOnlyChecked(sid, bytes.inputStream(), meta, expectedSize = declared)
            }
        }
        val stalled = object : ByteArrayInputStream(bytes) {
            private var first = true
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!first) return super.read(b, off, len)
                first = false
                return 0
            }
        }
        assertThrows(VprivFormatException::class.java) {
            manager.importCopyOnly(sid, stalled, meta)
        }
        assertTrue(manager.listVaultItems(sid).isEmpty())
        assertFalse(tempFolder.root.walk().any { it.name.endsWith(".tmp") || it.extension == "vpriv" })
    }

    @Test
    fun lockDuringLastVerificationChunkProtectsOriginalAndPriorImport() = withSession { manager, sid ->
        val original = tempFolder.newFile("source.mp4").apply { writeBytes(Random(22).nextBytes(128)) }
        val kept = manager.importCopyOnly(sid, ByteArray(33).inputStream(), meta)
        assertThrows(VprivFormatException::class.java) {
            original.inputStream().use { input ->
                manager.importCopyOnlyChecked(sid, input, meta, expectedSize = original.length(), onProgress = {
                    if (it.stage == TransferStage.VERIFYING_IMPORT && it.bytes == it.total) manager.lock()
                })
            }
        }
        assertArrayEquals(Random(22).nextBytes(128), original.readBytes())
        assertFalse(tempFolder.root.walk().any { it.name.endsWith(".tmp") })
        assertEquals(kept.fileUuid, tempFolder.root.walk().single { it.extension == "vpriv" }.nameWithoutExtension)
    }

    @Test
    fun lockClosesBlockedProviderReadAndDoesNotPublishTheItem() = withSession { manager, sid ->
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val source = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                closed.await(5, TimeUnit.SECONDS)
                return -1
            }
            override fun close() { closed.countDown() }
        }
        val task = FutureTask {
            runCatching { manager.importCopyOnly(sid, source, meta) }.isFailure
        }
        Thread(task).start()
        try {
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            manager.lock()
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertTrue(task.get(2, TimeUnit.SECONDS))
            assertFalse(tempFolder.root.walk().any { it.name.endsWith(".tmp") || it.extension == "vpriv" })
        } finally {
            source.close()
        }
    }

    @Test
    fun rebuildingCannotTreatAnActiveImportAsAbandoned() = withSession { manager, sid ->
        val bytes = Random(80).nextBytes(1024)
        val result = manager.importCopyOnlyChecked(sid, bytes.inputStream(), meta, onProgress = {
            if (it.stage == TransferStage.VERIFYING_IMPORT && it.bytes == 0L) {
                assertThrows(IllegalStateException::class.java) { manager.runHealthCheckAndRebuild(sid) }
            }
        })
        assertEquals(result.record, manager.listVaultItems(sid).single())
        assertEquals(1, manager.runHealthCheckAndRebuild(sid).healthyCount)
    }

    @Test
    fun lockOnLastExportWriteClosesTargetAndPreventsFalseSuccessWithoutReadback() = withSession { manager, sid ->
        val item = manager.importCopyOnly(sid, ByteArray(333).inputStream(), meta)
        val target = object : ByteArrayOutputStream() {
            var closed = false
            override fun close() { closed = true }
        }
        assertThrows(IOException::class.java) {
            manager.exportDecrypted(sid, item.id, { target }, onProgress = {
                if (it.bytes == it.total) manager.lock()
            })
        }
        assertTrue(target.closed)
        assertTrue(tempFolder.root.walk().any { it.name == "${item.fileUuid}.vpriv" })
    }

    @Test
    fun i01AndP02CopyOnlyImportPlayExportAndLockRevokesAllReadersAndProxy() {
        val root = tempFolder.newFolder("vault_import_root")
        val db = InMemoryVaultSpaceDb()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, ImportTestArgon2()),
            dbOpener = { _, _ -> db },
            delayHandler = {}
        )
        try {
            val sid = manager.setup("私密空间", "StrongPass#1C".toCharArray()).sessionId!!
            val video = Random(303).nextBytes(65536 * 2 + 512)
            val thumb = Random(304).nextBytes(384)
            val sub = "1\n00:00:01,000 --> 00:00:03,000\nExported Sub\n".toByteArray()

            val imported = manager.importCopyOnly(
                sessionId = sid,
                videoStream = ByteArrayInputStream(video),
                metadata = VprivWriteMeta("hdr_sample.mkv", "mkv", "video/x-matroska", 90_000L, 3840, 2160, "image/jpeg"),
                thumbnailBytes = thumb,
                subtitles = listOf(VprivSubtitleInput("zh.srt", "srt", "zh", sub))
            )

            // Stored strictly under internal noBackupRoot/spaces with random UUID filename (no original name!).
            val items = manager.listVaultItems(sid)
            assertEquals(1, items.size)
            assertEquals(imported.id, items.single().id)
            assertEquals("hdr_sample.mkv", items.single().displayName)
            assertEquals(1, items.single().subtitleCount)
            assertTrue(items.single().hasThumbnail)
            assertArrayEquals(thumb, manager.readThumbnail(sid, imported.id))

            val allFiles = root.walkTopDown().filter { it.isFile }.map { it.name }.toList()
            assertFalse(allFiles.any { it.contains("hdr_sample") })
            assertTrue(allFiles.any { it == "${imported.fileUuid}.vpriv" })
            assertFalse(allFiles.any { it.endsWith(".tmp") })

            // Byte-exact decrypted export with readback verification (I01, I04).
            val exportedFile = File(tempFolder.root, "exported.mkv")
            val exportResult = manager.exportDecrypted(
                sessionId = sid,
                itemId = imported.id,
                outputSupplier = { exportedFile.outputStream() },
                readbackInputSupplier = { exportedFile.inputStream() }
            )
            assertTrue(exportResult.readbackVerified)
            assertEquals(video.size.toLong(), exportResult.exportedSize)
            assertArrayEquals(video, exportedFile.readBytes())
            // Export never deletes the vault item.
            assertEquals(1, manager.listVaultItems(sid).size)

            // Playback grant works for both direct VprivReader (Media3) and loopback proxy (MPV).
            val grant = manager.createPlaybackGrant(sid, imported.id)
            assertEquals("vpriv://$sid/${imported.id}", grant.media3Uri)
            val directReader = manager.openDirectVprivReader(sid, imported.id)
            val probeBuf = ByteArray(128)
            assertEquals(128, directReader.readVideoRange(0, 128, probeBuf, 0))
            assertArrayEquals(video.copyOfRange(0, 128), probeBuf)

            val conn = (URL(grant.mpvUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("X-Stream-Token", grant.mpvToken)
            }
            assertEquals(200, conn.responseCode)
            assertArrayEquals(video, conn.inputStream.use { it.readBytes() })
            conn.disconnect()

            // Locking immediately closes direct readers AND revokes proxy stream (P02, A01).
            manager.lock()
            var directFailed = false
            try {
                directReader.readVideoRange(0, 16, probeBuf, 0)
            } catch (_: IOException) {
                directFailed = true
            }
            assertTrue("Direct reader must fail after lock", directFailed)

            val afterLockConn = (URL(grant.mpvUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("X-Stream-Token", grant.mpvToken)
            }
            assertEquals(403, afterLockConn.responseCode)
            afterLockConn.disconnect()
        } finally {
            manager.close()
        }
    }

    @Test
    fun i03CancelledImportCleansTempFileAndLeavesNoCommittedItem() {
        val root = tempFolder.newFolder("vault_cancel_root")
        val db = InMemoryVaultSpaceDb()
        val manager = VaultSessionManager(
            noBackupRoot = root,
            slotStore = SlotConfigStore(root, ImportTestArgon2()),
            dbOpener = { _, _ -> db },
            delayHandler = {}
        )
        try {
            val sid = manager.setup("私密空间", "StrongPass#Cancel".toCharArray()).sessionId!!
            val cancelFlag = AtomicBoolean(false)
            val slowStream = object : InputStream() {
                private var remaining = 65536 * 3
                override fun read(): Int = if (remaining-- > 0) 0x2A else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0) return -1
                    if (remaining <= 65536 * 2) cancelFlag.set(true)
                    val take = minOf(len, remaining)
                    remaining -= take
                    return take
                }
            }

            var failed = false
            try {
                manager.importCopyOnly(
                    sessionId = sid,
                    videoStream = slowStream,
                    metadata = VprivWriteMeta("big.mp4", "mp4", "video/mp4"),
                    cancelled = cancelFlag
                )
            } catch (_: Exception) {
                failed = true
            }
            assertTrue(failed)
            assertTrue(manager.listVaultItems(sid).isEmpty())
            val leftovers = root.walkTopDown().filter { it.isFile && (it.name.endsWith(".tmp") || it.name.endsWith(".vpriv")) }.toList()
            assertTrue("No temp or partial vpriv files may remain", leftovers.isEmpty())
        } finally {
            manager.close()
        }
    }
}
