package app.videoprivate.video_private.vault

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.random.Random

class VprivFormatTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val vmk = ByteArray(32) { (it * 7 + 3).toByte() }
    private val wrongVmk = ByteArray(32) { (it * 7 + 4).toByte() }

    @Test
    fun roundTripBoundarySizesNoAttachmentsAndMultiSubtitles() {
        val sizes = listOf(1, 65535, 65536, 65537, 65536 * 3 + 123)
        for (size in sizes) {
            val video = Random(size).nextBytes(size)
            val file = File(tempFolder.root, "sample_$size.vpriv")
            val hasAttachments = size == 65537
            val thumb = if (hasAttachments) Random(900).nextBytes(512) else null
            val subs = if (hasAttachments) {
                listOf(
                    VprivSubtitleInput("chs.ass", "ass", "zh", "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,你好世界".toByteArray()),
                    VprivSubtitleInput("eng.srt", "srt", "en", "1\n00:00:01,000 --> 00:00:03,000\nHello\n".toByteArray())
                )
            } else {
                emptyList()
            }

            val writeResult = VprivWriter.writeToFile(
                targetFile = file,
                vmk = vmk,
                videoStream = ByteArrayInputStream(video),
                metadata = VprivWriteMeta(
                    originalName = "movie_$size.mkv",
                    ext = "mkv",
                    mime = "video/x-matroska",
                    durationMs = 123456L,
                    width = 3840,
                    height = 2160,
                    thumbnailMime = if (thumb != null) "image/webp" else null
                ),
                thumbnailBytes = thumb,
                subtitles = subs
            )

            assertEquals(size.toLong(), writeResult.plaintextSize)
            assertEquals(sha256Hex(video), writeResult.videoSha256Hex)
            assertEquals(subs.size, writeResult.subtitleSha256Hexes.size)

            // Full readback verification with exact expected benchmarks (I01).
            val verified = VprivVerifier.verifyFullReadback(file, vmk, writeResult)
            assertEquals("movie_$size.mkv", verified.metadata.originalName)
            assertEquals(size.toLong(), verified.plaintextSize)
            assertEquals(writeResult.videoSha256Hex, verified.videoSha256Hex)

            // Random-access reads across chunk boundaries and byte-exact export.
            VprivReader.open(file, vmk).use { reader ->
                assertEquals(size.toLong(), reader.plaintextSize)
                if (thumb != null) {
                    assertArrayEquals(thumb, reader.readThumbnail())
                } else {
                    assertNull(reader.readThumbnail())
                }
                assertEquals(subs.size, reader.metadata.subtitles.size)
                for (i in subs.indices) {
                    assertArrayEquals(subs[i].bytes, reader.readSubtitle(i))
                }

                // Random slice spanning chunk boundary if large enough.
                if (size > 65536) {
                    val start = 65500L
                    val len = minOf(100, size - start.toInt())
                    val slice = ByteArray(len)
                    val got = reader.readVideoRange(start, len, slice, 0)
                    assertEquals(len, got)
                    assertArrayEquals(video.copyOfRange(start.toInt(), start.toInt() + len), slice)
                }

                // Full sequential export must match byte-for-byte.
                val exported = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var pos = 0L
                while (pos < reader.plaintextSize) {
                    val n = reader.readVideoRange(pos, buf.size, buf, 0)
                    assertTrue(n > 0)
                    exported.write(buf, 0, n)
                    pos += n
                }
                assertArrayEquals(video, exported.toByteArray())
            }
        }
    }

    @Test
    fun independentBouncyCastleReferenceReaderRecoversMetadataAndBytesWithoutDb() {
        val video = Random(42).nextBytes(65536 * 2 + 19)
        val thumb = Random(77).nextBytes(256)
        val sub0 = "1\n00:00:00,000 --> 00:00:01,000\nIndep\n".toByteArray()
        val file = File(tempFolder.root, "interop.vpriv")

        VprivWriter.writeToFile(
            targetFile = file,
            vmk = vmk,
            videoStream = ByteArrayInputStream(video),
            metadata = VprivWriteMeta(
                originalName = "interop.mp4",
                ext = "mp4",
                mime = "video/mp4",
                durationMs = 5000L,
                width = 1920,
                height = 1080,
                thumbnailMime = "image/jpeg"
            ),
            thumbnailBytes = thumb,
            subtitles = listOf(VprivSubtitleInput("sub.srt", "srt", "en", sub0))
        )

        // Independent reader using raw offsets + BouncyCastle GCMBlockCipher (no VprivReader).
        val raw = file.readBytes()
        val header = raw.copyOfRange(0, 96)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("VPRV", String(header, 0, 4, StandardCharsets.US_ASCII))
        bb.position(4)
        assertEquals(1, bb.short.toInt() and 0xFFFF)
        assertEquals(1, bb.get().toInt() and 0xFF)
        assertEquals(0x03, bb.get().toInt() and 0xFF) // thumb + sub bits
        val chunkSize = bb.int
        assertEquals(65536, chunkSize)
        val plaintextSize = bb.long
        assertEquals(video.size.toLong(), plaintextSize)
        val dekNonce = ByteArray(12).also { bb.get(it) }
        val wrappedDek = ByteArray(48).also { bb.get(it) }
        val chunkNoncePrefix = ByteArray(4).also { bb.get(it) }
        val metaLen = bb.int
        val thumbLen = bb.int
        val subsLen = bb.int

        val wrapAad = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .put("VPRV".toByteArray(StandardCharsets.US_ASCII))
            .putShort(1)
            .put(1.toByte())
            .array()
        val dek = bcGcmDecrypt(vmk, dekNonce, wrappedDek, wrapAad)
        val keyMeta = VaultCrypto.hkdfSha256(dek, "vpriv-v1-meta".toByteArray())
        val keyThumb = VaultCrypto.hkdfSha256(dek, "vpriv-v1-thumb".toByteArray())
        val keySub = VaultCrypto.hkdfSha256(dek, "vpriv-v1-sub".toByteArray())
        val keyVideo = VaultCrypto.hkdfSha256(dek, "vpriv-v1-video".toByteArray())

        val metaBlock = raw.copyOfRange(96, 96 + metaLen)
        val metaJson = String(
            bcGcmDecrypt(keyMeta, metaBlock.copyOfRange(0, 12), metaBlock.copyOfRange(12, metaBlock.size), header),
            StandardCharsets.UTF_8
        )
        assertTrue(metaJson.contains("interop.mp4"))

        val thumbStart = 96 + metaLen
        val thumbBlock = raw.copyOfRange(thumbStart, thumbStart + thumbLen)
        val thumbAad = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put("VPRV-v1-THMB".toByteArray(StandardCharsets.US_ASCII))
            .putInt(thumbLen)
            .array()
        assertArrayEquals(
            thumb,
            bcGcmDecrypt(keyThumb, thumbBlock.copyOfRange(0, 12), thumbBlock.copyOfRange(12, thumbBlock.size), thumbAad)
        )

        val subsStart = thumbStart + thumbLen
        val subsBlock = raw.copyOfRange(subsStart, subsStart + subsLen)
        val subsAad = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put("VPRV-v1-SUBS".toByteArray(StandardCharsets.US_ASCII))
            .putInt(subsLen)
            .array()
        assertArrayEquals(
            sub0,
            bcGcmDecrypt(keySub, subsBlock.copyOfRange(0, 12), subsBlock.copyOfRange(12, subsBlock.size), subsAad)
        )

        val bodyOffset = subsStart + subsLen
        val out = ByteArrayOutputStream()
        val chunkCount = ((plaintextSize + chunkSize - 1) / chunkSize).toInt()
        for (i in 0 until chunkCount) {
            val plainLen = if (i < chunkCount - 1) chunkSize else (plaintextSize - i.toLong() * chunkSize).toInt()
            val physOffset = bodyOffset + i * (chunkSize + 16)
            val chunkCipher = raw.copyOfRange(physOffset, physOffset + plainLen + 16)
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .put(chunkNoncePrefix)
                .putLong(i.toLong())
                .array()
            val aad = ByteBuffer.allocate(4 + 2 + 8 + 4).order(ByteOrder.LITTLE_ENDIAN)
                .put("VPRV".toByteArray(StandardCharsets.US_ASCII))
                .putShort(1)
                .putLong(i.toLong())
                .putInt(plainLen)
                .array()
            out.write(bcGcmDecrypt(keyVideo, nonce, chunkCipher, aad))
        }
        assertArrayEquals(video, out.toByteArray())
    }

    @Test
    fun i02DetectsCorruptionInHeaderMiddleLastThumbSubtitleTruncationTrailingAndWrongSpace() {
        val video = Random(101).nextBytes(65536 * 3 + 50)
        val thumb = Random(102).nextBytes(128)
        val sub = "1\n00:00:01,000 --> 00:00:02,000\nSub\n".toByteArray()
        val baseFile = File(tempFolder.root, "clean.vpriv")

        VprivWriter.writeToFile(
            targetFile = baseFile,
            vmk = vmk,
            videoStream = ByteArrayInputStream(video),
            metadata = VprivWriteMeta("c.mkv", "mkv", "video/x-matroska", 1000L, 1280, 720, "image/webp"),
            thumbnailBytes = thumb,
            subtitles = listOf(VprivSubtitleInput("a.srt", "srt", "zh", sub))
        )
        val originalBytes = baseFile.readBytes()
        val bb = ByteBuffer.wrap(originalBytes, 0, 96).order(ByteOrder.LITTLE_ENDIAN)
        val metaLen = bb.getInt(84)
        val thumbLen = bb.getInt(88)
        val subsLen = bb.getInt(92)
        val bodyOffset = 96 + metaLen + thumbLen + subsLen

        // Wrong space VMK must fail.
        assertFails { VprivVerifier.verifyFullReadback(baseFile, wrongVmk) }

        // Corrupt fixed header flag/reserved byte (caught by full 96B header AAD!).
        assertCorruptedCopyRejected("hdr_nonce_prefix", originalBytes) { it[80] = (it[80].toInt() xor 1).toByte() }
        assertCorruptedCopyRejected("hdr_version", originalBytes) { it[4] = 2 }
        assertCorruptedCopyRejected("hdr_cipher", originalBytes) { it[6] = 9 }
        assertCorruptedCopyRejected("hdr_unknown_flag", originalBytes) { it[7] = (it[7].toInt() or 0x80).toByte() }

        // Corrupt thumbnail, subtitle, middle chunk, last chunk.
        assertCorruptedCopyRejected("thumb", originalBytes) { it[96 + metaLen + 15] = (it[96 + metaLen + 15].toInt() xor 1).toByte() }
        assertCorruptedCopyRejected("sub", originalBytes) { it[96 + metaLen + thumbLen + 15] = (it[96 + metaLen + thumbLen + 15].toInt() xor 1).toByte() }
        assertCorruptedCopyRejected("mid_chunk", originalBytes) { it[bodyOffset + (65536 + 16) + 100] = (it[bodyOffset + (65536 + 16) + 100].toInt() xor 1).toByte() }
        assertCorruptedCopyRejected("last_chunk", originalBytes) { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }

        // Truncated file & trailing garbage bytes must fail.
        val truncated = File(tempFolder.root, "truncated.vpriv").apply {
            writeBytes(originalBytes.copyOfRange(0, originalBytes.size - 1))
        }
        assertFails { VprivVerifier.verifyFullReadback(truncated, vmk) }

        val trailing = File(tempFolder.root, "trailing.vpriv").apply {
            writeBytes(originalBytes + byteArrayOf(0x00))
        }
        assertFails { VprivVerifier.verifyFullReadback(trailing, vmk) }

        // Empty video must be rejected on write.
        val emptyFile = File(tempFolder.root, "empty.vpriv")
        assertFails {
            VprivWriter.writeToFile(
                targetFile = emptyFile,
                vmk = vmk,
                videoStream = ByteArrayInputStream(ByteArray(0)),
                metadata = VprivWriteMeta("e.mp4", "mp4", "video/mp4", 0L, 0, 0, null)
            )
        }
    }

    @Test
    fun physicalOffsetMathHandlesFilesOver4GiBWithoutIntOverflow() {
        val fiveGiB = 5L * 1024L * 1024L * 1024L + 12345L
        val bodyOffset = 2048L
        val expectedSize = VprivFormat.expectedFileSize(bodyOffset, fiveGiB, VprivFormat.DEFAULT_CHUNK_SIZE)
        val chunks = (fiveGiB + 65535L) / 65536L
        assertEquals(bodyOffset + fiveGiB + chunks * 16L, expectedSize)

        val chunkIndex = fiveGiB / 65536L
        val physOffset = VprivFormat.chunkPhysicalOffset(bodyOffset, chunkIndex, VprivFormat.DEFAULT_CHUNK_SIZE)
        assertEquals(bodyOffset + chunkIndex * (65536L + 16L), physOffset)
        assertTrue(physOffset > Int.MAX_VALUE.toLong())
    }

    private fun assertCorruptedCopyRejected(label: String, base: ByteArray, mutate: (ByteArray) -> Unit) {
        val copy = base.copyOf()
        mutate(copy)
        val f = File(tempFolder.root, "bad_$label.vpriv").apply { writeBytes(copy) }
        assertFails("Expected failure for $label") {
            VprivVerifier.verifyFullReadback(f, vmk)
        }
    }

    private fun assertFails(message: String = "Expected exception", block: () -> Unit) {
        var failed = false
        try {
            block()
        } catch (_: Exception) {
            failed = true
        }
        assertTrue(message, failed)
    }

    private fun bcGcmDecrypt(key: ByteArray, nonce: ByteArray, cipherWithTag: ByteArray, aad: ByteArray): ByteArray {
        val gcm = GCMBlockCipher.newInstance(AESEngine.newInstance())
        gcm.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(gcm.getOutputSize(cipherWithTag.size))
        val len = gcm.processBytes(cipherWithTag, 0, cipherWithTag.size, out, 0)
        val finalLen = gcm.doFinal(out, len)
        return out.copyOf(len + finalLen)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
