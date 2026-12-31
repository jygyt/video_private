package app.videoprivate.video_private.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

class LocalScannerAndM3u8Test {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun folderListingOnlyShowsDirectChildrenAndKeepsBrowserAndBundleMetadata() {
        val root = tempFolder.newFolder("local")
        val folder = File(root, "Download").apply { mkdirs() }
        File(folder, "Clips").apply { mkdirs() }.resolve("deep.mp4").writeBytes(makeFakeMp4(64))
        File(folder, ".hidden").mkdirs()
        File(folder, "cut.ts").writeBytes(makeFakeTsPacket(1, 512))
        File(folder, "movie.m3u8").writeText("#EXTM3U\n#EXTINF:5,\ncut.ts\n")
        File(folder, "raw").writeBytes(makeFakeMp4(64))
        File(root, "DCIM").mkdir()
        val listing = LocalVideoScanner.listFolder(root, "Download")
        assertEquals(listOf("Clips"), listing.folders)
        assertEquals(setOf("movie", "raw"), listing.items.map { it.displayName }.toSet())
        assertTrue(listing.items.all { it.folderLabel == "Download" && it.isBrowserDownload })
        assertEquals(5000L, listing.items.single { it.kind == ScannedMediaKind.M3U8_BUNDLE }.durationMs)
        val top = LocalVideoScanner.listFolder(root, "")
        assertEquals(listOf("DCIM", "Download"), top.folders)
        assertTrue(top.items.isEmpty())
    }

    @Test
    fun folderListingRejectsTraversalAndExcludedAndroidDirectories() {
        val root = tempFolder.newFolder("storage")
        File(root, "Android/data/demo").mkdirs()
        File(root, "Android/obb").mkdirs()
        File(root, "Android/media").mkdirs()
        assertEquals(listOf("media"), LocalVideoScanner.listFolder(root, "Android").folders)
        for (path in listOf("..", "Android/../../", "Android/data/demo", "Android/obb", "/Android/media")) {
            org.junit.Assert.assertThrows(SecurityException::class.java) {
                LocalVideoScanner.listFolder(root, path)
            }
        }
    }

    @Test
    fun cancelledScanStopsDuringTraversalAndDoesNotReturnPartialResults() {
        val root = tempFolder.newFolder("cancel")
        repeat(30) { File(root, "$it.mp4").writeBytes(makeFakeMp4(64)) }
        var checks = 0
        org.junit.Assert.assertThrows(CancellationException::class.java) {
            LocalVideoScanner.scan(root, cancelled = { ++checks >= 5 })
        }
        assertEquals(5, checks)
    }

    @Test
    fun scannerAggregatesM3u8SegmentsHidesLooseTsSkipsPartialAndTagsBrowserDownloads() {
        val storageRoot = tempFolder.newFolder("emulated0")

        // 1. Browser download folder with an index.m3u8 + 3 .ts slices (named index.m3u8 -> should use parent folder name!).
        val quarkMovieDir = File(storageRoot, "Quark/Download/DemoMovie4K").apply { mkdirs() }
        val seg0 = makeFakeTsPacket(0x11, 2048)
        val seg1 = makeFakeTsPacket(0x22, 3072)
        val seg2 = makeFakeTsPacket(0x33, 1024)
        File(quarkMovieDir, "000.ts").writeBytes(seg0)
        File(quarkMovieDir, "001.ts").writeBytes(seg1)
        File(quarkMovieDir, "002.ts").writeBytes(seg2)
        File(quarkMovieDir, "index.m3u8").writeText(
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXTINF:10.5,
            000.ts
            #EXTINF:9.5,
            001.ts
            #EXTINF:5.0,
            002.ts
            #EXT-X-ENDLIST
            """.trimIndent()
        )

        // 2. Normal mp4 + incomplete .crdownload + extensionless MP4 in Download/.
        val downloadDir = File(storageRoot, "Download").apply { mkdirs() }
        File(downloadDir, "clip.mp4").writeBytes(makeFakeMp4(4096))
        File(downloadDir, "unfinished.mp4.crdownload").writeBytes(makeFakeMp4(4096))
        File(downloadDir, "no_ext_browser_video").writeBytes(makeFakeMp4(2048))

        // 3. Regular camera video in DCIM/Camera (not browser download).
        val dcimDir = File(storageRoot, "DCIM/Camera").apply { mkdirs() }
        File(dcimDir, "VID_2026.mp4").writeBytes(makeFakeMp4(8192))

        // 4. Hidden/system directory that MUST be skipped.
        val androidData = File(storageRoot, "Android/data/com.other/files").apply { mkdirs() }
        File(androidData, "secret.mp4").writeBytes(makeFakeMp4(4096))

        val scanned = LocalVideoScanner.scan(storageRoot)

        // Expected: DemoMovie4K (1 aggregated M3U8), clip.mp4, no_ext_browser_video, VID_2026.mp4 = 4 items!
        // The 3 .ts slices MUST NOT appear individually, .crdownload skipped, Android/data skipped!
        assertEquals(4, scanned.size)

        val m3u8 = scanned.first { it.kind == ScannedMediaKind.M3U8_BUNDLE }
        assertEquals("DemoMovie4K", m3u8.displayName)
        assertTrue(m3u8.isBrowserDownload)
        assertEquals(3, m3u8.segmentCount)
        assertEquals((seg0.size + seg1.size + seg2.size).toLong(), m3u8.sizeBytes)
        assertEquals(25_000L, m3u8.durationMs)

        val clip = scanned.first { it.displayName == "clip.mp4" }
        assertTrue(clip.isBrowserDownload)

        val sniffed = scanned.first { it.displayName == "no_ext_browser_video" }
        assertTrue(sniffed.isBrowserDownload)
        assertEquals("mp4", sniffed.ext)

        val dcim = scanned.first { it.displayName == "VID_2026.mp4" }
        assertFalse(dcim.isBrowserDownload)
    }

    @Test
    fun truncatedLargeEncryptedSegmentStreamsItsPrefixButFailsBeforeCommit() {
        val dir = tempFolder.newFolder()
        val key = Random(781).nextBytes(16)
        File(dir, "enc.key").writeBytes(key)
        val plain = Random(782).nextBytes(1024 * 1024)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        val ciphertext = cipher.doFinal(plain)
        File(dir, "part.ts").writeBytes(ciphertext.copyOf(ciphertext.size - 1))
        val playlist = File(dir, "index.m3u8").apply {
            writeText("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"enc.key\"\n#EXTINF:5,\npart.ts\n#EXT-X-ENDLIST\n")
        }
        M3u8PlaylistInputStream(M3u8Parser.parseLocalPlaylist(playlist)!!).use { stream ->
            val prefix = ByteArray(1024)
            assertEquals(prefix.size, stream.read(prefix))
            assertArrayEquals(plain.copyOf(prefix.size), prefix)
            assertThrows(java.io.IOException::class.java) {
                while (stream.read(prefix) >= 0) { /* drain */ }
            }
        }
    }

    @Test
    fun m3u8Aes128DecryptingStreamMergesIntoSingleVerifiedVprivAndCleansBundleOnDelete() {
        val storageRoot = tempFolder.newFolder("emulated_aes")
        val bundleDir = File(storageRoot, "UCDownloads/EncryptedFilm").apply { mkdirs() }

        val aesKey = Random(88).nextBytes(16)
        val keyFile = File(bundleDir, "enc.key").apply { writeBytes(aesKey) }
        val plainSeg0 = makeFakeTsPacket(0x41, 40000)
        val plainSeg1 = makeFakeTsPacket(0x42, 35000)

        // Sequence 5 & 6 -> IV is 16-byte big-endian sequence number per RFC 8216.
        File(bundleDir, "seg_0.ts").writeBytes(aes128CbcEncrypt(aesKey, sequenceIv(5L), plainSeg0))
        File(bundleDir, "seg_1.ts").writeBytes(aes128CbcEncrypt(aesKey, sequenceIv(6L), plainSeg1))
        val playlistFile = File(bundleDir, "playlist.m3u8").apply {
            writeText(
                """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-MEDIA-SEQUENCE:5
                #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
                #EXTINF:6.0,
                seg_0.ts
                #EXTINF:6.0,
                seg_1.ts
                #EXT-X-ENDLIST
                """.trimIndent()
            )
        }

        val parsed = M3u8Parser.parseLocalPlaylist(playlistFile)!!
        assertEquals(2, parsed.segments.size)
        assertTrue(parsed.hasAes128Key)

        // Stream directly into a single .vpriv container and verify exact concatenated plaintext!
        val vmk = ByteArray(32) { (it + 9).toByte() }
        val outVpriv = File(tempFolder.root, "merged.vpriv")
        val writeResult = M3u8PlaylistInputStream(parsed).use { mergedStream ->
            VprivWriter.writeToFile(
                targetFile = outVpriv,
                vmk = vmk,
                videoStream = mergedStream,
                metadata = VprivWriteMeta("EncryptedFilm.ts", "ts", "video/mp2t", 12_000L)
            )
        }
        val expectedPlain = plainSeg0 + plainSeg1
        assertEquals(expectedPlain.size.toLong(), writeResult.plaintextSize)

        val verified = VprivVerifier.verifyFullReadback(outVpriv, vmk, writeResult)
        assertEquals(VprivFormat.sha256Hex(expectedPlain), verified.videoSha256Hex)

        // Read back full decrypted video from .vpriv -> matches plainSeg0 + plainSeg1 byte-for-byte!
        val recovered = ByteArrayOutputStream()
        VprivReader.open(outVpriv, vmk).use { reader ->
            val buf = ByteArray(8192)
            var pos = 0L
            while (pos < reader.plaintextSize) {
                val n = reader.readVideoRange(pos, buf.size, buf, 0)
                recovered.write(buf, 0, n)
                pos += n
            }
        }
        assertArrayEquals(expectedPlain, recovered.toByteArray())

        // Deleting local M3U8 bundle removes playlist, all segments, key file, and empty dir!
        val deleted = LocalFileSourceAccessor.deleteLocalM3u8Bundle(playlistFile)
        assertTrue(deleted)
        assertFalse(playlistFile.exists())
        assertFalse(keyFile.exists())
        assertFalse(File(bundleDir, "seg_0.ts").exists())
        assertFalse(File(bundleDir, "seg_1.ts").exists())
        assertFalse(bundleDir.exists())
    }

    @Test
    fun vendorHwbkShadowBackupIsReportedExplicitlyAfterDelete() {
        val dir = tempFolder.newFolder("vendor_shadow")
        val video = File(dir, "clip.mp4").apply { writeBytes(makeFakeMp4(1024)) }
        // Simulate Huawei FUSE creating a hidden .<name>.hwbk shadow file next to deleted media.
        File(dir, ".clip.mp4.hwbk").writeBytes(ByteArray(1024))
        val exec = LocalFileSourceAccessor.executePermanentDelete("file://${video.absolutePath}")
        assertEquals(NativeDeleteExecution.EXECUTED_WITH_VENDOR_SHADOW, exec)
        assertFalse(video.exists())
    }

    @Test
    fun fastScanSkipsLargeM3u8ContentsDirsWithHundredsOfExtensionlessSlices() {
        val root = tempFolder.newFolder("emulated_fast_m3u8")
        val dl = File(root, "Download/BrowserCache").apply { mkdirs() }
        val contentsDir = File(dl, "film_01.m3u8_contents").apply { mkdirs() }
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        for (i in 0 until 400) {
            File(contentsDir, "seg_$i").writeBytes(makeFakeTsPacket(0x33, 512))
            sb.append("#EXTINF:2.0,\nfilm_01.m3u8_contents/seg_").append(i).append('\n')
        }
        sb.append("#EXT-X-ENDLIST\n")
        File(dl, "film_01.m3u8").writeText(sb.toString())

        val t0 = System.nanoTime()
        val results = LocalVideoScanner.scan(root)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals(1, results.size)
        val bundle = results.single()
        assertEquals(ScannedMediaKind.M3U8_BUNDLE, bundle.kind)
        assertEquals(400, bundle.segmentCount)
        assertEquals(400L * 512L, bundle.sizeBytes)
        assertTrue("Fast scan should finish quickly, took ${elapsedMs}ms", elapsedMs < 3_000L)
    }

    private fun makeFakeTsPacket(fill: Int, size: Int): ByteArray {
        val out = ByteArray(size) { fill.toByte() }
        var pos = 0
        while (pos < size) {
            out[pos] = 0x47
            pos += 188
        }
        return out
    }

    private fun makeFakeMp4(size: Int): ByteArray {
        val out = ByteArray(size) { 0x01 }
        out[4] = 'f'.code.toByte()
        out[5] = 't'.code.toByte()
        out[6] = 'y'.code.toByte()
        out[7] = 'p'.code.toByte()
        return out
    }

    private fun sequenceIv(seq: Long): ByteArray =
        ByteBuffer.allocate(16).putLong(0L).putLong(seq).array()

    private fun aes128CbcEncrypt(key: ByteArray, iv: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(plain)
    }
}
