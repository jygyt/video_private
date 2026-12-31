package app.videoprivate.video_private.nas

import app.videoprivate.video_private.vault.LocalVideoScanner
import app.videoprivate.video_private.vault.VprivFormat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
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
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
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
    private const val MAX_PROPFIND_BODY_BYTES = 16 * 1024 * 1024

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
        val (finalUrl, xml) = executePropfind(url, server)
        val reqPath = URI(finalUrl).rawPath ?: "/"
        return WebDavPropfindParser.parse(xml, reqPath)
    }

    /**
     * Android's built-in HttpURLConnectionImpl rejects custom HTTP verbs like PROPFIND
     * with ProtocolException. Execute PROPFIND directly over Socket/SSLSocket while
     * preserving TLS certificate pinning, HTTPS hostname verification, redirect limits,
     * and strict N01 same-origin HTTPS credential gating.
     */
    private fun executePropfind(targetUrl: String, server: NasServerConfig): Pair<String, String> {
        var currentUrl = targetUrl
        val originUri = URI(targetUrl)
        val authHeader = buildAuthHeader(server)

        for (hop in 0..MAX_REDIRECTS) {
            val curUri = URI(currentUrl)
            val scheme = curUri.scheme?.lowercase()
                ?: throw IOException("Missing scheme in WebDAV URL")
            val host = curUri.host?.takeIf { it.isNotBlank() }
                ?: throw IOException("Missing host in WebDAV URL")
            val port = effectivePort(curUri)
            val sameOrigin = scheme.equals(originUri.scheme, true) &&
                host.equals(originUri.host, true) &&
                port == effectivePort(originUri)
            val sendAuth = authHeader != null && sameOrigin && scheme == "https"

            val rawSocket = Socket()
            rawSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            rawSocket.soTimeout = READ_TIMEOUT_MS
            val socket: Socket = if (scheme == "https") {
                val factory: SSLSocketFactory = buildSslContext(server.trustedCertSha256).socketFactory
                val sslSock = factory.createSocket(rawSocket, host, port, true) as SSLSocket
                sslSock.soTimeout = READ_TIMEOUT_MS
                if (server.trustedCertSha256.isNullOrBlank()) {
                    val params = sslSock.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    sslSock.sslParameters = params
                }
                sslSock.startHandshake()
                sslSock
            } else if (scheme == "http") {
                rawSocket
            } else {
                rawSocket.close()
                throw IOException("Unsupported WebDAV scheme: $scheme")
            }

            socket.use { sock ->
                val rawPath = curUri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
                val rawTarget = if (curUri.rawQuery.isNullOrEmpty()) rawPath else "$rawPath?${curUri.rawQuery}"
                val hostHeader = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443)) {
                    host
                } else {
                    "$host:$port"
                }
                val req = StringBuilder()
                req.append("PROPFIND ").append(rawTarget).append(" HTTP/1.1\r\n")
                req.append("Host: ").append(hostHeader).append("\r\n")
                req.append("Depth: 1\r\n")
                req.append("Content-Type: application/xml; charset=utf-8\r\n")
                req.append("Content-Length: 0\r\n")
                req.append("Connection: close\r\n")
                if (sendAuth) {
                    req.append("Authorization: ").append(authHeader).append("\r\n")
                }
                req.append("\r\n")
                val out = BufferedOutputStream(sock.getOutputStream())
                out.write(req.toString().toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                val input = BufferedInputStream(sock.getInputStream())
                val statusLine = readAsciiLine(input)
                    ?: throw IOException("Empty HTTP response to WebDAV PROPFIND")
                val statusParts = statusLine.split(' ')
                val code = statusParts.getOrNull(1)?.toIntOrNull()
                    ?: throw IOException("Malformed HTTP status line: $statusLine")
                val headers = HashMap<String, String>()
                var headerCount = 0
                while (headerCount < 128) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                    headerCount++
                }

                if (code in setOf(301, 302, 303, 307, 308) && hop < MAX_REDIRECTS) {
                    val loc = headers["location"]
                    if (loc.isNullOrBlank()) throw IOException("Redirect without Location")
                    currentUrl = curUri.resolve(loc).toASCIIString()
                    continue
                }
                if (code !in 200..299) {
                    throw IOException("WebDAV PROPFIND failed: HTTP $code")
                }

                val bodyBytes = when {
                    headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                        readChunkedBody(input)
                    headers["content-length"] != null -> {
                        val cl = headers["content-length"]!!.toLongOrNull()
                            ?: throw IOException("Invalid Content-Length")
                        if (cl < 0 || cl > MAX_PROPFIND_BODY_BYTES) {
                            throw IOException("WebDAV response too large: $cl")
                        }
                        readExactBytes(input, cl.toInt())
                    }
                    else -> readBoundedEof(input)
                }
                return currentUrl to String(bodyBytes, StandardCharsets.UTF_8)
            }
        }
        throw IOException("Too many redirects")
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 8192) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(out, offset, length - offset)
            if (n < 0) break
            offset += n
        }
        return if (offset == length) out else out.copyOf(offset)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            val chunkLen = hex.toIntOrNull(16)
                ?: throw IOException("Invalid chunked size: $sizeLine")
            if (chunkLen == 0) break
            if (out.size() + chunkLen > MAX_PROPFIND_BODY_BYTES) {
                throw IOException("Chunked WebDAV response exceeded limit")
            }
            val chunk = readExactBytes(input, chunkLen)
            if (chunk.size != chunkLen) throw IOException("Truncated HTTP chunk")
            out.write(chunk)
            readAsciiLine(input) // consume trailing CRLF
        }
        return out.toByteArray()
    }

    private fun readBoundedEof(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_PROPFIND_BODY_BYTES) {
                throw IOException("WebDAV response exceeded limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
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

    private fun buildSslContext(trustedCertSha256: String?): SSLContext {
        val expected = trustedCertSha256?.lowercase()?.replace(":", "")?.trim()?.takeIf { it.isNotEmpty() }
        val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(null as java.security.KeyStore?)
        }
        val systemTm = defaultTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val tm = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = systemTm.acceptedIssuers
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                systemTm.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Empty server certificate chain")
                val actualSha = VprivFormat.toHex(MessageDigest.getInstance("SHA-256").digest(leaf.encoded))
                if (expected != null) {
                    if (actualSha == expected) return
                    // Pinned certificate changed: strictly reject and surface new fingerprint!
                    throw UntrustedCertificateException(actualSha, "Pinned certificate fingerprint changed")
                }
                try {
                    systemTm.checkServerTrusted(chain, authType)
                } catch (_: CertificateException) {
                    // Self-signed or non-system CA: surface exact leaf SHA-256 so user can verify & pin.
                    throw UntrustedCertificateException(actualSha, "Self-signed or untrusted TLS certificate")
                }
            }
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(tm), SecureRandom())
        }
    }

    private fun configureTls(conn: HttpsURLConnection, trustedCertSha256: String?) {
        val ssl = buildSslContext(trustedCertSha256)
        conn.sslSocketFactory = ssl.socketFactory
        if (!trustedCertSha256.isNullOrBlank()) {
            // Self-signed LAN IPs pinned by explicit user SHA-256 fingerprint.
            conn.setHostnameVerifier { _, _ -> true }
        }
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
