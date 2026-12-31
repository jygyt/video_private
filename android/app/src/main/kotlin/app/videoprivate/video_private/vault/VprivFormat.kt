package app.videoprivate.video_private.vault

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

data class VprivSubtitleInput(
    val name: String,
    val format: String,
    val language: String?,
    val bytes: ByteArray
)

data class VprivSubtitleEntry(
    val name: String,
    val format: String,
    val offset: Int,
    val length: Int,
    val language: String?
)

data class VprivWriteMeta(
    val originalName: String,
    val ext: String,
    val mime: String,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val thumbnailMime: String? = null
)

data class VprivMetadata(
    val schemaVersion: Int,
    val originalName: String,
    val ext: String,
    val mime: String,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val thumbnailMime: String?,
    val subtitles: List<VprivSubtitleEntry>
)

data class VprivWriteResult(
    val plaintextSize: Long,
    val physicalSize: Long,
    val videoSha256Hex: String,
    val thumbnailSha256Hex: String?,
    val subtitleSha256Hexes: List<String>,
    val metadata: VprivMetadata
)

data class VprivVerifiedInfo(
    val plaintextSize: Long,
    val videoSha256Hex: String,
    val thumbnailSha256Hex: String?,
    val subtitleSha256Hexes: List<String>,
    val metadata: VprivMetadata
)

class VprivFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

object VprivFormat {
    val MAGIC = byteArrayOf('V'.code.toByte(), 'P'.code.toByte(), 'R'.code.toByte(), 'V'.code.toByte())
    const val VERSION = 1
    const val CIPHER_AES_256_GCM = 1
    const val FLAG_HAS_THUMBNAIL = 0x01
    const val FLAG_HAS_SUBTITLES = 0x02
    const val ALLOWED_FLAGS_MASK = FLAG_HAS_THUMBNAIL or FLAG_HAS_SUBTITLES

    const val HEADER_SIZE = 96
    const val DEFAULT_CHUNK_SIZE = 65536
    const val NONCE_SIZE = 12
    const val TAG_SIZE = 16
    const val WRAPPED_DEK_SIZE = 32 + TAG_SIZE
    const val CHUNK_NONCE_PREFIX_SIZE = 4

    const val MAX_META_CIPHER_LEN = 1 * 1024 * 1024
    const val MAX_THUMB_CIPHER_LEN = 4 * 1024 * 1024
    const val MAX_SUBS_CIPHER_LEN = 32 * 1024 * 1024
    const val MAX_SUBTITLE_COUNT = 32

    val INFO_META = "vpriv-v1-meta".toByteArray(StandardCharsets.US_ASCII)
    val INFO_THUMB = "vpriv-v1-thumb".toByteArray(StandardCharsets.US_ASCII)
    val INFO_SUB = "vpriv-v1-sub".toByteArray(StandardCharsets.US_ASCII)
    val INFO_VIDEO = "vpriv-v1-video".toByteArray(StandardCharsets.US_ASCII)

    fun wrapDekAad(): ByteArray =
        ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC)
            .putShort(VERSION.toShort())
            .put(CIPHER_AES_256_GCM.toByte())
            .array()

    fun thumbAad(thumbCipherLen: Int): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put("VPRV-v1-THMB".toByteArray(StandardCharsets.US_ASCII))
            .putInt(thumbCipherLen)
            .array()

    fun subsAad(subsCipherLen: Int): ByteArray =
        ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .put("VPRV-v1-SUBS".toByteArray(StandardCharsets.US_ASCII))
            .putInt(subsCipherLen)
            .array()

    fun chunkNonce(prefix4: ByteArray, chunkIndex: Long): ByteArray {
        require(prefix4.size == CHUNK_NONCE_PREFIX_SIZE)
        require(chunkIndex >= 0L)
        return ByteBuffer.allocate(NONCE_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            .put(prefix4)
            .putLong(chunkIndex)
            .array()
    }

    fun chunkAad(chunkIndex: Long, plainLen: Int): ByteArray =
        ByteBuffer.allocate(4 + 2 + 8 + 4).order(ByteOrder.LITTLE_ENDIAN)
            .put(MAGIC)
            .putShort(VERSION.toShort())
            .putLong(chunkIndex)
            .putInt(plainLen)
            .array()

    fun chunkCount(plaintextSize: Long, chunkSize: Int): Long {
        require(plaintextSize > 0L) { "Plaintext size must be positive" }
        require(chunkSize == DEFAULT_CHUNK_SIZE) { "Unsupported chunk size" }
        return (plaintextSize - 1L) / chunkSize.toLong() + 1L
    }

    fun chunkPhysicalOffset(bodyOffset: Long, chunkIndex: Long, chunkSize: Int): Long {
        require(bodyOffset >= HEADER_SIZE.toLong() && chunkIndex >= 0L)
        val stride = chunkSize.toLong() + TAG_SIZE.toLong()
        val delta = Math.multiplyExact(chunkIndex, stride)
        return Math.addExact(bodyOffset, delta)
    }

    fun expectedFileSize(bodyOffset: Long, plaintextSize: Long, chunkSize: Int): Long {
        val count = chunkCount(plaintextSize, chunkSize)
        val tagsTotal = Math.multiplyExact(count, TAG_SIZE.toLong())
        return Math.addExact(Math.addExact(bodyOffset, plaintextSize), tagsTotal)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return toHex(digest)
    }

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4])
            sb.append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

internal data class VprivParsedHeader(
    val rawHeader: ByteArray,
    val flags: Int,
    val chunkSize: Int,
    val plaintextSize: Long,
    val dekWrapNonce: ByteArray,
    val wrappedDek: ByteArray,
    val chunkNoncePrefix: ByteArray,
    val metaCipherLen: Int,
    val thumbCipherLen: Int,
    val subsCipherLen: Int
) {
    val metaOffset: Long get() = VprivFormat.HEADER_SIZE.toLong()
    val thumbOffset: Long get() = metaOffset + metaCipherLen.toLong()
    val subsOffset: Long get() = thumbOffset + thumbCipherLen.toLong()
    val bodyOffset: Long get() = subsOffset + subsCipherLen.toLong()
}

internal object VprivHeaderCodec {
    fun encode(
        flags: Int,
        chunkSize: Int,
        plaintextSize: Long,
        dekWrapNonce: ByteArray,
        wrappedDek: ByteArray,
        chunkNoncePrefix: ByteArray,
        metaCipherLen: Int,
        thumbCipherLen: Int,
        subsCipherLen: Int
    ): ByteArray {
        val buf = ByteBuffer.allocate(VprivFormat.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(VprivFormat.MAGIC)
        buf.putShort(VprivFormat.VERSION.toShort())
        buf.put(VprivFormat.CIPHER_AES_256_GCM.toByte())
        buf.put(flags.toByte())
        buf.putInt(chunkSize)
        buf.putLong(plaintextSize)
        buf.put(dekWrapNonce)
        buf.put(wrappedDek)
        buf.put(chunkNoncePrefix)
        buf.putInt(metaCipherLen)
        buf.putInt(thumbCipherLen)
        buf.putInt(subsCipherLen)
        return buf.array()
    }

    fun decode(raw: ByteArray, actualFileSize: Long): VprivParsedHeader {
        if (raw.size != VprivFormat.HEADER_SIZE) {
            throw VprivFormatException("Truncated header")
        }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4).also { buf.get(it) }
        if (!magic.contentEquals(VprivFormat.MAGIC)) {
            throw VprivFormatException("Invalid VPRV magic")
        }
        val version = buf.short.toInt() and 0xFFFF
        if (version != VprivFormat.VERSION) {
            throw VprivFormatException("Unsupported VPRV version: $version")
        }
        val cipherId = buf.get().toInt() and 0xFF
        if (cipherId != VprivFormat.CIPHER_AES_256_GCM) {
            throw VprivFormatException("Unsupported cipher id: $cipherId")
        }
        val flags = buf.get().toInt() and 0xFF
        if ((flags and VprivFormat.ALLOWED_FLAGS_MASK.inv()) != 0) {
            throw VprivFormatException("Unknown header flags")
        }
        val chunkSize = buf.int
        if (chunkSize != VprivFormat.DEFAULT_CHUNK_SIZE) {
            throw VprivFormatException("Unsupported chunk size: $chunkSize")
        }
        val plaintextSize = buf.long
        if (plaintextSize <= 0L) {
            throw VprivFormatException("Invalid plaintext size")
        }
        val dekWrapNonce = ByteArray(VprivFormat.NONCE_SIZE).also { buf.get(it) }
        val wrappedDek = ByteArray(VprivFormat.WRAPPED_DEK_SIZE).also { buf.get(it) }
        val chunkNoncePrefix = ByteArray(VprivFormat.CHUNK_NONCE_PREFIX_SIZE).also { buf.get(it) }
        val metaCipherLen = buf.int
        val thumbCipherLen = buf.int
        val subsCipherLen = buf.int

        if (metaCipherLen <= VprivFormat.NONCE_SIZE + VprivFormat.TAG_SIZE ||
            metaCipherLen > VprivFormat.MAX_META_CIPHER_LEN
        ) {
            throw VprivFormatException("Invalid metadata length")
        }
        val hasThumb = (flags and VprivFormat.FLAG_HAS_THUMBNAIL) != 0
        val hasSubs = (flags and VprivFormat.FLAG_HAS_SUBTITLES) != 0
        if (hasThumb) {
            if (thumbCipherLen <= VprivFormat.NONCE_SIZE + VprivFormat.TAG_SIZE ||
                thumbCipherLen > VprivFormat.MAX_THUMB_CIPHER_LEN
            ) {
                throw VprivFormatException("Invalid thumbnail length")
            }
        } else if (thumbCipherLen != 0) {
            throw VprivFormatException("Thumbnail flag mismatch")
        }
        if (hasSubs) {
            if (subsCipherLen <= VprivFormat.NONCE_SIZE + VprivFormat.TAG_SIZE ||
                subsCipherLen > VprivFormat.MAX_SUBS_CIPHER_LEN
            ) {
                throw VprivFormatException("Invalid subtitles length")
            }
        } else if (subsCipherLen != 0) {
            throw VprivFormatException("Subtitles flag mismatch")
        }

        val parsed = VprivParsedHeader(
            rawHeader = raw.copyOf(),
            flags = flags,
            chunkSize = chunkSize,
            plaintextSize = plaintextSize,
            dekWrapNonce = dekWrapNonce,
            wrappedDek = wrappedDek,
            chunkNoncePrefix = chunkNoncePrefix,
            metaCipherLen = metaCipherLen,
            thumbCipherLen = thumbCipherLen,
            subsCipherLen = subsCipherLen
        )
        val expected = try {
            VprivFormat.expectedFileSize(parsed.bodyOffset, plaintextSize, chunkSize)
        } catch (e: ArithmeticException) {
            throw VprivFormatException("Header length overflow", e)
        }
        if (actualFileSize != expected) {
            throw VprivFormatException("File length mismatch: actual=$actualFileSize expected=$expected")
        }
        return parsed
    }
}

object VprivWriter {
    fun writeToFile(
        targetFile: File,
        vmk: ByteArray,
        videoStream: InputStream,
        metadata: VprivWriteMeta,
        thumbnailBytes: ByteArray? = null,
        subtitles: List<VprivSubtitleInput> = emptyList(),
        cancelled: AtomicBoolean? = null,
        onProgress: ((Long) -> Unit)? = null
    ): VprivWriteResult {
        require(vmk.size == 32) { "VMK must be 32 bytes" }
        require(subtitles.size <= VprivFormat.MAX_SUBTITLE_COUNT) { "Too many subtitles" }
        if (targetFile.exists()) {
            throw VprivFormatException("Target file already exists")
        }
        targetFile.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw VprivFormatException("Cannot create target directory")
            }
        }
        if (!targetFile.createNewFile()) {
            throw VprivFormatException("Cannot exclusively create target file")
        }

        val dek = VaultCrypto.randomBytes(32)
        val keyMeta = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_META, 32)
        val keyThumb = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_THUMB, 32)
        val keySub = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_SUB, 32)
        val keyVideo = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_VIDEO, 32)

        try {
            // Prepare subtitle bundle and metadata entries.
            val subBundle = ByteArrayOutputStream()
            val subEntries = ArrayList<VprivSubtitleEntry>(subtitles.size)
            val subSha256s = ArrayList<String>(subtitles.size)
            for (sub in subtitles) {
                val offset = subBundle.size()
                subBundle.write(sub.bytes)
                subEntries.add(
                    VprivSubtitleEntry(
                        name = sub.name,
                        format = sub.format,
                        offset = offset,
                        length = sub.bytes.size,
                        language = sub.language
                    )
                )
                subSha256s.add(VprivFormat.sha256Hex(sub.bytes))
            }
            val subPlainBytes = subBundle.toByteArray()

            val fullMeta = VprivMetadata(
                schemaVersion = 1,
                originalName = metadata.originalName,
                ext = metadata.ext,
                mime = metadata.mime,
                durationMs = metadata.durationMs,
                width = metadata.width,
                height = metadata.height,
                thumbnailMime = if (thumbnailBytes != null && thumbnailBytes.isNotEmpty()) {
                    metadata.thumbnailMime ?: "image/jpeg"
                } else {
                    null
                },
                subtitles = subEntries
            )
            val metaJsonBytes = VprivMetadataJson.encode(fullMeta).toByteArray(StandardCharsets.UTF_8)
            val metaCipherLen = VprivFormat.NONCE_SIZE + metaJsonBytes.size + VprivFormat.TAG_SIZE
            if (metaCipherLen > VprivFormat.MAX_META_CIPHER_LEN) {
                throw VprivFormatException("Metadata exceeds limit")
            }

            var flags = 0
            val thumbSection: ByteArray?
            val thumbSha256: String?
            if (thumbnailBytes != null && thumbnailBytes.isNotEmpty()) {
                flags = flags or VprivFormat.FLAG_HAS_THUMBNAIL
                val sectionLen = VprivFormat.NONCE_SIZE + thumbnailBytes.size + VprivFormat.TAG_SIZE
                if (sectionLen > VprivFormat.MAX_THUMB_CIPHER_LEN) {
                    throw VprivFormatException("Thumbnail exceeds limit")
                }
                val nonce = VaultCrypto.randomBytes(VprivFormat.NONCE_SIZE)
                val cipher = VaultCrypto.aesGcmEncrypt(
                    keyThumb,
                    nonce,
                    thumbnailBytes,
                    VprivFormat.thumbAad(sectionLen)
                )
                thumbSection = nonce + cipher
                thumbSha256 = VprivFormat.sha256Hex(thumbnailBytes)
            } else {
                thumbSection = null
                thumbSha256 = null
            }

            val subsSection: ByteArray?
            if (subPlainBytes.isNotEmpty()) {
                flags = flags or VprivFormat.FLAG_HAS_SUBTITLES
                val sectionLen = VprivFormat.NONCE_SIZE + subPlainBytes.size + VprivFormat.TAG_SIZE
                if (sectionLen > VprivFormat.MAX_SUBS_CIPHER_LEN) {
                    throw VprivFormatException("Subtitles exceed limit")
                }
                val nonce = VaultCrypto.randomBytes(VprivFormat.NONCE_SIZE)
                val cipher = VaultCrypto.aesGcmEncrypt(
                    keySub,
                    nonce,
                    subPlainBytes,
                    VprivFormat.subsAad(sectionLen)
                )
                subsSection = nonce + cipher
            } else {
                subsSection = null
            }

            val thumbCipherLen = thumbSection?.size ?: 0
            val subsCipherLen = subsSection?.size ?: 0
            val bodyOffset = VprivFormat.HEADER_SIZE.toLong() +
                metaCipherLen.toLong() +
                thumbCipherLen.toLong() +
                subsCipherLen.toLong()

            val dekWrapNonce = VaultCrypto.randomBytes(VprivFormat.NONCE_SIZE)
            val wrappedDek = VaultCrypto.aesGcmEncrypt(vmk, dekWrapNonce, dek, VprivFormat.wrapDekAad())
            val chunkNoncePrefix = VaultCrypto.randomBytes(VprivFormat.CHUNK_NONCE_PREFIX_SIZE)

            val sha256 = MessageDigest.getInstance("SHA-256")
            var totalPlaintext = 0L
            var chunkIndex = 0L
            val chunkBuf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)

            RandomAccessFile(targetFile, "rw").use { raf ->
                raf.seek(bodyOffset)
                while (true) {
                    if (cancelled?.get() == true) {
                        throw VprivFormatException("Write cancelled")
                    }
                    val readCount = readFullChunk(videoStream, chunkBuf, cancelled)
                    if (readCount <= 0) break
                    val plainSlice = if (readCount == chunkBuf.size) chunkBuf else chunkBuf.copyOf(readCount)
                    sha256.update(plainSlice)
                    val nonce = VprivFormat.chunkNonce(chunkNoncePrefix, chunkIndex)
                    val aad = VprivFormat.chunkAad(chunkIndex, readCount)
                    val cipherChunk = VaultCrypto.aesGcmEncrypt(keyVideo, nonce, plainSlice, aad)
                    raf.write(cipherChunk)
                    totalPlaintext += readCount.toLong()
                    chunkIndex++
                    onProgress?.invoke(totalPlaintext)
                }

                if (totalPlaintext <= 0L) {
                    throw VprivFormatException("Empty video stream is not allowed")
                }

                val header = VprivHeaderCodec.encode(
                    flags = flags,
                    chunkSize = VprivFormat.DEFAULT_CHUNK_SIZE,
                    plaintextSize = totalPlaintext,
                    dekWrapNonce = dekWrapNonce,
                    wrappedDek = wrappedDek,
                    chunkNoncePrefix = chunkNoncePrefix,
                    metaCipherLen = metaCipherLen,
                    thumbCipherLen = thumbCipherLen,
                    subsCipherLen = subsCipherLen
                )
                val metaNonce = VaultCrypto.randomBytes(VprivFormat.NONCE_SIZE)
                val metaCipher = VaultCrypto.aesGcmEncrypt(keyMeta, metaNonce, metaJsonBytes, header)

                raf.seek(0L)
                raf.write(header)
                raf.write(metaNonce)
                raf.write(metaCipher)
                if (thumbSection != null) raf.write(thumbSection)
                if (subsSection != null) raf.write(subsSection)
                raf.fd.sync()
            }

            val expectedPhysical = VprivFormat.expectedFileSize(
                bodyOffset,
                totalPlaintext,
                VprivFormat.DEFAULT_CHUNK_SIZE
            )
            return VprivWriteResult(
                plaintextSize = totalPlaintext,
                physicalSize = expectedPhysical,
                videoSha256Hex = VprivFormat.toHex(sha256.digest()),
                thumbnailSha256Hex = thumbSha256,
                subtitleSha256Hexes = subSha256s,
                metadata = fullMeta
            )
        } catch (e: Exception) {
            runCatching { targetFile.delete() }
            throw e
        } finally {
            VaultCrypto.wipe(dek, keyMeta, keyThumb, keySub, keyVideo)
        }
    }

    private fun readFullChunk(stream: InputStream, buffer: ByteArray, cancelled: AtomicBoolean?): Int {
        var offset = 0
        while (offset < buffer.size) {
            if (cancelled?.get() == true) throw VprivFormatException("Write cancelled")
            val n = stream.read(buffer, offset, buffer.size - offset)
            if (n < 0) break
            if (n == 0) throw VprivFormatException("Source made no read progress")
            offset += n
        }
        return offset
    }
}

class VprivReader private constructor(
    private val raf: RandomAccessFile,
    private val header: VprivParsedHeader,
    private val keyThumb: ByteArray,
    private val keySub: ByteArray,
    private val keyVideo: ByteArray,
    val metadata: VprivMetadata
) : Closeable {
    private val ioLock = Any()
    @Volatile
    private var closed = false
    private var cachedChunkIndex: Long = -1L
    private var cachedChunkPlain: ByteArray? = null

    val plaintextSize: Long get() = header.plaintextSize
    val chunkCount: Long get() = VprivFormat.chunkCount(header.plaintextSize, header.chunkSize)

    fun readThumbnail(): ByteArray? = synchronized(ioLock) {
        ensureOpen()
        if (header.thumbCipherLen == 0) return null
        val section = ByteArray(header.thumbCipherLen)
        raf.seek(header.thumbOffset)
        raf.readFully(section)
        val nonce = section.copyOfRange(0, VprivFormat.NONCE_SIZE)
        val cipher = section.copyOfRange(VprivFormat.NONCE_SIZE, section.size)
        return try {
            VaultCrypto.aesGcmDecrypt(keyThumb, nonce, cipher, VprivFormat.thumbAad(header.thumbCipherLen))
        } catch (e: Exception) {
            throw VprivFormatException("Thumbnail authentication failed", e)
        }
    }

    fun readSubtitleBundle(): ByteArray? = synchronized(ioLock) {
        ensureOpen()
        if (header.subsCipherLen == 0) return null
        val section = ByteArray(header.subsCipherLen)
        raf.seek(header.subsOffset)
        raf.readFully(section)
        val nonce = section.copyOfRange(0, VprivFormat.NONCE_SIZE)
        val cipher = section.copyOfRange(VprivFormat.NONCE_SIZE, section.size)
        val plain = try {
            VaultCrypto.aesGcmDecrypt(keySub, nonce, cipher, VprivFormat.subsAad(header.subsCipherLen))
        } catch (e: Exception) {
            throw VprivFormatException("Subtitles authentication failed", e)
        }
        validateSubtitleEntries(metadata.subtitles, plain.size)
        return plain
    }

    fun readSubtitle(index: Int): ByteArray = synchronized(ioLock) {
        ensureOpen()
        if (index !in metadata.subtitles.indices) {
            throw IndexOutOfBoundsException("Subtitle index out of range: $index")
        }
        val bundle = readSubtitleBundle()
            ?: throw VprivFormatException("Missing subtitles bundle")
        val entry = metadata.subtitles[index]
        return bundle.copyOfRange(entry.offset, entry.offset + entry.length)
    }

    fun readVideoRange(start: Long, maxLength: Int, dest: ByteArray, destOffset: Int): Int =
        synchronized(ioLock) {
            ensureOpen()
            if (maxLength <= 0) return 0
            if (start < 0L || start >= header.plaintextSize) return -1
            val remaining = (header.plaintextSize - start).coerceAtMost(maxLength.toLong()).toInt()
            var copied = 0
            var cursor = start
            while (copied < remaining) {
                val chunkIdx = cursor / header.chunkSize.toLong()
                val offsetInChunk = (cursor % header.chunkSize.toLong()).toInt()
                val plainChunk = loadChunkLocked(chunkIdx)
                val take = minOf(plainChunk.size - offsetInChunk, remaining - copied)
                System.arraycopy(plainChunk, offsetInChunk, dest, destOffset + copied, take)
                copied += take
                cursor += take.toLong()
            }
            return copied
        }

    private fun loadChunkLocked(chunkIndex: Long): ByteArray {
        if (cachedChunkIndex == chunkIndex) {
            cachedChunkPlain?.let { return it }
        }
        val totalChunks = chunkCount
        val expectedPlainLen = if (chunkIndex < totalChunks - 1L) {
            header.chunkSize
        } else {
            (header.plaintextSize - chunkIndex * header.chunkSize.toLong()).toInt()
        }
        val physOffset = VprivFormat.chunkPhysicalOffset(header.bodyOffset, chunkIndex, header.chunkSize)
        val cipherBuf = ByteArray(expectedPlainLen + VprivFormat.TAG_SIZE)
        raf.seek(physOffset)
        raf.readFully(cipherBuf)

        val nonce = VprivFormat.chunkNonce(header.chunkNoncePrefix, chunkIndex)
        val aad = VprivFormat.chunkAad(chunkIndex, expectedPlainLen)
        val plain = try {
            VaultCrypto.aesGcmDecrypt(keyVideo, nonce, cipherBuf, aad)
        } catch (e: Exception) {
            throw VprivFormatException("Chunk $chunkIndex authentication failed", e)
        }
        if (plain.size != expectedPlainLen) {
            VaultCrypto.wipe(plain)
            throw VprivFormatException("Decrypted chunk length mismatch")
        }
        VaultCrypto.wipe(cachedChunkPlain)
        cachedChunkIndex = chunkIndex
        cachedChunkPlain = plain
        return plain
    }

    private fun ensureOpen() {
        if (closed) throw IOException("VprivReader is closed")
    }

    override fun close() {
        synchronized(ioLock) {
            if (closed) return
            closed = true
            VaultCrypto.wipe(cachedChunkPlain, keyThumb, keySub, keyVideo)
            cachedChunkPlain = null
            cachedChunkIndex = -1L
            runCatching { raf.close() }
        }
    }

    companion object {
        fun open(file: File, vmk: ByteArray): VprivReader {
            require(vmk.size == 32) { "VMK must be 32 bytes" }
            if (!file.isFile) throw VprivFormatException("Container file does not exist")
            val raf = RandomAccessFile(file, "r")
            var dek: ByteArray? = null
            var keyMeta: ByteArray? = null
            var keyThumb: ByteArray? = null
            var keySub: ByteArray? = null
            var keyVideo: ByteArray? = null
            try {
                val actualLen = raf.length()
                if (actualLen < VprivFormat.HEADER_SIZE.toLong()) {
                    throw VprivFormatException("File shorter than header")
                }
                val rawHeader = ByteArray(VprivFormat.HEADER_SIZE)
                raf.seek(0L)
                raf.readFully(rawHeader)
                val header = VprivHeaderCodec.decode(rawHeader, actualLen)

                dek = try {
                    VaultCrypto.aesGcmDecrypt(vmk, header.dekWrapNonce, header.wrappedDek, VprivFormat.wrapDekAad())
                } catch (e: Exception) {
                    throw VprivFormatException("DEK unwrap failed (wrong space or corrupted header)", e)
                }
                if (dek.size != 32) throw VprivFormatException("Invalid DEK size")

                keyMeta = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_META, 32)
                keyThumb = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_THUMB, 32)
                keySub = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_SUB, 32)
                keyVideo = VaultCrypto.hkdfSha256(dek, VprivFormat.INFO_VIDEO, 32)

                val metaSection = ByteArray(header.metaCipherLen)
                raf.seek(header.metaOffset)
                raf.readFully(metaSection)
                val metaNonce = metaSection.copyOfRange(0, VprivFormat.NONCE_SIZE)
                val metaCipher = metaSection.copyOfRange(VprivFormat.NONCE_SIZE, metaSection.size)
                val metaPlain = try {
                    VaultCrypto.aesGcmDecrypt(keyMeta, metaNonce, metaCipher, header.rawHeader)
                } catch (e: Exception) {
                    throw VprivFormatException("Metadata / header authentication failed", e)
                }
                val metadata = VprivMetadataJson.decode(String(metaPlain, StandardCharsets.UTF_8))
                if (metadata.schemaVersion != 1) {
                    throw VprivFormatException("Unsupported metadata schemaVersion: ${metadata.schemaVersion}")
                }
                if (metadata.subtitles.size > VprivFormat.MAX_SUBTITLE_COUNT) {
                    throw VprivFormatException("Too many subtitle entries")
                }
                if (header.subsCipherLen == 0 && metadata.subtitles.isNotEmpty()) {
                    throw VprivFormatException("Subtitles listed in metadata without subtitle bundle")
                }
                if (header.subsCipherLen > 0 && metadata.subtitles.isEmpty()) {
                    throw VprivFormatException("Subtitle bundle present with empty metadata list")
                }
                VaultCrypto.wipe(dek, keyMeta)
                return VprivReader(raf, header, keyThumb, keySub, keyVideo, metadata)
            } catch (e: Exception) {
                VaultCrypto.wipe(dek, keyMeta, keyThumb, keySub, keyVideo)
                runCatching { raf.close() }
                throw e
            }
        }

        internal fun validateSubtitleEntries(entries: List<VprivSubtitleEntry>, bundleSize: Int) {
            var expectedOffset = 0
            for (entry in entries) {
                if (entry.offset != expectedOffset || entry.length < 0) {
                    throw VprivFormatException("Non-contiguous subtitle offset")
                }
                if (entry.offset + entry.length > bundleSize) {
                    throw VprivFormatException("Subtitle offset out of bounds")
                }
                expectedOffset += entry.length
            }
            if (expectedOffset != bundleSize) {
                throw VprivFormatException("Subtitle bundle length mismatch")
            }
        }
    }
}

object VprivVerifier {
    fun verifyFullReadback(
        file: File,
        vmk: ByteArray,
        expected: VprivWriteResult? = null,
        cancelled: AtomicBoolean? = null,
        onProgress: ((Long) -> Unit)? = null
    ): VprivVerifiedInfo {
        VprivReader.open(file, vmk).use { reader ->
            val thumbBytes = reader.readThumbnail()
            val thumbSha = thumbBytes?.let { VprivFormat.sha256Hex(it) }
            if (expected != null && thumbSha != expected.thumbnailSha256Hex) {
                throw VprivFormatException("Thumbnail SHA-256 mismatch")
            }

            val subShas = mutableListOf<String>()
            if (reader.metadata.subtitles.isNotEmpty()) {
                val bundle = reader.readSubtitleBundle()
                    ?: throw VprivFormatException("Missing subtitle bundle")
                for (entry in reader.metadata.subtitles) {
                    val slice = bundle.copyOfRange(entry.offset, entry.offset + entry.length)
                    subShas.add(VprivFormat.sha256Hex(slice))
                }
            }
            if (expected != null && subShas != expected.subtitleSha256Hexes) {
                throw VprivFormatException("Subtitle SHA-256 mismatch")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
            var pos = 0L
            while (pos < reader.plaintextSize) {
                if (cancelled?.get() == true) {
                    throw VprivFormatException("Verification cancelled")
                }
                val n = reader.readVideoRange(pos, buf.size, buf, 0)
                if (n <= 0) throw VprivFormatException("Unexpected EOF during full readback")
                digest.update(buf, 0, n)
                pos += n.toLong()
                onProgress?.invoke(pos)
            }
            if (cancelled?.get() == true) throw VprivFormatException("Verification cancelled")
            if (pos != reader.plaintextSize) {
                throw VprivFormatException("Readback length mismatch")
            }
            val videoSha = VprivFormat.toHex(digest.digest())
            if (expected != null) {
                if (pos != expected.plaintextSize || videoSha != expected.videoSha256Hex) {
                    throw VprivFormatException("Video SHA-256 or length mismatch on readback")
                }
            }
            return VprivVerifiedInfo(
                plaintextSize = pos,
                videoSha256Hex = videoSha,
                thumbnailSha256Hex = thumbSha,
                subtitleSha256Hexes = subShas,
                metadata = reader.metadata
            )
        }
    }
}

internal object VprivMetadataJson {
    fun encode(meta: VprivMetadata): String {
        val sb = StringBuilder(256)
        sb.append('{')
        sb.append("\"schemaVersion\":").append(meta.schemaVersion).append(',')
        sb.append("\"originalName\":").append(quote(meta.originalName)).append(',')
        sb.append("\"ext\":").append(quote(meta.ext)).append(',')
        sb.append("\"mime\":").append(quote(meta.mime)).append(',')
        sb.append("\"durationMs\":").append(meta.durationMs).append(',')
        sb.append("\"width\":").append(meta.width).append(',')
        sb.append("\"height\":").append(meta.height).append(',')
        if (meta.thumbnailMime != null) {
            sb.append("\"thumbnailMime\":").append(quote(meta.thumbnailMime)).append(',')
        }
        sb.append("\"subtitles\":[")
        meta.subtitles.forEachIndexed { idx, sub ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"name\":").append(quote(sub.name)).append(',')
            sb.append("\"format\":").append(quote(sub.format)).append(',')
            sb.append("\"offset\":").append(sub.offset).append(',')
            sb.append("\"length\":").append(sub.length)
            if (sub.language != null) {
                sb.append(",\"language\":").append(quote(sub.language))
            }
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun decode(json: String): VprivMetadata {
        val root = Parser(json).parseObject()
        val schemaVersion = (root["schemaVersion"] as? Number)?.toInt()
            ?: throw VprivFormatException("Missing schemaVersion")
        val originalName = root["originalName"] as? String
            ?: throw VprivFormatException("Missing originalName")
        val ext = root["ext"] as? String ?: throw VprivFormatException("Missing ext")
        val mime = root["mime"] as? String ?: throw VprivFormatException("Missing mime")
        val durationMs = (root["durationMs"] as? Number)?.toLong() ?: 0L
        val width = (root["width"] as? Number)?.toInt() ?: 0
        val height = (root["height"] as? Number)?.toInt() ?: 0
        val thumbnailMime = root["thumbnailMime"] as? String
        val rawSubs = root["subtitles"] as? List<*>
            ?: throw VprivFormatException("Missing subtitles")
        val subs = rawSubs.map { item ->
            val obj = item as? Map<*, *> ?: throw VprivFormatException("Invalid subtitle entry")
            VprivSubtitleEntry(
                name = obj["name"] as? String ?: throw VprivFormatException("Missing subtitle name"),
                format = obj["format"] as? String ?: throw VprivFormatException("Missing subtitle format"),
                offset = (obj["offset"] as? Number)?.toInt() ?: throw VprivFormatException("Missing subtitle offset"),
                length = (obj["length"] as? Number)?.toInt() ?: throw VprivFormatException("Missing subtitle length"),
                language = obj["language"] as? String
            )
        }
        return VprivMetadata(
            schemaVersion = schemaVersion,
            originalName = originalName,
            ext = ext,
            mime = mime,
            durationMs = durationMs,
            width = width,
            height = height,
            thumbnailMime = thumbnailMime,
            subtitles = subs
        )
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format("\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWs()
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                expect(':')
                skipWs()
                map[key] = parseValue()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw VprivFormatException("Expected ',' or '}' in metadata JSON")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw VprivFormatException("Expected ',' or ']' in metadata JSON")
                }
            }
        }

        private fun parseValue(): Any? {
            skipWs()
            return when (peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                else -> parseNumber()
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= src.length) throw VprivFormatException("Unterminated escape")
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > src.length) throw VprivFormatException("Invalid unicode escape")
                            val code = src.substring(pos, pos + 4).toInt(16)
                            pos += 4
                            sb.append(code.toChar())
                        }
                        else -> throw VprivFormatException("Unknown escape: $esc")
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw VprivFormatException("Unterminated string in metadata JSON")
        }

        private fun parseNumber(): Long {
            val start = pos
            if (peek() == '-') pos++
            while (pos < src.length && src[pos].isDigit()) pos++
            if (pos == start) throw VprivFormatException("Invalid number in metadata JSON")
            return src.substring(start, pos).toLong()
        }

        private fun expect(expected: Char) {
            if (pos >= src.length || src[pos] != expected) {
                throw VprivFormatException("Expected '$expected' at $pos")
            }
            pos++
        }

        private fun expectLiteral(lit: String) {
            if (!src.startsWith(lit, pos)) throw VprivFormatException("Expected $lit")
            pos += lit.length
        }

        private fun peek(): Char = if (pos < src.length) src[pos] else '\u0000'

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}
