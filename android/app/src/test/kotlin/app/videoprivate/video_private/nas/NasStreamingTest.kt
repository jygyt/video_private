package app.videoprivate.video_private.nas

import app.videoprivate.video_private.vault.LocalMediaProxy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private class MiniMockHttpServer(
    private val handler: (method: String, path: String, headers: Map<String, String>) -> MockResp
) : AutoCloseable {
    data class MockResp(
        val code: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0)
    )

    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort

    private val thread = Thread {
        while (running.get()) {
            val sock = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            Thread {
                sock.use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val reqLine = readLine(input) ?: return@Thread
                    val parts = reqLine.split(' ')
                    val method = parts[0]
                    val path = parts[1]
                    val headers = HashMap<String, String>()
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val c = line.indexOf(':')
                        if (c > 0) headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
                    }
                    val resp = handler(method, path, headers)
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 ").append(resp.code).append(' ').append(resp.reason).append("\r\n")
                    for ((k, v) in resp.headers) sb.append(k).append(": ").append(v).append("\r\n")
                    val hasChunked = resp.headers.any { (k, v) ->
                        k.equals("Transfer-Encoding", true) && v.contains("chunked", true)
                    }
                    if (!hasChunked && !resp.headers.keys.any { it.equals("Content-Length", true) }) {
                        sb.append("Content-Length: ").append(resp.body.size).append("\r\n")
                    }
                    sb.append("Connection: close\r\n\r\n")
                    val out = s.getOutputStream()
                    out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                    if (method != "HEAD" && resp.body.isNotEmpty()) out.write(resp.body)
                    out.flush()
                }
            }.start()
        }
    }.apply {
        isDaemon = true
        start()
    }

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
    }
}

class NasStreamingTest {

    @Test
    fun webDavPropfindParsesFoldersVideosAndPairsSameFolderSubtitles() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/movies/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/movies/SciFi/</d:href>
                <d:propstat><d:prop><d:displayname>SciFi</d:displayname><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/movies/Dune.4K.HDR.mkv</d:href>
                <d:propstat><d:prop><d:getcontentlength>4294967296</d:getcontentlength></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/movies/Dune.4K.HDR.chs.ass</d:href>
                <d:propstat><d:prop><d:getcontentlength>124000</d:getcontentlength></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/movies/Dune.4K.HDR.srt</d:href>
                <d:propstat><d:prop><d:getcontentlength>84000</d:getcontentlength></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/movies/readme.txt</d:href>
                <d:propstat><d:prop><d:getcontentlength>200</d:getcontentlength></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val entries = WebDavPropfindParser.parse(xml, "/movies/")
        assertEquals(2, entries.size)
        assertTrue(entries[0].isDirectory)
        assertEquals("SciFi", entries[0].name)

        val video = entries[1]
        assertFalse(video.isDirectory)
        assertEquals("Dune.4K.HDR.mkv", video.name)
        assertEquals(4294967296L, video.sizeBytes)
        assertEquals(2, video.pairedSubtitles.size)
        assertTrue(video.pairedSubtitles.any { it.name == "Dune.4K.HDR.chs.ass" && it.format == "ass" })
        assertTrue(video.pairedSubtitles.any { it.name == "Dune.4K.HDR.srt" && it.format == "srt" })
    }

    @Test
    fun boundedRingBufferEnforcesMemoryCapAndReleasesOnClose() {
        val data = Random(1001).nextBytes(256 * 1024)
        val reads = AtomicInteger(0)
        val backing = object : RemoteRandomAccessSource {
            override val length: Long = data.size.toLong()
            override val mimeType: String = "video/x-matroska"
            override val seekable: Boolean = true
            override fun readRange(offset: Long, length: Int): ByteArray {
                reads.incrementAndGet()
                val start = offset.toInt()
                val end = minOf(data.size, start + length)
                return data.copyOfRange(start, end)
            }
            override fun close() {}
        }

        val cached = BoundedChunkCacheSource(backing, chunkSize = 32 * 1024, maxCacheBytes = 64 * 1024)
        val slice1 = cached.readRange(0, 1024)
        val slice2 = cached.readRange(500, 1024)
        assertArrayEquals(data.copyOfRange(0, 1024), slice1)
        assertArrayEquals(data.copyOfRange(500, 1524), slice2)
        assertEquals(1, reads.get())

        val cross = cached.readRange(32 * 1024 - 16, 64)
        assertArrayEquals(data.copyOfRange(32 * 1024 - 16, 32 * 1024 + 48), cross)
        cached.readRange(128 * 1024, 1024)
        cached.readRange(192 * 1024, 1024)
        assertTrue(cached.currentCachedBytes() <= 64 * 1024L)

        cached.close()
        assertEquals(0L, cached.currentCachedBytes())
    }

    @Test
    fun n01PlaintextHttpRefusesCredentialsCrossHostRedirectDropsAuthAndEtagChangeAborts() {
        var refusedCreds = false
        try {
            NasSecurityPolicy.validateServerEndpoint(
                protocol = NasProtocol.WEBDAV,
                baseUrl = "http://192.168.1.10:5005/dav",
                username = "admin",
                password = "secret",
                allowPlaintextNoAuth = true
            )
        } catch (_: IllegalArgumentException) {
            refusedCreds = true
        }
        assertTrue("Plaintext HTTP must refuse credentials", refusedCreds)

        NasSecurityPolicy.validateServerEndpoint(
            protocol = NasProtocol.WEBDAV,
            baseUrl = "http://192.168.1.10:5005/dav",
            username = "",
            password = "",
            allowPlaintextNoAuth = true
        )

        val payload = Random(2027).nextBytes(128 * 1024)
        val currentEtag = AtomicReference("\"v1\"")
        val seenRedirectAuth = AtomicReference<String?>(null)

        val targetHost = MiniMockHttpServer { _, _, headers ->
            seenRedirectAuth.set(headers["authorization"])
            MiniMockHttpServer.MockResp(200, "OK", body = "okay".toByteArray())
        }
        val mockNas = MiniMockHttpServer { method, path, headers ->
            when (path) {
                "/movie.mkv" -> {
                    val range = headers["range"]
                    val baseHeaders = mutableMapOf(
                        "ETag" to currentEtag.get(),
                        "Accept-Ranges" to "bytes",
                        "Content-Type" to "video/x-matroska"
                    )
                    if (method == "HEAD") {
                        baseHeaders["Content-Length"] = payload.size.toString()
                        MiniMockHttpServer.MockResp(200, "OK", baseHeaders)
                    } else if (range != null && range.startsWith("bytes=")) {
                        val parts = range.removePrefix("bytes=").split("-")
                        val start = parts[0].toInt()
                        val end = parts[1].toInt().coerceAtMost(payload.lastIndex)
                        baseHeaders["Content-Range"] = "bytes $start-$end/${payload.size}"
                        MiniMockHttpServer.MockResp(206, "Partial Content", baseHeaders, payload.copyOfRange(start, end + 1))
                    } else {
                        MiniMockHttpServer.MockResp(200, "OK", baseHeaders, payload)
                    }
                }
                "/no-range.mp4" -> {
                    val h = mapOf("Content-Type" to "video/mp4", "Content-Length" to payload.size.toString())
                    if (method == "HEAD") MiniMockHttpServer.MockResp(200, "OK", h)
                    else MiniMockHttpServer.MockResp(200, "OK", h, payload)
                }
                "/redirect" -> MiniMockHttpServer.MockResp(
                    302,
                    "Found",
                    mapOf("Location" to "http://localhost:${targetHost.port}/target")
                )
                else -> MiniMockHttpServer.MockResp(404, "Not Found")
            }
        }

        val proxy = LocalMediaProxy()
        try {
            val base = "http://127.0.0.1:${mockNas.port}"
            val source = WebDavRemoteSource.open(
                fileUrl = "$base/movie.mkv",
                mimeType = "video/x-matroska",
                server = NasServerConfig(
                    id = "s1",
                    name = "Mock",
                    protocol = NasProtocol.WEBDAV,
                    baseUrl = base,
                    allowPlaintextNoAuth = true
                )
            )
            assertTrue(source.seekable)
            assertEquals(payload.size.toLong(), source.length)

            val reg = proxy.registerRemoteStream(
                vaultSessionId = "vault-nas-1",
                source = BoundedChunkCacheSource(source, chunkSize = 32 * 1024, maxCacheBytes = 128 * 1024)
            )
            val conn = (URL(reg.videoUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("X-Stream-Token", reg.token)
                setRequestProperty("Range", "bytes=0-1023")
            }
            assertEquals(206, conn.responseCode)
            assertArrayEquals(payload.copyOfRange(0, 1024), conn.inputStream.use { it.readBytes() })
            conn.disconnect()

            currentEtag.set("\"v2\"")
            var etagAborted = false
            try {
                source.readRange(65536L, 1024)
            } catch (_: IOException) {
                etagAborted = true
            }
            assertTrue("ETag change must abort stitching", etagAborted)

            val noRangeSrc = WebDavRemoteSource.open(
                fileUrl = "$base/no-range.mp4",
                mimeType = "video/mp4",
                server = NasServerConfig(
                    id = "s2",
                    name = "NoRange",
                    protocol = NasProtocol.WEBDAV,
                    baseUrl = base,
                    allowPlaintextNoAuth = true
                )
            )
            assertFalse(noRangeSrc.seekable)
            noRangeSrc.close()

            val redirOk = WebDavHttpClient.probeNoCredentialLeakOnRedirect(
                url = "$base/redirect",
                authHeader = "Basic dXNlcjpwYXNz"
            )
            assertTrue(redirOk)
            assertEquals(null, seenRedirectAuth.get())
        } finally {
            proxy.close()
            mockNas.close()
            targetHost.close()
        }
    }

    @Test
    fun webDavListDirectoryExecutesRealPropfindWithChunkedResponseAndRedirects() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/clip.mkv</d:href><d:propstat><d:prop><d:displayname>clip.mkv</d:displayname><d:getcontentlength>4096</d:getcontentlength></d:prop></d:propstat></d:response>
              <d:response><d:href>/dav/clip.srt</d:href><d:propstat><d:prop><d:displayname>clip.srt</d:displayname><d:getcontentlength>128</d:getcontentlength></d:prop></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val chunked = ByteArray(0).let {
            val part1 = xml.copyOfRange(0, xml.size / 2)
            val part2 = xml.copyOfRange(xml.size / 2, xml.size)
            val buf = java.io.ByteArrayOutputStream()
            buf.write("${part1.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            buf.write(part1)
            buf.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
            buf.write("${part2.size.toString(16)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            buf.write(part2)
            buf.write("\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            buf.toByteArray()
        }

        val server = MiniMockHttpServer { method, path, headers ->
            assertEquals("PROPFIND", method)
            assertEquals("1", headers["depth"])
            if (path == "/old") {
                MiniMockHttpServer.MockResp(301, "Moved Permanently", mapOf("Location" to "/dav/"))
            } else {
                MiniMockHttpServer.MockResp(
                    207,
                    "Multi-Status",
                    mapOf("Content-Type" to "application/xml", "Transfer-Encoding" to "chunked"),
                    chunked
                )
            }
        }
        try {
            val cfg = NasServerConfig(
                id = "s-propfind",
                name = "Chunked DAV",
                protocol = NasProtocol.WEBDAV,
                baseUrl = "http://127.0.0.1:${server.port}/old",
                allowPlaintextNoAuth = true
            )
            val entries = WebDavHttpClient.listDirectory(cfg)
            assertEquals(1, entries.size)
            assertEquals("clip.mkv", entries[0].name)
            assertEquals(1, entries[0].pairedSubtitles.size)
            assertEquals("clip.srt", entries[0].pairedSubtitles[0].name)
        } finally {
            server.close()
        }
    }

    @Test
    fun untrustedCertificateExceptionUnwrapsFromTlsHandshakeCauseChain() {
        val inner = UntrustedCertificateException("aabbccdd", "Self-signed LAN cert")
        val wrapped = javax.net.ssl.SSLHandshakeException("Handshake failed").apply {
            initCause(inner)
        }
        val found = UntrustedCertificateException.findInCauseChain(wrapped)
        assertEquals("aabbccdd", found?.certSha256Hex)
        assertEquals(null, UntrustedCertificateException.findInCauseChain(IOException("other")))
    }
}
