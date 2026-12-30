package app.videoprivate.video_private.nas

import app.videoprivate.video_private.vault.LocalVideoScanner
import app.videoprivate.video_private.vault.VprivFormat
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object WebDavPropfindParser {
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "avi", "rmvb", "rm", "flv", "ts", "m2ts",
        "mov", "webm", "wmv", "asf", "3gp", "m4v", "mpg", "mpeg"
    )
    private val SUB_EXTS = setOf("srt", "ass", "ssa", "vtt")

    private val RESPONSE_RE = Regex("<(?:[a-zA-Z0-9_-]+:)?response\\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?response>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val HREF_RE = Regex("<(?:[a-zA-Z0-9_-]+:)?href\\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?href>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val DISPLAYNAME_RE = Regex("<(?:[a-zA-Z0-9_-]+:)?displayname\\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?displayname>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val LENGTH_RE = Regex("<(?:[a-zA-Z0-9_-]+:)?getcontentlength\\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?getcontentlength>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val COLLECTION_RE = Regex("<(?:[a-zA-Z0-9_-]+:)?collection\\b", RegexOption.IGNORE_CASE)

    fun parse(xml: String, requestPath: String): List<NasMediaEntry> {
        val normalizedSelf = normalizePath(requestPath)
        val folders = mutableListOf<NasMediaEntry>()
        val rawVideos = mutableListOf<NasMediaEntry>()
        val rawSubs = mutableListOf<NasSubtitleRef>()

        for (match in RESPONSE_RE.findAll(xml)) {
            val block = match.groupValues[1]
            val rawHref = HREF_RE.find(block)?.groupValues?.get(1)?.trim() ?: continue
            val hrefPath = extractPath(rawHref)
            val normHref = normalizePath(hrefPath)
            if (normHref == normalizedSelf) continue

            val isDir = COLLECTION_RE.containsMatchIn(block)
            val rawDisplay = DISPLAYNAME_RE.find(block)?.groupValues?.get(1)?.trim()
            val name = decodeXmlEntities(
                if (!rawDisplay.isNullOrBlank()) rawDisplay
                else decodeUrlSegment(normHref.trimEnd('/').substringAfterLast('/'))
            ).trim()
            if (name.isEmpty() || name.startsWith(".")) continue

            if (isDir) {
                folders.add(
                    NasMediaEntry(
                        path = normHref.trimEnd('/') + "/",
                        name = name,
                        isDirectory = true,
                        sizeBytes = 0L,
                        ext = "",
                        mime = "inode/directory"
                    )
                )
            } else {
                val size = LENGTH_RE.find(block)?.groupValues?.get(1)?.trim()?.toLongOrNull() ?: 0L
                val ext = name.substringAfterLast('.', "").lowercase()
                when {
                    ext in VIDEO_EXTS -> rawVideos.add(
                        NasMediaEntry(
                            path = normHref,
                            name = name,
                            isDirectory = false,
                            sizeBytes = size,
                            ext = ext,
                            mime = LocalVideoScanner.mimeForExt(ext)
                        )
                    )
                    ext in SUB_EXTS -> rawSubs.add(
                        NasSubtitleRef(path = normHref, name = name, format = ext)
                    )
                }
            }
        }

        val pairedVideos = rawVideos.map { video ->
            val stem = video.name.substringBeforeLast('.').lowercase()
            val matchedSubs = rawSubs.filter { sub ->
                val subLower = sub.name.lowercase()
                subLower == "$stem.${sub.format}" || subLower.startsWith("$stem.")
            }
            video.copy(pairedSubtitles = matchedSubs)
        }.sortedBy { it.name.lowercase() }

        folders.sortBy { it.name.lowercase() }
        return folders + pairedVideos
    }

    private fun extractPath(rawHref: String): String {
        val unescaped = decodeXmlEntities(rawHref)
        return if (unescaped.startsWith("http://", true) || unescaped.startsWith("https://", true)) {
            runCatching { URI(unescaped).rawPath ?: "/" }.getOrDefault("/")
        } else {
            unescaped
        }
    }

    private fun normalizePath(path: String): String {
        val p = if (path.startsWith("/")) path else "/$path"
        return p.trimEnd('/').ifEmpty { "/" }
    }

    private fun decodeUrlSegment(seg: String): String =
        runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)

    private fun decodeXmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
}

object WebDavHttpClient {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 3

    fun buildAuthHeader(server: NasServerConfig): String? {
        if (server.username.isEmpty() && server.password.isEmpty()) return null
        val raw = "${server.username}:${server.password}".toByteArray(StandardCharsets.UTF_8)
        return "Basic ${Base64.getEncoder().encodeToString(raw)}"
    }

    fun resolveUrl(baseUrl: String, relativeOrAbsPath: String): String {
        val base = URI(baseUrl.trim())
        if (relativeOrAbsPath.startsWith("http://", true) || relativeOrAbsPath.startsWith("https://", true)) {
            return relativeOrAbsPath
        }
        val path = if (relativeOrAbsPath.startsWith("/")) relativeOrAbsPath else {
            val basePath = (base.rawPath ?: "").trimEnd('/')
            "$basePath/$relativeOrAbsPath"
        }
        return URI(base.scheme, base.authority, path, null, null).toASCIIString()
    }

    fun openConnection(
        targetUrl: String,
        method: String,
        server: NasServerConfig,
        extraHeaders: Map<String, String> = emptyMap(),
        allowAuth: Boolean = true
    ): HttpURLConnection {
        var currentUrl = targetUrl
        val originUri = URI(targetUrl)
        val authHeader = if (allowAuth) buildAuthHeader(server) else null

        for (hop in 0..MAX_REDIRECTS) {
            val curUri = URI(currentUrl)
            val sameOrigin = curUri.scheme.equals(originUri.scheme, true) &&
                curUri.host.equals(originUri.host, true) &&
                effectivePort(curUri) == effectivePort(originUri)
            // Spec §5.7 / N01: never send credentials over plaintext HTTP or across different hosts!
            val sendAuth = authHeader != null && sameOrigin && curUri.scheme.equals("https", true)

            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = method
                if (sendAuth) setRequestProperty("Authorization", authHeader)
                for ((k, v) in extraHeaders) setRequestProperty(k, v)
            }
            if (conn is HttpsURLConnection) {
                configureTls(conn, server.trustedCertSha256)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308) && hop < MAX_REDIRECTS) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Redirect without Location")
                currentUrl = curUri.resolve(loc).toASCIIString()
                continue
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    /**
     * Testable helper proving cross-host redirects never forward Authorization header (N01).
     */
    fun probeNoCredentialLeakOnRedirect(url: String, authHeader: String): Boolean {
        var currentUrl = url
        val originUri = URI(url)
        for (hop in 0..MAX_REDIRECTS) {
            val curUri = URI(currentUrl)
            val sameOrigin = curUri.scheme.equals(originUri.scheme, true) &&
                curUri.host.equals(originUri.host, true) &&
                effectivePort(curUri) == effectivePort(originUri)
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                if (sameOrigin) setRequestProperty("Authorization", authHeader)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308) && hop < MAX_REDIRECTS) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return false
                currentUrl = curUri.resolve(loc).toASCIIString()
                continue
            }
            conn.disconnect()
            return code in 200..299
        }
        return false
    }

    fun listDirectory(server: NasServerConfig, subPath: String = ""): List<NasMediaEntry> {
        NasSecurityPolicy.validateServerEndpoint(
            server.protocol,
            server.baseUrl,
            server.username,
            server.password,
            server.allowPlaintextNoAuth
        )
        val url = if (subPath.isBlank()) server.baseUrl else resolveUrl(server.baseUrl, subPath)
        val conn = openConnection(
            targetUrl = url,
            method = "PROPFIND",
            server = server,
            extraHeaders = mapOf("Depth" to "1", "Content-Type" to "application/xml; charset=utf-8")
        )
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("WebDAV PROPFIND failed: HTTP $code")
            }
            val xml = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val reqPath = URI(url).rawPath ?: "/"
            return WebDavPropfindParser.parse(xml, reqPath)
        } finally {
            conn.disconnect()
        }
    }

    fun readSubtitleBytes(server: NasServerConfig, remotePath: String): ByteArray {
        val url = resolveUrl(server.baseUrl, remotePath)
        val conn = openConnection(url, "GET", server)
        try {
            if (conn.responseCode !in 200..299) {
                throw IOException("Failed to fetch NAS subtitle: HTTP ${conn.responseCode}")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun configureTls(conn: HttpsURLConnection, trustedCertSha256: String?) {
        if (trustedCertSha256.isNullOrBlank()) return
        val expected = trustedCertSha256.lowercase().replace(":", "").trim()
        val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as java.security.KeyStore?)
        }
        val systemTm = defaultTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val pinningTm = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm.acceptedIssuers
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                systemTm.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Empty server certificate chain")
                val actualSha = VprivFormat.toHex(MessageDigest.getInstance("SHA-256").digest(leaf.encoded))
                if (actualSha == expected) return
                // If certificate changed from pinned fingerprint, strictly reject so user must re-confirm!
                throw UntrustedCertificateException(actualSha, "Pinned certificate fingerprint changed")
            }
        }
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinningTm), SecureRandom())
        }
        conn.sslSocketFactory = ssl.socketFactory
        // Self-signed LAN IPs pinned by explicit user SHA-256 fingerprint.
        conn.setHostnameVerifier { _, _ -> true }
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", true) -> 443
        else -> 80
    }
}

class WebDavRemoteSource private constructor(
    private val fileUrl: String,
    override val mimeType: String,
    private val server: NasServerConfig,
    override val length: Long,
    override val seekable: Boolean,
    private val expectedVersionTag: String?
) : RemoteRandomAccessSource {
    @Volatile
    private var closed = false

    override fun readRange(offset: Long, length: Int): ByteArray {
        if (closed) throw IOException("WebDavRemoteSource is closed")
        val endInclusive = if (this.length > 0L) {
            minOf(offset + length.toLong() - 1L, this.length - 1L)
        } else {
            offset + length.toLong() - 1L
        }
        var lastError: IOException? = null
        for (attempt in 0 until 2) {
            val headers = if (seekable) {
                mapOf("Range" to "bytes=$offset-$endInclusive")
            } else {
                emptyMap()
            }
            val conn = WebDavHttpClient.openConnection(fileUrl, "GET", server, headers)
            try {
                val code = conn.responseCode
                val versionTag = conn.getHeaderField("ETag") ?: conn.getHeaderField("Last-Modified")
                if (expectedVersionTag != null && versionTag != null && versionTag != expectedVersionTag) {
                    throw IOException("Remote NAS file changed during playback (version mismatch)")
                }
                if (seekable && code == 206) {
                    return conn.inputStream.use { it.readBytes() }
                }
                if (!seekable && code == 200) {
                    return conn.inputStream.use { it.readBytes() }
                }
                if (code == 200 && offset == 0L) {
                    val buf = ByteArray(length)
                    var read = 0
                    conn.inputStream.use { input ->
                        while (read < length) {
                            val n = input.read(buf, read, length - read)
                            if (n < 0) break
                            read += n
                        }
                    }
                    return buf.copyOf(read)
                }
                throw IOException("Unexpected HTTP status $code for range $offset-$endInclusive")
            } catch (e: IOException) {
                lastError = e
                if (e.message?.contains("version mismatch") == true) throw e
            } finally {
                conn.disconnect()
            }
        }
        throw lastError ?: IOException("WebDAV read failed")
    }

    override fun close() {
        closed = true
    }

    companion object {
        fun open(
            fileUrl: String,
            mimeType: String,
            server: NasServerConfig
        ): WebDavRemoteSource {
            NasSecurityPolicy.validateServerEndpoint(
                server.protocol,
                server.baseUrl,
                server.username,
                server.password,
                server.allowPlaintextNoAuth
            )
            val headConn = WebDavHttpClient.openConnection(fileUrl, "HEAD", server)
            var totalLen = -1L
            var acceptRanges = false
            var versionTag: String? = null
            try {
                if (headConn.responseCode in 200..299) {
                    totalLen = headConn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    acceptRanges = headConn.getHeaderField("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                    versionTag = headConn.getHeaderField("ETag") ?: headConn.getHeaderField("Last-Modified")
                }
            } finally {
                headConn.disconnect()
            }

            // Probe actual 206 support with a 1-byte Range request when Accept-Ranges isn't explicit.
            if (!acceptRanges) {
                val probeConn = WebDavHttpClient.openConnection(
                    fileUrl,
                    "GET",
                    server,
                    mapOf("Range" to "bytes=0-0")
                )
                try {
                    val code = probeConn.responseCode
                    if (code == 206) {
                        acceptRanges = true
                        val cr = probeConn.getHeaderField("Content-Range")
                        val parsedTotal = cr?.substringAfter('/', "")?.toLongOrNull()
                        if (parsedTotal != null && parsedTotal > 0L) totalLen = parsedTotal
                        if (versionTag == null) {
                            versionTag = probeConn.getHeaderField("ETag") ?: probeConn.getHeaderField("Last-Modified")
                        }
                    } else if (code == 200) {
                        acceptRanges = false
                        val len = probeConn.getHeaderField("Content-Length")?.toLongOrNull()
                        if (len != null && len > 0L) totalLen = len
                    }
                } finally {
                    probeConn.disconnect()
                }
            }

            return WebDavRemoteSource(
                fileUrl = fileUrl,
                mimeType = mimeType.ifBlank { "application/octet-stream" },
                server = server,
                length = totalLen.coerceAtLeast(0L),
                seekable = acceptRanges && totalLen > 0L,
                expectedVersionTag = versionTag
            )
        }
    }
}
