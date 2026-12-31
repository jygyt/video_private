package app.videoprivate.video_private.nas

import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.security.cert.CertificateException

enum class NasProtocol {
    WEBDAV,
    SMB;

    companion object {
        fun fromString(raw: String?): NasProtocol = when (raw?.lowercase()) {
            "smb" -> SMB
            else -> WEBDAV
        }
    }
}

data class NasServerConfig(
    val id: String,
    val name: String,
    val protocol: NasProtocol,
    val baseUrl: String,
    val shareName: String = "",
    val domain: String = "",
    val username: String = "",
    val password: String = "",
    val allowPlaintextNoAuth: Boolean = false,
    val trustedCertSha256: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toSafeMap(): Map<String, Any?> = mapOf(
        "id" to id,
        "name" to name,
        "protocol" to protocol.name.lowercase(),
        "baseUrl" to baseUrl,
        "shareName" to shareName,
        "domain" to domain,
        "username" to username,
        "hasPassword" to password.isNotEmpty(),
        "allowPlaintextNoAuth" to allowPlaintextNoAuth,
        "trustedCertSha256" to trustedCertSha256,
        "createdAt" to createdAt
    )
}

data class NasSubtitleRef(
    val path: String,
    val name: String,
    val format: String
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "path" to path,
        "name" to name,
        "format" to format
    )
}

data class NasMediaEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val ext: String,
    val mime: String,
    val lastModifiedMs: Long = 0L,
    val pairedSubtitles: List<NasSubtitleRef> = emptyList()
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "path" to path,
        "name" to name,
        "isDirectory" to isDirectory,
        "size" to sizeBytes,
        "ext" to ext,
        "mime" to mime,
        "lastModifiedMs" to lastModifiedMs,
        "subtitles" to pairedSubtitles.map { it.toMap() }
    )
}

class UntrustedCertificateException(
    val certSha256Hex: String,
    message: String = "Untrusted or changed TLS certificate"
) : CertificateException(message) {
    companion object {
        fun findInCauseChain(throwable: Throwable?): UntrustedCertificateException? {
            var cur = throwable
            var depth = 0
            while (cur != null && depth < 12) {
                if (cur is UntrustedCertificateException) return cur
                cur = cur.cause
                depth++
            }
            return null
        }
    }
}

object NasSecurityPolicy {
    fun validateServerEndpoint(
        protocol: NasProtocol,
        baseUrl: String,
        username: String,
        password: String,
        allowPlaintextNoAuth: Boolean,
        shareName: String = ""
    ) {
        val trimmed = baseUrl.trim()
        require(trimmed.isNotEmpty()) { "Server address must not be empty" }
        when (protocol) {
            NasProtocol.WEBDAV -> {
                val uri = runCatching { URI(trimmed) }.getOrNull()
                    ?: throw IllegalArgumentException("Invalid WebDAV URL")
                val scheme = uri.scheme?.lowercase()
                require(!uri.host.isNullOrBlank()) { "WebDAV host required" }
                when (scheme) {
                    "https" -> Unit
                    "http" -> {
                        if (!allowPlaintextNoAuth) {
                            throw IllegalArgumentException("Plaintext HTTP requires explicit no-auth compatibility mode")
                        }
                        if (username.isNotBlank() || password.isNotBlank()) {
                            throw IllegalArgumentException("Refusing to send credentials over plaintext HTTP")
                        }
                    }
                    else -> throw IllegalArgumentException("Unsupported WebDAV scheme: $scheme")
                }
            }
            NasProtocol.SMB -> {
                require(shareName.trim().isNotEmpty()) { "SMB share name required" }
            }
        }
    }
}

interface RemoteRandomAccessSource : Closeable {
    val length: Long
    val mimeType: String
    val seekable: Boolean

    @Throws(IOException::class)
    fun readRange(offset: Long, length: Int): ByteArray
}

/**
 * Bounded LRU chunk cache (default 16 MiB) for smooth 4K NAS streaming & seeks
 * without unbounded memory growth. Releases all buffers immediately on close().
 */
class BoundedChunkCacheSource(
    private val delegate: RemoteRandomAccessSource,
    private val chunkSize: Int = 512 * 1024,
    private val maxCacheBytes: Long = 16L * 1024L * 1024L
) : RemoteRandomAccessSource {
    private val lock = Any()
    private val maxEntries = (maxCacheBytes / chunkSize.toLong()).toInt().coerceAtLeast(1)
    private val lru = object : LinkedHashMap<Long, ByteArray>(maxEntries + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>): Boolean {
            return size > maxEntries
        }
    }
    @Volatile
    private var closed = false

    override val length: Long get() = delegate.length
    override val mimeType: String get() = delegate.mimeType
    override val seekable: Boolean get() = delegate.seekable

    fun currentCachedBytes(): Long = synchronized(lock) {
        lru.values.sumOf { it.size.toLong() }
    }

    override fun readRange(offset: Long, length: Int): ByteArray {
        if (closed) throw IOException("BoundedChunkCacheSource is closed")
        if (length <= 0 || offset < 0L) return ByteArray(0)
        val total = delegate.length
        if (total > 0L && offset >= total) return ByteArray(0)
        if (!delegate.seekable) {
            return delegate.readRange(offset, length)
        }
        val want = if (total > 0L) minOf(length.toLong(), total - offset).toInt() else length
        val out = ByteArray(want)
        var copied = 0
        var cursor = offset
        while (copied < want) {
            if (closed) throw IOException("BoundedChunkCacheSource closed during read")
            val chunkIdx = cursor / chunkSize.toLong()
            val inChunkOffset = (cursor % chunkSize.toLong()).toInt()
            val chunkBytes = loadChunk(chunkIdx)
            if (inChunkOffset >= chunkBytes.size) break
            val take = minOf(chunkBytes.size - inChunkOffset, want - copied)
            System.arraycopy(chunkBytes, inChunkOffset, out, copied, take)
            copied += take
            cursor += take.toLong()
        }
        return if (copied == out.size) out else out.copyOf(copied)
    }

    private fun loadChunk(chunkIdx: Long): ByteArray {
        synchronized(lock) {
            if (closed) throw IOException("Cache closed")
            lru[chunkIdx]?.let { return it }
        }
        val start = chunkIdx * chunkSize.toLong()
        val fetched = delegate.readRange(start, chunkSize)
        synchronized(lock) {
            if (!closed && fetched.isNotEmpty()) {
                lru[chunkIdx] = fetched
            }
        }
        return fetched
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lru.clear()
        }
        runCatching { delegate.close() }
    }
}
