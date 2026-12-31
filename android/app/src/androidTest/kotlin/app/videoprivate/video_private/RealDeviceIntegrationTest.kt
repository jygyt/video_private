package app.videoprivate.video_private

import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.videoprivate.video_private.nas.NasProtocol
import app.videoprivate.video_private.nas.NasServerConfig
import app.videoprivate.video_private.vault.AndroidBiometricGate
import app.videoprivate.video_private.vault.DeleteStatus
import app.videoprivate.video_private.vault.LocalFileSourceAccessor
import app.videoprivate.video_private.vault.LocalVideoScanner
import app.videoprivate.video_private.vault.M3u8Parser
import app.videoprivate.video_private.vault.M3u8PlaylistInputStream
import app.videoprivate.video_private.vault.NativeDeleteExecution
import app.videoprivate.video_private.vault.ScannedMediaKind
import app.videoprivate.video_private.vault.SourceExistence
import app.videoprivate.video_private.vault.SourceFileAccessor
import app.videoprivate.video_private.vault.SourceFileProbe
import app.videoprivate.video_private.vault.StoreStatus
import app.videoprivate.video_private.vault.UnlockOutcomeKind
import app.videoprivate.video_private.vault.VaultSessionManager
import app.videoprivate.video_private.vault.VprivAwareDataSourceFactory
import app.videoprivate.video_private.vault.VprivFormat
import app.videoprivate.video_private.vault.VprivSubtitleInput
import app.videoprivate.video_private.vault.VprivWriteMeta
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Isolated on-device ARM64 integration tests for HUAWEI ADY-AL00 / Android 12+.
 * Always operates inside an ephemeral subdirectory under noBackupFilesDir and cleans up in @After,
 * never touching the user's real vault/slots.bin or personal files.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class RealDeviceIntegrationTest {
    private val tag = "VP_DEVICE_TEST"
    private lateinit var sandboxRoot: File
    private val autotestDir = File("/sdcard/Download/vp_autotest")

    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun recordMetric(line: String) {
        Log.w(tag, line)
        runCatching {
            File(context.noBackupFilesDir, "vp_it_metrics.txt").appendText("$line\n")
        }
    }

    @Before
    fun setUp() {
        sandboxRoot = File(context.noBackupFilesDir, "vp_it_sandbox_${UUID.randomUUID()}")
        assertTrue(sandboxRoot.mkdirs())
    }

    @After
    fun tearDown() {
        runCatching { sandboxRoot.deleteRecursively() }
        runCatching { File(autotestDir, "delete_me_m3u8").deleteRecursively() }
    }

    @Test
    fun test01_realArgon2idAndSqlCipherDualSpaceOnDevice() {
        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            assertEquals(StoreStatus.UNINITIALIZED, manager.status().storeStatus)

            val tSetup0 = System.nanoTime()
            val realSnap = manager.setup("真机主空间", "RealMaster#2026!".toCharArray())
            val setupMs = (System.nanoTime() - tSetup0) / 1_000_000L
            recordMetric("REAL_ARGON2_SETUP_MS=$setupMs")
            assertEquals(StoreStatus.READY, realSnap.storeStatus)
            assertFalse(realSnap.locked)
            val realSessionId = requireNotNull(realSnap.sessionId)
            assertEquals("real", realSnap.role?.name?.lowercase())

            // Verify real SQLCipher DB file on disk is NOT plaintext SQLite!
            val spacesDir = File(sandboxRoot, "spaces")
            val realSpaceDirs = spacesDir.listFiles { f -> f.isDirectory }.orEmpty()
            assertEquals(1, realSpaceDirs.size)
            val realDbFile = File(realSpaceDirs[0], "vault.db")
            assertTrue("SQLCipher DB file must exist", realDbFile.isFile && realDbFile.length() > 0L)
            val header16 = ByteArray(16)
            FileInputStream(realDbFile).use { assertEquals(16, it.read(header16)) }
            val headerStr = String(header16, StandardCharsets.US_ASCII)
            assertFalse("SQLCipher DB must NOT be plaintext SQLite", headerStr.startsWith("SQLite format 3"))
            assertTrue(".nomedia must exist in internal space dir", File(realSpaceDirs[0], ".nomedia").isFile)

            // Configure decoy space from real space
            manager.configureDecoyPassword(
                realSessionId,
                "RealMaster#2026!".toCharArray(),
                "DecoyPass#2026!".toCharArray()
            )

            // Lock and measure real 2-slot sequential Argon2id unlock latency
            manager.lock()
            assertTrue(manager.status().locked)

            val tWrong0 = System.nanoTime()
            val wrongRes = manager.unlock("WrongPass#9999".toCharArray())
            val wrongMs = (System.nanoTime() - tWrong0) / 1_000_000L
            recordMetric("REAL_ARGON2_WRONG_UNLOCK_2SLOTS_MS=$wrongMs")
            assertEquals(UnlockOutcomeKind.INVALID, wrongRes.outcome)

            val tDecoy0 = System.nanoTime()
            val decoyRes = manager.unlock("DecoyPass#2026!".toCharArray())
            val decoyMs = (System.nanoTime() - tDecoy0) / 1_000_000L
            recordMetric("REAL_ARGON2_DECOY_UNLOCK_2SLOTS_MS=$decoyMs")
            assertEquals(UnlockOutcomeKind.SUCCESS, decoyRes.outcome)
            assertEquals("decoy", decoyRes.snapshot.role?.name?.lowercase())
            val decoySessionId = requireNotNull(decoyRes.snapshot.sessionId)

            // Verify physically distinct decoy space dir + encrypted DB
            val twoSpaceDirs = spacesDir.listFiles { f -> f.isDirectory }.orEmpty()
            assertEquals(2, twoSpaceDirs.size)

            // Decoy space must reject decoy management calls
            var decoyDenied = false
            try {
                manager.disableDecoySpace(decoySessionId, "DecoyPass#2026!".toCharArray())
            } catch (_: SecurityException) {
                decoyDenied = true
            }
            assertTrue("Decoy space must deny disableDecoySpace", decoyDenied)

            // Re-unlock real space & test password change
            val tReal0 = System.nanoTime()
            val realRes = manager.unlock("RealMaster#2026!".toCharArray())
            val realMs = (System.nanoTime() - tReal0) / 1_000_000L
            recordMetric("REAL_ARGON2_REAL_UNLOCK_2SLOTS_MS=$realMs")
            assertEquals(UnlockOutcomeKind.SUCCESS, realRes.outcome)
            val sid2 = requireNotNull(realRes.snapshot.sessionId)

            manager.changePassword(
                sid2,
                "RealMaster#2026!".toCharArray(),
                "RealMasterV2#2026!".toCharArray()
            )
            manager.lock()
            assertEquals(UnlockOutcomeKind.INVALID, manager.unlock("RealMaster#2026!".toCharArray()).outcome)
            assertEquals(UnlockOutcomeKind.SUCCESS, manager.unlock("RealMasterV2#2026!".toCharArray()).outcome)
        }
    }

    @Test
    fun test02_realScannerM3u8AggregationAes128ImportDedupRebuildExportDelete() {
        assumeTrue("Synthetic media dir missing: $autotestDir", autotestDir.isDirectory)

        val scanned = LocalVideoScanner.scan(autotestDir)
        recordMetric("SCANNER_ITEMS=${scanned.size}: ${scanned.joinToString { "${it.displayName}(${it.kind},segs=${it.segmentCount},browser=${it.isBrowserDownload})" }}")

        // Must find sample_sdr.mp4, sample_hdr10.mkv, sample_m3u8_plain (1 bundle), sample_m3u8_aes (1 bundle)
        // and ZERO loose seg_000.ts / seg_001.ts / seg_002.ts!
        assertFalse("Loose .ts segments must be hidden", scanned.any { it.ext == "ts" })
        val sdr = scanned.firstOrNull { it.displayName == "sample_sdr.mp4" }
        val hdr = scanned.firstOrNull { it.displayName == "sample_hdr10.mkv" }
        val m3u8Plain = scanned.firstOrNull { it.kind == ScannedMediaKind.M3U8_BUNDLE && it.path.contains("sample_m3u8_plain") }
        val m3u8Aes = scanned.firstOrNull { it.kind == ScannedMediaKind.M3U8_BUNDLE && it.path.contains("sample_m3u8_aes") }
        assertNotNull("sample_sdr.mp4 not scanned", sdr)
        assertNotNull("sample_hdr10.mkv not scanned", hdr)
        assertNotNull("sample_m3u8_plain not aggregated", m3u8Plain)
        assertNotNull("sample_m3u8_aes not aggregated", m3u8Aes)
        assertEquals(3, m3u8Plain!!.segmentCount)
        assertEquals(3, m3u8Aes!!.segmentCount)

        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            val realSid = requireNotNull(manager.setup("扫描测试", "ScanPass#2026!".toCharArray()).sessionId)
            manager.configureDecoyPassword(realSid, "ScanPass#2026!".toCharArray(), "DecoyScan#2026!".toCharArray())

            // 1. Import SDR MP4 with full SHA-256 verification + encrypted subtitle
            val sdrFile = File(sdr!!.path)
            val sdrOrigSha = sha256File(sdrFile)
            val srtBytes = "1\n00:00:00,000 --> 00:00:02,500\nReal Device Subtitle OK\n".toByteArray(StandardCharsets.UTF_8)
            val sdrImport = FileInputStream(sdrFile).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = realSid,
                    videoStream = input,
                    metadata = VprivWriteMeta("sample_sdr.mp4", "mp4", "video/mp4", 3000L, 1280, 720),
                    subtitles = listOf(VprivSubtitleInput("test.srt", "srt", "zh", srtBytes)),
                    sourceUri = "file://${sdrFile.absolutePath}",
                    skipIfDuplicate = true
                )
            }
            assertFalse(sdrImport.duplicateSkipped)
            assertEquals(sdrOrigSha, sdrImport.record.sha256Hex)

            // 2. Same-space dedup (I05): re-importing same SDR MP4 skips without deleting source
            val dupCheck = FileInputStream(sdrFile).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = realSid,
                    videoStream = input,
                    metadata = VprivWriteMeta("sample_sdr.mp4", "mp4", "video/mp4", 3000L, 1280, 720),
                    sourceUri = "file://${sdrFile.absolutePath}",
                    skipIfDuplicate = true
                )
            }
            assertTrue("Duplicate in same space must be skipped", dupCheck.duplicateSkipped)
            assertEquals(sdrImport.record.id, dupCheck.record.id)
            assertTrue("Original file must still exist after duplicate skip", sdrFile.isFile)

            // 3. Import 10-bit HDR10 MKV
            val hdrFile = File(hdr!!.path)
            val hdrImport = FileInputStream(hdrFile).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = realSid,
                    videoStream = input,
                    metadata = VprivWriteMeta("sample_hdr10.mkv", "mkv", "video/x-matroska", 3000L, 1280, 720),
                    skipIfDuplicate = true
                )
            }
            assertFalse(hdrImport.duplicateSkipped)

            // 4. Import AES-128 encrypted M3U8 bundle via streaming decrypt+merge into single .vpriv!
            val parsedAes = requireNotNull(M3u8Parser.parseLocalPlaylist(File(m3u8Aes.path)))
            assertTrue("Parsed M3U8 must detect AES-128 key", parsedAes.hasAes128Key)
            val aesImport = M3u8PlaylistInputStream(parsedAes).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = realSid,
                    videoStream = input,
                    metadata = VprivWriteMeta("sample_m3u8_aes.ts", "ts", "video/mp2t", parsedAes.totalDurationMs, 640, 360),
                    skipIfDuplicate = true
                )
            }
            assertFalse(aesImport.duplicateSkipped)
            assertTrue("Merged AES-128 TS plaintext size should be > 700KB", aesImport.record.plaintextSize > 700_000L)
            recordMetric("M3U8_AES_MERGED_PLAINTEXT_BYTES=${aesImport.record.plaintextSize}")

            // 5. Byte-exact export verification
            val exportedFile = File(sandboxRoot, "exported_sdr.mp4")
            val exportRes = manager.exportDecrypted(
                sessionId = realSid,
                itemId = sdrImport.record.id,
                outputSupplier = { FileOutputStream(exportedFile) },
                readbackInputSupplier = { FileInputStream(exportedFile) }
            )
            assertTrue(exportRes.readbackVerified)
            assertEquals(sdrOrigSha, exportRes.sha256Hex)
            assertEquals(sdrOrigSha, sha256File(exportedFile))

            // 6. Verified permanent deletion of a disposable M3U8 bundle copy (D01-D04)
            val deleteDir = File(autotestDir, "delete_me_m3u8")
            deleteDir.mkdirs()
            File(autotestDir, "sample_m3u8_plain").listFiles().orEmpty().forEach { src ->
                src.copyTo(File(deleteDir, src.name), overwrite = true)
            }
            val delPlaylist = File(deleteDir, "index.m3u8")
            val delParsed = requireNotNull(M3u8Parser.parseLocalPlaylist(delPlaylist))
            val delItem = M3u8PlaylistInputStream(delParsed).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = realSid,
                    videoStream = input,
                    metadata = VprivWriteMeta("delete_me.ts", "ts", "video/mp2t", delParsed.totalDurationMs, 640, 360),
                    sourceUri = "m3u8://${delPlaylist.absolutePath}",
                    skipIfDuplicate = false
                )
            }.record
            val localAccessor = object : SourceFileAccessor {
                override fun inspect(uri: String): SourceFileProbe? = LocalFileSourceAccessor.inspect(uri)
                override fun openInputStream(uri: String): InputStream? = LocalFileSourceAccessor.openInputStream(uri)
                override fun executePermanentDelete(uri: String): NativeDeleteExecution =
                    LocalFileSourceAccessor.executePermanentDelete(uri)
                override fun queryExists(uri: String): SourceExistence = LocalFileSourceAccessor.queryExists(uri)
                override fun queryMediaIndexExists(uri: String): SourceExistence = SourceExistence.GONE
            }
            val delOutcome = manager.deleteOriginalVerified(realSid, delItem.id, localAccessor)
            val remaining = deleteDir.listFiles()?.map { it.name }.orEmpty()
            recordMetric("M3U8_DELETE_OUTCOME=${delOutcome.deleteStatus}/${delOutcome.reason},remaining=$remaining")
            assertEquals(DeleteStatus.DELETED, delOutcome.deleteStatus)
            assertFalse("Playlist file must be permanently deleted", delPlaylist.exists())
            assertFalse("seg_000.ts must be deleted from original path", File(deleteDir, "seg_000.ts").exists())
            assertFalse("seg_001.ts must be deleted from original path", File(deleteDir, "seg_001.ts").exists())
            assertFalse("seg_002.ts must be deleted from original path", File(deleteDir, "seg_002.ts").exists())
            if (delOutcome.reason == "deleted_vendor_recycle_shadow") {
                assertTrue("Vendor shadow reason must correspond to .hwbk files", remaining.any { it.endsWith(".hwbk") })
            } else {
                assertTrue("Non-shadow OS must leave no remaining files: $remaining", remaining.isEmpty())
                assertFalse("Empty M3U8 folder must be cleaned", deleteDir.exists())
            }

            // 7. DB-less index rebuild (R01-R03): delete SQLCipher DB and rebuild from 4 .vpriv files!
            val realSpaceDir = File(sandboxRoot, "spaces").listFiles { f -> f.isDirectory }!!.first()
            manager.lock()
            assertTrue(File(realSpaceDir, "vault.db").delete())
            File(realSpaceDir, "vault.db-wal").delete()
            File(realSpaceDir, "vault.db-shm").delete()

            val sidAfterLoss = requireNotNull(manager.unlock("ScanPass#2026!".toCharArray()).snapshot.sessionId)
            assertEquals(0, manager.listVaultItems(sidAfterLoss).size)
            val health = manager.runHealthCheckAndRebuild(sidAfterLoss)
            recordMetric("DB_REBUILD_HEALTH=rebuilt:${health.rebuiltCount},corrupted:${health.corruptedCount},missing:${health.missingCount}")
            assertEquals(4, health.rebuiltCount)
            assertEquals(0, health.corruptedCount)
            assertEquals(0, health.missingCount)
            assertEquals(4, manager.listVaultItems(sidAfterLoss).size)

            // 8. Decoy space must NOT see Real space items and must allow independent import of same SDR file
            val decoySid = requireNotNull(manager.unlock("DecoyScan#2026!".toCharArray()).snapshot.sessionId)
            assertEquals(0, manager.listVaultItems(decoySid).size)
            val decoyImport = FileInputStream(sdrFile).use { input ->
                manager.importCopyOnlyChecked(
                    sessionId = decoySid,
                    videoStream = input,
                    metadata = VprivWriteMeta("sample_sdr.mp4", "mp4", "video/mp4", 3000L, 1280, 720),
                    skipIfDuplicate = true
                )
            }
            assertFalse("Same file in Decoy space must NOT be blocked by Real space", decoyImport.duplicateSkipped)
        }
    }

    @UnstableApi
    @Test
    fun test03_realMedia3HardwareDecodeVprivSdrHdr10AndMergedM3u8() {
        assumeTrue("Synthetic media dir missing: $autotestDir", autotestDir.isDirectory)

        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            val sid = requireNotNull(manager.setup("播放测试", "PlayPass#2026!".toCharArray()).sessionId)

            val srtBytes = "1\n00:00:00,000 --> 00:00:02,500\nEncrypted Subtitle Track\n".toByteArray(StandardCharsets.UTF_8)
            val sdrRec = FileInputStream(File(autotestDir, "sample_sdr.mp4")).use { input ->
                manager.importCopyOnly(
                    sid, input, VprivWriteMeta("sample_sdr.mp4", "mp4", "video/mp4", 3000L, 1280, 720),
                    subtitles = listOf(VprivSubtitleInput("zh.srt", "srt", "zh", srtBytes))
                )
            }
            val hdrRec = FileInputStream(File(autotestDir, "sample_hdr10.mkv")).use { input ->
                manager.importCopyOnly(
                    sid, input, VprivWriteMeta("sample_hdr10.mkv", "mkv", "video/x-matroska", 3000L, 1280, 720)
                )
            }
            val parsedAes = requireNotNull(M3u8Parser.parseLocalPlaylist(File(autotestDir, "sample_m3u8_aes/index.m3u8")))
            val m3u8Rec = M3u8PlaylistInputStream(parsedAes).use { input ->
                manager.importCopyOnly(
                    sid, input, VprivWriteMeta("sample_m3u8_aes.ts", "ts", "video/mp2t", parsedAes.totalDurationMs, 640, 360)
                )
            }

            // 1. SDR MP4 via vpriv:// + encrypted vpriv-sub:// subtitle
            val sdrGrant = manager.createPlaybackGrant(sid, sdrRec.id)
            val sdrReport = playAndSeekWithMedia3(
                manager = manager,
                uri = Uri.parse(sdrGrant.media3Uri),
                subtitles = sdrGrant.media3Subtitles
            )
            recordMetric("MEDIA3_VPRIV_SDR=$sdrReport")
            assertNull("SDR playback error: ${sdrReport.error}", sdrReport.error)
            assertEquals(1280, sdrReport.width)
            assertEquals(720, sdrReport.height)
            assertTrue("SDR duration should be >= 2500ms, got ${sdrReport.durationMs}", sdrReport.durationMs >= 2500L)
            assertTrue("SDR seek should succeed", sdrReport.seekSucceeded)
            assertTrue("Encrypted vpriv-sub:// subtitle track should load", sdrReport.hasTextTrack)
            manager.closePlaybackGrant(sdrGrant.streamId)

            // 2. 10-bit HDR10 HEVC MKV via vpriv://
            val hdrGrant = manager.createPlaybackGrant(sid, hdrRec.id)
            val hdrReport = playAndSeekWithMedia3(
                manager = manager,
                uri = Uri.parse(hdrGrant.media3Uri),
                subtitles = emptyList()
            )
            recordMetric("MEDIA3_VPRIV_HDR10=$hdrReport")
            assertNull("HDR10 playback error: ${hdrReport.error}", hdrReport.error)
            assertEquals(1280, hdrReport.width)
            assertEquals(720, hdrReport.height)
            assertEquals("HDR10 BT.2020 colorSpace must be preserved", C.COLOR_SPACE_BT2020, hdrReport.colorSpace)
            assertEquals("HDR10 ST2084 PQ colorTransfer must be preserved", C.COLOR_TRANSFER_ST2084, hdrReport.colorTransfer)
            assertTrue("HDR10 seek should succeed", hdrReport.seekSucceeded)
            manager.closePlaybackGrant(hdrGrant.streamId)

            // 3. AES-128 M3U8 merged single .vpriv via vpriv://
            val m3u8Grant = manager.createPlaybackGrant(sid, m3u8Rec.id)
            val m3u8Report = playAndSeekWithMedia3(
                manager = manager,
                uri = Uri.parse(m3u8Grant.media3Uri),
                subtitles = emptyList()
            )
            recordMetric("MEDIA3_VPRIV_M3U8_AES=$m3u8Report")
            assertNull("Merged M3U8 playback error: ${m3u8Report.error}", m3u8Report.error)
            assertEquals(640, m3u8Report.width)
            assertEquals(360, m3u8Report.height)
            assertTrue("Merged M3U8 seek should succeed", m3u8Report.seekSucceeded)
            manager.closePlaybackGrant(m3u8Grant.streamId)
        }
    }

    @Test
    fun test04_realLocalMediaProxyLoopbackAndSecurityOnDevice() {
        assumeTrue("Synthetic media dir missing: $autotestDir", autotestDir.isDirectory)
        val sdrFile = File(autotestDir, "sample_sdr.mp4")
        val originalBytes = sdrFile.readBytes()

        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            val sid = requireNotNull(manager.setup("代理测试", "ProxyPass#2026!".toCharArray()).sessionId)
            val rec = FileInputStream(sdrFile).use { input ->
                manager.importCopyOnly(sid, input, VprivWriteMeta("sample_sdr.mp4", "mp4", "video/mp4", 3000L, 1280, 720))
            }
            val grant = manager.createPlaybackGrant(sid, rec.id)
            val uri = URI(grant.mpvUrl)

            // 1. Raw socket (simulates libmpv / FFmpeg): missing token -> 403
            val unauth = rawHttpGet(uri.host, uri.port, uri.rawPath, emptyMap())
            assertEquals(403, unauth.statusCode)

            // 2. Raw socket with valid X-Stream-Token + mid-file Range -> 206 byte-exact!
            val start = 131_072
            val end = start + 8191
            val rangeRes = rawHttpGet(
                uri.host,
                uri.port,
                uri.rawPath,
                mapOf("X-Stream-Token" to grant.mpvToken, "Range" to "bytes=$start-$end")
            )
            assertEquals(206, rangeRes.statusCode)
            assertArrayEquals(originalBytes.copyOfRange(start, end + 1), rangeRes.body)

            // 3. Check Android Java HttpURLConnection cleartext behavior on 127.0.0.1!
            val javaHttpResult = runCatching {
                val conn = (URL(grant.mpvUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("X-Stream-Token", grant.mpvToken)
                    setRequestProperty("Range", "bytes=0-15")
                }
                try {
                    conn.responseCode
                } finally {
                    conn.disconnect()
                }
            }
            recordMetric("JAVA_HTTP_127_0_0_1_RESULT=${javaHttpResult.fold({ "HTTP_$it" }, { "${it.javaClass.simpleName}:${it.message}" })}")
            assertEquals("127.0.0.1 loopback HttpURLConnection must succeed", 206, javaHttpResult.getOrNull())

            // 4. Locking vault must immediately revoke proxy token -> 403
            manager.lock()
            val afterLock = rawHttpGet(
                uri.host,
                uri.port,
                uri.rawPath,
                mapOf("X-Stream-Token" to grant.mpvToken, "Range" to "bytes=0-15")
            )
            assertEquals(403, afterLock.statusCode)
        }
    }

    @UnstableApi
    @Test
    fun test05_realNasLoopbackWebDavBoundedCacheAndMedia3Stream() {
        assumeTrue("Synthetic media dir missing: $autotestDir", autotestDir.isDirectory)
        val sdrBytes = File(autotestDir, "sample_sdr.mp4").readBytes()
        val srtBytes = "1\n00:00:00,000 --> 00:00:02,000\nNAS WebDAV Subtitle\n".toByteArray(StandardCharsets.UTF_8)

        val server = LoopbackWebDavTestServer(sdrBytes, srtBytes)
        try {
            VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
                val sid = requireNotNull(manager.setup("NAS测试", "NasPass#2026!".toCharArray()).sessionId)
                manager.configureDecoyPassword(sid, "NasPass#2026!".toCharArray(), "DecoyNas#2026!".toCharArray())

                val saved = manager.saveNasServer(
                    sid,
                    NasServerConfig(
                        id = "",
                        name = "Loopback WebDAV",
                        protocol = NasProtocol.WEBDAV,
                        baseUrl = "http://127.0.0.1:${server.port}/dav/",
                        allowPlaintextNoAuth = true
                    )
                )
                assertEquals(1, manager.listNasServers(sid).size)

                // Browse PROPFIND + subtitle pairing
                val entries = manager.browseNasDirectory(sid, saved.id, "")
                recordMetric("NAS_WEBDAV_ENTRIES=${entries.map { "${it.name}(subs=${it.pairedSubtitles.size})" }}")
                val video = entries.firstOrNull { it.name == "movie.mp4" }
                assertNotNull("WebDAV movie.mp4 not listed", video)
                assertEquals(1, video!!.pairedSubtitles.size)

                // Play via nas:// + nas-sub:// through Media3!
                val nasGrant = manager.createNasPlaybackGrant(
                    sessionId = sid,
                    serverId = saved.id,
                    remotePath = video.path,
                    displayName = video.name,
                    mime = video.mime,
                    subtitles = video.pairedSubtitles
                )
                val report = playAndSeekWithMedia3(
                    manager = manager,
                    uri = Uri.parse(nasGrant.media3Uri),
                    subtitles = nasGrant.media3Subtitles
                )
                recordMetric("MEDIA3_NAS_WEBDAV=$report,rangeHits=${server.rangeRequests.get()}")
                assertNull("NAS playback error: ${report.error}", report.error)
                assertEquals(1280, report.width)
                assertEquals(720, report.height)
                assertTrue("NAS seek should succeed", report.seekSucceeded)
                assertTrue("NAS subtitle track should load", report.hasTextTrack)
                manager.closePlaybackGrant(nasGrant.streamId)

                // Verify Decoy space has ZERO NAS servers (space isolation)
                val decoySid = requireNotNull(manager.unlock("DecoyNas#2026!".toCharArray()).snapshot.sessionId)
                assertEquals(0, manager.listNasServers(decoySid).size)
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun test06_antiScanSandboxAudit() {
        val extAndroidData = File("/sdcard/Android/data/${context.packageName}")
        assertFalse("External Android/data dir must NOT exist", extAndroidData.exists())

        val sharedPrefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        assertFalse("shared_prefs dir must NOT exist", sharedPrefsDir.exists())

        val cacheFiles = context.cacheDir.listFiles().orEmpty()
        recordMetric("CACHE_DIR_ENTRIES=${cacheFiles.size}")
        assertEquals("cache/ must contain zero leaked video/temp files", 0, cacheFiles.size)
    }

    @Test
    fun test07_realVaultRenameDeleteAndBiometricAvailabilityOnDevice() {
        assumeTrue("Synthetic media dir missing: $autotestDir", autotestDir.isDirectory)
        val bioAvailable = AndroidBiometricGate(sandboxRoot).isAvailable(context)
        recordMetric("BIOMETRIC_STRONG_AVAILABLE=$bioAvailable")

        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            val sid = requireNotNull(manager.setup("管理测试", "Manage#2026!".toCharArray()).sessionId)
            val sdrFile = File(autotestDir, "sample_sdr.mp4")
            val a = FileInputStream(sdrFile).use { input ->
                manager.importCopyOnly(sid, input, VprivWriteMeta("old_name.mp4", "mp4", "video/mp4", 3000L, 1280, 720))
            }
            val renamed = manager.renameVaultItem(sid, a.id, "华为真机重命名")
            assertEquals("华为真机重命名.mp4", renamed.displayName)
            assertEquals("华为真机重命名.mp4", manager.getVaultItem(sid, a.id).displayName)

            // Verify real SQLCipher v5 folder create -> move -> rename -> delete (keeps video!)
            assertEquals(listOf("影集"), manager.createVaultFolder(sid, "影集"))
            assertEquals(1, manager.moveVaultItemsToFolder(sid, listOf(a.id), "影集"))
            assertEquals("影集", manager.getVaultItem(sid, a.id).folderName)
            assertEquals(listOf("私藏"), manager.renameVaultFolder(sid, "影集", "私藏"))
            assertEquals("私藏", manager.getVaultItem(sid, a.id).folderName)
            assertTrue(manager.deleteVaultFolder(sid, "私藏").isEmpty())
            assertEquals("", manager.getVaultItem(sid, a.id).folderName)

            val deletedCount = manager.deleteVaultItems(sid, listOf(a.id))
            assertEquals(1, deletedCount)
            assertTrue(manager.listVaultItems(sid).isEmpty())
            val remainingVpriv = File(sandboxRoot, "spaces").walkTopDown()
                .filter { it.isFile && it.name.endsWith(".vpriv") }.toList()
            assertTrue("Deleted .vpriv file must be removed from disk", remainingVpriv.isEmpty())
            recordMetric("VAULT_RENAME_DELETE_OK=true")
        }
    }

    @UnstableApi
    @Test
    fun test08_realLibmpvNativeLoadAndAc3AudioProbe() {
        // 1. Confirm media_kit's native libmpv.so + FFmpeg loads cleanly on ARM64 device.
        System.loadLibrary("mpv")
        recordMetric("LIBMPV_NATIVE_LOAD=OK")

        // 2. Probe Media3 audio track support on a synthetic AC-3 MKV if pushed.
        val ac3File = File(autotestDir, "sample_ac3.mkv")
        assumeTrue("sample_ac3.mkv missing", ac3File.isFile)
        VaultSessionManager(sandboxRoot, delayHandler = {}).use { manager ->
            val sid = requireNotNull(manager.setup("AC3探测", "Ac3Pass#2026!".toCharArray()).sessionId)
            val rec = FileInputStream(ac3File).use { input ->
                manager.importCopyOnly(sid, input, VprivWriteMeta("sample_ac3.mkv", "mkv", "video/x-matroska", 2000L, 640, 360))
            }
            val grant = manager.createPlaybackGrant(sid, rec.id)
            val mainHandler = Handler(Looper.getMainLooper())
            val latch = CountDownLatch(1)
            val audioSupportRef = AtomicReference("UNKNOWN")
            val exoRef = AtomicReference<ExoPlayer?>(null)
            val stRef = AtomicReference<SurfaceTexture?>(null)
            val surfRef = AtomicReference<Surface?>(null)
            mainHandler.post {
                val st = SurfaceTexture(0)
                val surf = Surface(st)
                stRef.set(st)
                surfRef.set(surf)
                val exo = ExoPlayer.Builder(context)
                    .setMediaSourceFactory(DefaultMediaSourceFactory(VprivAwareDataSourceFactory(context, manager)))
                    .build()
                exoRef.set(exo)
                exo.setVideoSurface(surf)
                exo.volume = 0f
                exo.addListener(object : Player.Listener {
                    override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                        val audios = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                        if (audios.isNotEmpty()) {
                            val allUnsupported = audios.all { g ->
                                (0 until g.length).all { i ->
                                    g.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_SUBTYPE ||
                                        g.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_TYPE
                                }
                            }
                            audioSupportRef.set(if (allUnsupported) "UNSUPPORTED_TRIGGERS_MPV_FALLBACK" else "SUPPORTED_BY_MEDIA3")
                            latch.countDown()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        audioSupportRef.set("ERROR:${error.errorCodeName}")
                        latch.countDown()
                    }
                })
                exo.setMediaItem(MediaItem.fromUri(Uri.parse(grant.media3Uri)))
                exo.prepare()
            }
            latch.await(10, TimeUnit.SECONDS)
            val rel = CountDownLatch(1)
            mainHandler.post {
                exoRef.get()?.release()
                surfRef.get()?.release()
                stRef.get()?.release()
                rel.countDown()
            }
            rel.await(5, TimeUnit.SECONDS)
            manager.closePlaybackGrant(grant.streamId)
            recordMetric("MEDIA3_AC3_AUDIO_PROBE=${audioSupportRef.get()}")
            assertTrue(
                "AC-3 audio must be classified clearly, got ${audioSupportRef.get()}",
                audioSupportRef.get() == "UNSUPPORTED_TRIGGERS_MPV_FALLBACK" ||
                    audioSupportRef.get() == "SUPPORTED_BY_MEDIA3"
            )
        }
    }

    @Test
    fun test09_realFastFullScanOnDeviceStorage() {
        val root = android.os.Environment.getExternalStorageDirectory()
        val t0 = System.nanoTime()
        val items = LocalVideoScanner.scan(root)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        val m3u8Count = items.count { it.kind == ScannedMediaKind.M3U8_BUNDLE }
        val singleCount = items.count { it.kind == ScannedMediaKind.SINGLE_FILE }
        recordMetric("REAL_FULL_SCAN_MS=$elapsedMs,TOTAL=${items.size},M3U8=$m3u8Count,SINGLE=$singleCount")
        assertTrue("Full scan should complete under 10s, took ${elapsedMs}ms", elapsedMs < 10_000L)
    }

    private data class PlaybackReport(
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val colorSpace: Int,
        val colorTransfer: Int,
        val decoderName: String?,
        val hasTextTrack: Boolean,
        val seekSucceeded: Boolean,
        val error: String?
    )

    @UnstableApi
    private fun playAndSeekWithMedia3(
        manager: VaultSessionManager,
        uri: Uri,
        subtitles: List<Map<String, Any?>>
    ): PlaybackReport {
        val mainHandler = Handler(Looper.getMainLooper())
        val readyLatch = CountDownLatch(1)
        val seekLatch = CountDownLatch(1)
        val errorRef = AtomicReference<String?>(null)
        val videoFormatRef = AtomicReference<Format?>(null)
        val decoderNameRef = AtomicReference<String?>(null)
        val durationRef = AtomicReference(0L)
        val hasTextRef = AtomicBoolean(false)
        val seekingStarted = AtomicBoolean(false)
        val playerRef = AtomicReference<ExoPlayer?>(null)
        val surfaceRef = AtomicReference<Surface?>(null)
        val stRef = AtomicReference<SurfaceTexture?>(null)

        mainHandler.post {
            val st = SurfaceTexture(0)
            val surface = Surface(st)
            stRef.set(st)
            surfaceRef.set(surface)

            val exo = ExoPlayer.Builder(context)
                .setMediaSourceFactory(DefaultMediaSourceFactory(VprivAwareDataSourceFactory(context, manager)))
                .build()
            playerRef.set(exo)
            exo.setVideoSurface(surface)
            exo.volume = 0f

            exo.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long
                ) {
                    decoderNameRef.set(decoderName)
                }

                override fun onVideoInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime,
                    format: Format,
                    decoderReuseEvaluation: DecoderReuseEvaluation?
                ) {
                    videoFormatRef.set(format)
                }
            })

            exo.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        if (!seekingStarted.get()) {
                            durationRef.set(exo.duration.coerceAtLeast(0L))
                            if (exo.videoFormat != null) videoFormatRef.set(exo.videoFormat)
                            if (exo.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) {
                                hasTextRef.set(true)
                            }
                            readyLatch.countDown()
                        } else {
                            seekLatch.countDown()
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    errorRef.set("${error.errorCodeName}: ${error.message}")
                    readyLatch.countDown()
                    seekLatch.countDown()
                }
            })

            val builder = MediaItem.Builder().setUri(uri)
            if (subtitles.isNotEmpty()) {
                val configs = subtitles.mapNotNull { row ->
                    val subUri = row["uri"] as? String ?: return@mapNotNull null
                    val fmt = (row["format"] as? String)?.lowercase()
                    val mime = when (fmt) {
                        "srt" -> MimeTypes.APPLICATION_SUBRIP
                        "vtt" -> MimeTypes.TEXT_VTT
                        "ass", "ssa" -> MimeTypes.TEXT_SSA
                        else -> MimeTypes.APPLICATION_SUBRIP
                    }
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUri))
                        .setMimeType(mime)
                        .setLabel(row["name"] as? String)
                        .build()
                }
                builder.setSubtitleConfigurations(configs)
            }

            exo.setMediaItem(builder.build())
            exo.playWhenReady = true
            exo.prepare()
        }

        val reachedReady = readyLatch.await(15, TimeUnit.SECONDS)
        if (!reachedReady && errorRef.get() == null) {
            errorRef.set("Timed out waiting for STATE_READY")
        }

        var seekOk = false
        if (errorRef.get() == null) {
            mainHandler.post {
                val exo = playerRef.get() ?: return@post
                seekingStarted.set(true)
                exo.seekTo(1500L)
            }
            seekOk = seekLatch.await(10, TimeUnit.SECONDS) && errorRef.get() == null
        }

        val releaseLatch = CountDownLatch(1)
        mainHandler.post {
            val exo = playerRef.get()
            if (exo != null) {
                if (videoFormatRef.get() == null) videoFormatRef.set(exo.videoFormat)
                if (exo.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) {
                    hasTextRef.set(true)
                }
                exo.release()
            }
            surfaceRef.get()?.release()
            stRef.get()?.release()
            releaseLatch.countDown()
        }
        releaseLatch.await(5, TimeUnit.SECONDS)

        val fmt = videoFormatRef.get()
        return PlaybackReport(
            width = fmt?.width ?: 0,
            height = fmt?.height ?: 0,
            durationMs = durationRef.get(),
            colorSpace = fmt?.colorInfo?.colorSpace ?: Format.NO_VALUE,
            colorTransfer = fmt?.colorInfo?.colorTransfer ?: Format.NO_VALUE,
            decoderName = decoderNameRef.get(),
            hasTextTrack = hasTextRef.get(),
            seekSucceeded = seekOk,
            error = errorRef.get()
        )
    }

    private data class RawHttpResponse(val statusCode: Int, val body: ByteArray)

    private fun rawHttpGet(host: String, port: Int, path: String, headers: Map<String, String>): RawHttpResponse {
        Socket(host, port).use { socket ->
            socket.soTimeout = 10_000
            val out = BufferedOutputStream(socket.getOutputStream())
            val sb = StringBuilder("GET $path HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n")
            for ((k, v) in headers) sb.append("$k: $v\r\n")
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readLineAscii(input) ?: return RawHttpResponse(0, ByteArray(0))
            val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            while (true) {
                val line = readLineAscii(input) ?: break
                if (line.isEmpty()) break
            }
            val body = input.readBytes()
            return RawHttpResponse(code, body)
        }
    }

    private fun readLineAscii(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return VprivFormat.toHex(md.digest())
    }

    private class LoopbackWebDavTestServer(
        private val videoBytes: ByteArray,
        private val srtBytes: ByteArray
    ) {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val closed = AtomicBoolean(false)
        val rangeRequests = AtomicInteger(0)
        val port: Int get() = serverSocket.localPort

        private val thread = Thread({
            while (!closed.get()) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread { handle(sock) }.apply { isDaemon = true; start() }
            }
        }, "vp-test-webdav").apply { isDaemon = true; start() }

        private fun handle(socket: Socket) {
            socket.use {
                val input = BufferedInputStream(socket.getInputStream())
                val out = BufferedOutputStream(socket.getOutputStream())
                val reqLine = readLine(input) ?: return
                val parts = reqLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                when {
                    method == "PROPFIND" -> {
                        val xml = """
                            <?xml version="1.0" encoding="utf-8"?>
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/movie.mp4</d:href><d:propstat><d:prop><d:displayname>movie.mp4</d:displayname><d:getcontentlength>${videoBytes.size}</d:getcontentlength></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/movie.srt</d:href><d:propstat><d:prop><d:displayname>movie.srt</d:displayname><d:getcontentlength>${srtBytes.size}</d:getcontentlength></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                        writeResp(out, 207, "Multi-Status", mapOf("Content-Type" to "application/xml", "Content-Length" to xml.size.toString()), xml)
                    }
                    path.endsWith("/movie.srt") -> {
                        writeResp(out, 200, "OK", mapOf("Content-Type" to "application/x-subrip", "Content-Length" to srtBytes.size.toString()), if (method == "HEAD") ByteArray(0) else srtBytes)
                    }
                    path.endsWith("/movie.mp4") -> {
                        val range = headers["range"]
                        if (method == "HEAD") {
                            writeResp(out, 200, "OK", mapOf("Accept-Ranges" to "bytes", "ETag" to "\"v1\"", "Content-Length" to videoBytes.size.toString()), ByteArray(0))
                        } else if (range != null && range.startsWith("bytes=")) {
                            rangeRequests.incrementAndGet()
                            val spec = range.removePrefix("bytes=").split('-')
                            val start = spec[0].toInt()
                            val end = spec.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt()?.coerceAtMost(videoBytes.size - 1) ?: (videoBytes.size - 1)
                            val slice = videoBytes.copyOfRange(start, end + 1)
                            writeResp(
                                out, 206, "Partial Content",
                                mapOf(
                                    "Accept-Ranges" to "bytes",
                                    "ETag" to "\"v1\"",
                                    "Content-Range" to "bytes $start-$end/${videoBytes.size}",
                                    "Content-Length" to slice.size.toString()
                                ),
                                slice
                            )
                        } else {
                            writeResp(out, 200, "OK", mapOf("Accept-Ranges" to "bytes", "ETag" to "\"v1\"", "Content-Length" to videoBytes.size.toString()), videoBytes)
                        }
                    }
                    else -> writeResp(out, 404, "Not Found", mapOf("Content-Length" to "0"), ByteArray(0))
                }
            }
        }

        private fun writeResp(out: BufferedOutputStream, code: Int, reason: String, headers: Map<String, String>, body: ByteArray) {
            val sb = StringBuilder("HTTP/1.1 $code $reason\r\nConnection: close\r\n")
            for ((k, v) in headers) sb.append("$k: $v\r\n")
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }

        fun close() {
            closed.set(true)
            runCatching { serverSocket.close() }
        }
    }
}
