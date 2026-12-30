package app.videoprivate.video_private.vault

import app.videoprivate.video_private.nas.NasSubtitleRef
import app.videoprivate.video_private.nas.RemoteRandomAccessSource
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class ProxyStreamRegistration(
    val streamId: String,
    val videoUrl: String,
    val token: String,
    val mimeType: String,
    val plaintextSize: Long,
    val subtitleUrls: List<String>,
    val subtitleEntries: List<VprivSubtitleEntry>
)

class LocalMediaProxy : Closeable {
    private class StreamEntry(
        val streamId: String,
        val vaultSessionId: String,
        val tokenUtf8: ByteArray,
        val file: File?,
        val vmkCopy: ByteArray?,
        val metadata: VprivMetadata?,
        val remoteSource: RemoteRandomAccessSource?,
        val remoteSubtitleFetcher: ((Int) -> ByteArray)?,
        val remoteSubtitleRefs: List<NasSubtitleRef>,
        val mimeType: String,
        val plaintextSize: Long,
        val seekable: Boolean
    ) {
        val revoked = AtomicBoolean(false)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

        fun revoke() {
            if (!revoked.compareAndSet(false, true)) return
            VaultCrypto.wipe(vmkCopy, tokenUtf8)
            runCatching { remoteSource?.close() }
            for (socket in activeSockets) {
                runCatching { socket.close() }
            }
            activeSockets.clear()
        }
    }

    private val closed = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<String, StreamEntry>()
    private val serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val workerPool = Executors.newCachedThreadPool { r ->
        Thread(r, "vp-proxy-conn").apply { isDaemon = true }
    }
    private val acceptThread = Thread({ acceptLoop() }, "vp-proxy-accept").apply {
        isDaemon = true
        start()
    }

    val port: Int get() = serverSocket.localPort

    fun registerVprivStream(
        vaultSessionId: String,
        file: File,
        vmk: ByteArray
    ): ProxyStreamRegistration {
        check(!closed.get()) { "LocalMediaProxy is closed" }
        val meta: VprivMetadata
        val size: Long
        VprivReader.open(file, vmk).use { reader ->
            meta = reader.metadata
            size = reader.plaintextSize
        }
        val streamId = UUID.randomUUID().toString()
        val tokenHex = VprivFormat.toHex(VaultCrypto.randomBytes(32))
        val entry = StreamEntry(
            streamId = streamId,
            vaultSessionId = vaultSessionId,
            tokenUtf8 = tokenHex.toByteArray(StandardCharsets.US_ASCII),
            file = file,
            vmkCopy = vmk.copyOf(),
            metadata = meta,
            remoteSource = null,
            remoteSubtitleFetcher = null,
            remoteSubtitleRefs = emptyList(),
            mimeType = meta.mime.ifBlank { "application/octet-stream" },
            plaintextSize = size,
            seekable = true
        )
        streams[streamId] = entry
        val baseUrl = "http://127.0.0.1:$port/stream/$streamId"
        val subUrls = meta.subtitles.indices.map { idx -> "$baseUrl/sub/$idx" }
        return ProxyStreamRegistration(
            streamId = streamId,
            videoUrl = baseUrl,
            token = tokenHex,
            mimeType = entry.mimeType,
            plaintextSize = size,
            subtitleUrls = subUrls,
            subtitleEntries = meta.subtitles
        )
    }

    fun registerRemoteStream(
        vaultSessionId: String,
        source: RemoteRandomAccessSource,
        subtitles: List<NasSubtitleRef> = emptyList(),
        subtitleFetcher: ((Int) -> ByteArray)? = null
    ): ProxyStreamRegistration {
        check(!closed.get()) { "LocalMediaProxy is closed" }
        val streamId = UUID.randomUUID().toString()
        val tokenHex = VprivFormat.toHex(VaultCrypto.randomBytes(32))
        val entry = StreamEntry(
            streamId = streamId,
            vaultSessionId = vaultSessionId,
            tokenUtf8 = tokenHex.toByteArray(StandardCharsets.US_ASCII),
            file = null,
            vmkCopy = null,
            metadata = null,
            remoteSource = source,
            remoteSubtitleFetcher = subtitleFetcher,
            remoteSubtitleRefs = subtitles,
            mimeType = source.mimeType.ifBlank { "application/octet-stream" },
            plaintextSize = source.length,
            seekable = source.seekable
        )
        streams[streamId] = entry
        val baseUrl = "http://127.0.0.1:$port/stream/$streamId"
        val subUrls = subtitles.indices.map { idx -> "$baseUrl/sub/$idx" }
        val subEntries = subtitles.map {
            VprivSubtitleEntry(it.name, it.format, 0, 0, null)
        }
        return ProxyStreamRegistration(
            streamId = streamId,
            videoUrl = baseUrl,
            token = tokenHex,
            mimeType = entry.mimeType,
            plaintextSize = source.length,
            subtitleUrls = subUrls,
            subtitleEntries = subEntries
        )
    }

    fun revokeStream(streamId: String) {
        streams.remove(streamId)?.revoke()
    }

    fun revokeVaultSession(vaultSessionId: String) {
        val toRemove = streams.values.filter { it.vaultSessionId == vaultSessionId }
        for (entry in toRemove) {
            streams.remove(entry.streamId)?.revoke()
        }
    }

    fun revokeAll() {
        val all = streams.values.toList()
        streams.clear()
        for (entry in all) entry.revoke()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        revokeAll()
        runCatching { serverSocket.close() }
        workerPool.shutdownNow()
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            workerPool.execute { handleConnection(socket) }
        }
    }

    private fun handleConnection(socket: Socket) {
        var boundEntry: StreamEntry? = null
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val req = parseRequest(input) ?: run {
                writeEmptyResponse(output, 400, "Bad Request")
                return
            }
            if (req.method != "GET" && req.method != "HEAD") {
                writeEmptyResponse(output, 405, "Method Not Allowed")
                return
            }
            val cleanPath = req.path.substringBefore('?')
            if (cleanPath.contains("..") || !cleanPath.startsWith("/stream/")) {
                writeEmptyResponse(output, 404, "Not Found")
                return
            }
            val segments = cleanPath.removePrefix("/stream/").split('/')
            val streamId = segments.firstOrNull().orEmpty()
            val entry = streams[streamId]
            val suppliedToken = req.headers["x-stream-token"]
            if (entry == null || entry.revoked.get() || suppliedToken == null ||
                !MessageDigest.isEqual(
                    entry.tokenUtf8,
                    suppliedToken.toByteArray(StandardCharsets.US_ASCII)
                )
            ) {
                writeEmptyResponse(output, 403, "Forbidden")
                return
            }
            boundEntry = entry
            entry.activeSockets.add(socket)
            if (entry.revoked.get()) {
                writeEmptyResponse(output, 403, "Forbidden")
                return
            }

            when (segments.size) {
                1 -> serveVideo(req, entry, output)
                3 -> {
                    if (segments[1] != "sub") {
                        writeEmptyResponse(output, 404, "Not Found")
                        return
                    }
                    val subIdx = segments[2].toIntOrNull()
                    val subCount = entry.metadata?.subtitles?.size ?: entry.remoteSubtitleRefs.size
                    if (subIdx == null || subIdx !in 0 until subCount) {
                        writeEmptyResponse(output, 404, "Not Found")
                        return
                    }
                    serveSubtitle(req, entry, subIdx, output)
                }
                else -> writeEmptyResponse(output, 404, "Not Found")
            }
        } catch (_: Exception) {
            // Client disconnected, stream revoked, or malformed input.
        } finally {
            boundEntry?.activeSockets?.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun serveVideo(req: HttpRequest, entry: StreamEntry, out: OutputStream) {
        val total = entry.plaintextSize
        val rangeHeader = if (entry.seekable) req.headers["range"] else null
        val parsedRange = parseRangeHeader(rangeHeader, total)
        when (parsedRange) {
            RangeDecision.Unsatisfiable -> {
                writeHeaders(
                    out,
                    416,
                    "Range Not Satisfiable",
                    mapOf(
                        "Content-Range" to "bytes */$total",
                        "Content-Length" to "0",
                        "Cache-Control" to "no-store",
                        "Connection" to "close"
                    )
                )
                out.flush()
                return
            }
            RangeDecision.Full -> {
                val headers = linkedMapOf(
                    "Content-Type" to entry.mimeType,
                    "Cache-Control" to "no-store",
                    "Connection" to "close"
                )
                if (total > 0L) headers["Content-Length"] = total.toString()
                if (entry.seekable) headers["Accept-Ranges"] = "bytes"
                writeHeaders(out, 200, "OK", headers)
                out.flush()
                if (req.method == "HEAD") return
                streamVideoBytes(entry, 0L, if (total > 0L) total - 1L else Long.MAX_VALUE - 1L, out)
            }
            is RangeDecision.Partial -> {
                val contentLength = parsedRange.endInclusive - parsedRange.start + 1L
                writeHeaders(
                    out,
                    206,
                    "Partial Content",
                    mapOf(
                        "Content-Type" to entry.mimeType,
                        "Content-Range" to "bytes ${parsedRange.start}-${parsedRange.endInclusive}/$total",
                        "Content-Length" to contentLength.toString(),
                        "Accept-Ranges" to "bytes",
                        "Cache-Control" to "no-store",
                        "Connection" to "close"
                    )
                )
                out.flush()
                if (req.method == "HEAD") return
                streamVideoBytes(entry, parsedRange.start, parsedRange.endInclusive, out)
            }
        }
    }

    private fun streamVideoBytes(
        entry: StreamEntry,
        start: Long,
        endInclusive: Long,
        out: OutputStream
    ) {
        val remote = entry.remoteSource
        if (remote != null) {
            var cursor = start
            while (cursor <= endInclusive && !entry.revoked.get()) {
                val want = minOf(256L * 1024L, endInclusive - cursor + 1L).toInt()
                val chunk = remote.readRange(cursor, want)
                if (chunk.isEmpty()) break
                out.write(chunk)
                cursor += chunk.size.toLong()
            }
            out.flush()
            return
        }
        val vmkSnapshot = entry.vmkCopy!!.copyOf()
        try {
            if (entry.revoked.get()) return
            VprivReader.open(entry.file!!, vmkSnapshot).use { reader ->
                val buf = ByteArray(VprivFormat.DEFAULT_CHUNK_SIZE)
                var cursor = start
                while (cursor <= endInclusive && !entry.revoked.get()) {
                    val want = minOf(buf.size.toLong(), endInclusive - cursor + 1L).toInt()
                    val n = reader.readVideoRange(cursor, want, buf, 0)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    cursor += n.toLong()
                }
                out.flush()
            }
        } finally {
            VaultCrypto.wipe(vmkSnapshot)
        }
    }

    private fun serveSubtitle(
        req: HttpRequest,
        entry: StreamEntry,
        subIdx: Int,
        out: OutputStream
    ) {
        val bytes: ByteArray
        val format: String
        if (entry.remoteSubtitleFetcher != null) {
            if (entry.revoked.get()) {
                writeEmptyResponse(out, 403, "Forbidden")
                return
            }
            bytes = entry.remoteSubtitleFetcher.invoke(subIdx)
            format = entry.remoteSubtitleRefs[subIdx].format
        } else {
            val vmkSnapshot = entry.vmkCopy!!.copyOf()
            bytes = try {
                if (entry.revoked.get()) {
                    writeEmptyResponse(out, 403, "Forbidden")
                    return
                }
                VprivReader.open(entry.file!!, vmkSnapshot).use { it.readSubtitle(subIdx) }
            } finally {
                VaultCrypto.wipe(vmkSnapshot)
            }
            format = entry.metadata!!.subtitles[subIdx].format
        }
        val mime = when (format.lowercase()) {
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa" -> "text/x-ssa"
            else -> "text/plain; charset=utf-8"
        }
        writeHeaders(
            out,
            200,
            "OK",
            mapOf(
                "Content-Type" to mime,
                "Content-Length" to bytes.size.toString(),
                "Cache-Control" to "no-store",
                "Connection" to "close"
            )
        )
        if (req.method != "HEAD") out.write(bytes)
        out.flush()
    }

    private sealed class RangeDecision {
        data object Full : RangeDecision()
        data class Partial(val start: Long, val endInclusive: Long) : RangeDecision()
        data object Unsatisfiable : RangeDecision()
    }

    private fun parseRangeHeader(header: String?, total: Long): RangeDecision {
        if (header.isNullOrBlank()) return RangeDecision.Full
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return RangeDecision.Unsatisfiable
        val spec = trimmed.substring(6).trim()
        // Spec §5.6: multi-range requests are not stitched; fall back to 200 full stream.
        if (spec.contains(',')) return RangeDecision.Full
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeDecision.Unsatisfiable
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        if (total <= 0L) return RangeDecision.Unsatisfiable

        return if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return RangeDecision.Unsatisfiable
            if (suffix <= 0L) return RangeDecision.Unsatisfiable
            val start = (total - suffix).coerceAtLeast(0L)
            RangeDecision.Partial(start, total - 1L)
        } else {
            val start = startPart.toLongOrNull() ?: return RangeDecision.Unsatisfiable
            if (start < 0L || start >= total) return RangeDecision.Unsatisfiable
            val end = if (endPart.isEmpty()) {
                total - 1L
            } else {
                val parsedEnd = endPart.toLongOrNull() ?: return RangeDecision.Unsatisfiable
                if (parsedEnd < start) return RangeDecision.Unsatisfiable
                parsedEnd.coerceAtMost(total - 1L)
            }
            RangeDecision.Partial(start, end)
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>
    )

    private fun parseRequest(input: InputStream): HttpRequest? {
        val requestLine = readAsciiLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].trim().uppercase()
        val path = parts[1].trim()
        val headers = HashMap<String, String>()
        var count = 0
        while (count < 64) {
            val line = readAsciiLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
            count++
        }
        return HttpRequest(method, path, headers)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 4096) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun writeHeaders(
        out: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String>
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
    }

    private fun writeEmptyResponse(out: OutputStream, code: Int, reason: String) {
        writeHeaders(
            out,
            code,
            reason,
            mapOf(
                "Content-Length" to "0",
                "Cache-Control" to "no-store",
                "Connection" to "close"
            )
        )
        out.flush()
    }
}
