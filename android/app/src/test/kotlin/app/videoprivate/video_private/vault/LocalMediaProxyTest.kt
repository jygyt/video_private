package app.videoprivate.video_private.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class LocalMediaProxyTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val vmk = ByteArray(32) { (it * 13 + 7).toByte() }

    @Test
    fun p03HandlesHeadGetRangesInvalidTokensSubtitlesAndRevocation() {
        val video = Random(2026).nextBytes(65536 * 2 + 300)
        val sub0 = "1\n00:00:01,000 --> 00:00:04,000\nPrivate Subtitle\n".toByteArray()
        val file = File(tempFolder.root, "stream.vpriv")
        VprivWriter.writeToFile(
            targetFile = file,
            vmk = vmk,
            videoStream = ByteArrayInputStream(video),
            metadata = VprivWriteMeta("clip.mkv", "mkv", "video/x-matroska", 10_000L, 1920, 1080, null),
            subtitles = listOf(VprivSubtitleInput("chs.srt", "srt", "zh", sub0))
        )

        val proxy = LocalMediaProxy()
        try {
            val reg = proxy.registerVprivStream(
                vaultSessionId = "vault-sess-1",
                file = file,
                vmk = vmk
            )
            assertTrue(reg.videoUrl.startsWith("http://127.0.0.1:"))
            assertEquals(1, reg.subtitleUrls.size)

            // 1. Missing or wrong token returns 403 with zero media bytes.
            val noToken = request("GET", reg.videoUrl, token = null)
            assertEquals(403, noToken.code)
            assertEquals(0, noToken.body.size)

            val wrongToken = request("GET", reg.videoUrl, token = "0".repeat(64))
            assertEquals(403, wrongToken.code)
            assertEquals(0, wrongToken.body.size)

            // 2. HEAD returns length, Accept-Ranges, Cache-Control: no-store, no body.
            val head = request("HEAD", reg.videoUrl, token = reg.token)
            assertEquals(200, head.code)
            assertEquals("bytes", head.headers["accept-ranges"])
            assertEquals("no-store", head.headers["cache-control"])
            assertEquals(video.size.toString(), head.headers["content-length"])
            assertEquals(0, head.body.size)

            // 3. Full GET returns 200 and byte-exact video.
            val full = request("GET", reg.videoUrl, token = reg.token)
            assertEquals(200, full.code)
            assertArrayEquals(video, full.body)

            // 4. Single Range across chunk boundary -> 206 Partial Content.
            val cross = request("GET", reg.videoUrl, token = reg.token, range = "bytes=65500-65600")
            assertEquals(206, cross.code)
            assertEquals("bytes 65500-65600/${video.size}", cross.headers["content-range"])
            assertEquals("101", cross.headers["content-length"])
            assertArrayEquals(video.copyOfRange(65500, 65601), cross.body)

            // 5. Open-ended range & suffix range.
            val openEnd = request("GET", reg.videoUrl, token = reg.token, range = "bytes=${video.size - 80}-")
            assertEquals(206, openEnd.code)
            assertEquals("bytes ${video.size - 80}-${video.size - 1}/${video.size}", openEnd.headers["content-range"])
            assertArrayEquals(video.copyOfRange(video.size - 80, video.size), openEnd.body)

            val suffix = request("GET", reg.videoUrl, token = reg.token, range = "bytes=-50")
            assertEquals(206, suffix.code)
            assertEquals("bytes ${video.size - 50}-${video.size - 1}/${video.size}", suffix.headers["content-range"])
            assertArrayEquals(video.copyOfRange(video.size - 50, video.size), suffix.body)

            // 6. Unsatisfiable range -> 416 with Content-Range: bytes */total.
            val oob = request("GET", reg.videoUrl, token = reg.token, range = "bytes=${video.size}-")
            assertEquals(416, oob.code)
            assertEquals("bytes */${video.size}", oob.headers["content-range"])

            val inverted = request("GET", reg.videoUrl, token = reg.token, range = "bytes=500-100")
            assertEquals(416, inverted.code)

            // 7. Multi-range ignores Range and returns 200 full stream.
            val multi = request("GET", reg.videoUrl, token = reg.token, range = "bytes=0-10, 20-30")
            assertEquals(200, multi.code)
            assertArrayEquals(video, multi.body)

            // 8. Authenticated subtitle endpoint + unauthorized / out-of-range checks.
            val subOk = request("GET", reg.subtitleUrls[0], token = reg.token)
            assertEquals(200, subOk.code)
            assertArrayEquals(sub0, subOk.body)

            val subUnauth = request("GET", reg.subtitleUrls[0], token = "bad")
            assertEquals(403, subUnauth.code)
            assertEquals(0, subUnauth.body.size)

            val subOob = request("GET", "${reg.videoUrl}/sub/99", token = reg.token)
            assertEquals(404, subOob.code)

            // 9. Path traversal rejected.
            val traversal = request("GET", "${reg.videoUrl}/../secret", token = reg.token)
            assertTrue(traversal.code == 403 || traversal.code == 404)

            // 10. Revoking vault session immediately rejects further requests with 403.
            proxy.revokeVaultSession("vault-sess-1")
            val afterLock = request("GET", reg.videoUrl, token = reg.token)
            assertEquals(403, afterLock.code)
            assertEquals(0, afterLock.body.size)
        } finally {
            proxy.close()
        }
    }

    private data class HttpResp(
        val code: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun request(
        method: String,
        urlStr: String,
        token: String?,
        range: String? = null
    ): HttpResp {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = false
            if (token != null) setRequestProperty("X-Stream-Token", token)
            if (range != null) setRequestProperty("Range", range)
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            val headers = mutableMapOf<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k != null && v != null && v.isNotEmpty()) {
                    headers[k.lowercase()] = v.first()
                }
            }
            return HttpResp(code, headers, body)
        } finally {
            conn.disconnect()
        }
    }
}
