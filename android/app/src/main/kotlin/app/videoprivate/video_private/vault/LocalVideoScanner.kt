package app.videoprivate.video_private.vault

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class ScannedMediaKind {
    SINGLE_FILE,
    M3U8_BUNDLE
}

data class ScannedLocalMedia(
    val path: String,
    val displayName: String,
    val folderLabel: String,
    val ext: String,
    val mime: String,
    val kind: ScannedMediaKind,
    val sizeBytes: Long,
    val durationMs: Long,
    val segmentCount: Int,
    val isBrowserDownload: Boolean,
    val lastModifiedMs: Long
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "path" to path,
        "name" to displayName,
        "folder" to folderLabel,
        "ext" to ext,
        "mime" to mime,
        "kind" to kind.name.lowercase(),
        "size" to sizeBytes,
        "durationMs" to durationMs,
        "segmentCount" to segmentCount,
        "isBrowserDownload" to isBrowserDownload,
        "lastModifiedMs" to lastModifiedMs
    )
}

data class M3u8Segment(
    val file: File,
    val durationMs: Long,
    val sequenceNumber: Long,
    val keyFile: File?,
    val explicitIv: ByteArray?
)

data class ParsedLocalM3u8(
    val playlistFile: File,
    val displayName: String,
    val segments: List<M3u8Segment>,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val keyFiles: Set<File>,
    val hasAes128Key: Boolean
)

object M3u8Parser {
    private val GENERIC_STEMS = setOf(
        "index", "playlist", "video", "stream", "main", "master", "m3u8", "local", "play"
    )

    fun parseLocalPlaylist(playlistFile: File): ParsedLocalM3u8? {
        if (!playlistFile.isFile || playlistFile.length() <= 0L || playlistFile.length() > 4L * 1024L * 1024L) {
            return null
        }
        val lines = runCatching {
            playlistFile.readLines(StandardCharsets.UTF_8)
        }.getOrNull() ?: return null
        val firstNonEmpty = lines.firstOrNull { it.trim().isNotEmpty() }?.trim() ?: return null
        if (!firstNonEmpty.startsWith("#EXTM3U")) return null

        val parentDir = playlistFile.parentFile ?: return null
        var mediaSequence = 0L
        var pendingDurationMs = 0L
        var currentKeyFile: File? = null
        var currentIv: ByteArray? = null
        var hasAes128 = false
        val keyFiles = linkedSetOf<File>()
        val segments = mutableListOf<M3u8Segment>()
        var totalSize = 0L
        var totalDuration = 0L

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.substringAfter(':'))
                    val method = attrs["METHOD"]?.uppercase()
                    if (method == "NONE") {
                        currentKeyFile = null
                        currentIv = null
                    } else if (method == "AES-128") {
                        val keyUri = attrs["URI"]
                        val resolvedKey = keyUri?.let { resolveLocalFile(parentDir, it) }
                        if (resolvedKey == null || !resolvedKey.isFile || resolvedKey.length() != 16L) {
                            return null
                        }
                        currentKeyFile = resolvedKey
                        currentIv = attrs["IV"]?.let { parseHexIv(it) }
                        keyFiles.add(resolvedKey)
                        hasAes128 = true
                    } else {
                        // Unsupported key method (e.g. SAMPLE-AES)
                        return null
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    val secStr = line.substringAfter(':').substringBefore(',').trim()
                    val sec = secStr.toDoubleOrNull() ?: 0.0
                    pendingDurationMs = (sec * 1000.0).toLong().coerceAtLeast(0L)
                }
                line.startsWith("#") -> {
                    // Other HLS tags ignored.
                }
                else -> {
                    if (line.startsWith("http://", ignoreCase = true) ||
                        line.startsWith("https://", ignoreCase = true)
                    ) {
                        // Remote stream playlist, not a self-contained local cache.
                        return null
                    }
                    val segFile = resolveLocalFile(parentDir, line)
                    if (segFile != null && segFile.isFile && segFile.length() > 0L) {
                        val seq = mediaSequence + segments.size.toLong()
                        segments.add(
                            M3u8Segment(
                                file = segFile,
                                durationMs = pendingDurationMs,
                                sequenceNumber = seq,
                                keyFile = currentKeyFile,
                                explicitIv = currentIv
                            )
                        )
                        totalSize += segFile.length()
                        totalDuration += pendingDurationMs
                    }
                    pendingDurationMs = 0L
                }
            }
        }
        if (segments.isEmpty()) return null

        val stem = playlistFile.nameWithoutExtension.trim()
        val friendlyName = if (stem.isEmpty() ||
            stem.lowercase() in GENERIC_STEMS ||
            stem.all { it.isDigit() }
        ) {
            parentDir.name.ifBlank { stem.ifEmpty { "M3U8视频" } }
        } else {
            stem
        }

        return ParsedLocalM3u8(
            playlistFile = playlistFile,
            displayName = friendlyName,
            segments = segments,
            totalSizeBytes = totalSize,
            totalDurationMs = totalDuration,
            keyFiles = keyFiles,
            hasAes128Key = hasAes128
        )
    }

    private fun resolveLocalFile(baseDir: File, ref: String): File? {
        val cleaned = ref.trim().trim('"')
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("file://", ignoreCase = true)) {
            val f = runCatching { File(URI(cleaned)) }.getOrNull()
                ?: File(cleaned.removePrefix("file://"))
            return if (f.isFile) f else null
        }
        val direct = if (cleaned.startsWith("/")) File(cleaned) else File(baseDir, cleaned)
        if (direct.isFile) return direct
        // Some Android browsers rewrite absolute paths from another mount; try basename in same dir.
        val byName = File(baseDir, File(cleaned).name)
        if (byName.isFile) return byName
        return null
    }

    private fun parseAttributes(raw: String): Map<String, String> {
        val result = HashMap<String, String>()
        var i = 0
        while (i < raw.length) {
            while (i < raw.length && (raw[i] == ',' || raw[i].isWhitespace())) i++
            val eq = raw.indexOf('=', i)
            if (eq < 0) break
            val key = raw.substring(i, eq).trim().uppercase()
            i = eq + 1
            val value = if (i < raw.length && raw[i] == '"') {
                val endQuote = raw.indexOf('"', i + 1)
                if (endQuote < 0) break
                val v = raw.substring(i + 1, endQuote)
                i = endQuote + 1
                v
            } else {
                val comma = raw.indexOf(',', i)
                val end = if (comma < 0) raw.length else comma
                val v = raw.substring(i, end).trim()
                i = end
                v
            }
            result[key] = value
        }
        return result
    }

    private fun parseHexIv(raw: String): ByteArray? {
        val hex = raw.trim().removePrefix("0x").removePrefix("0X")
        if (hex.length != 32) return null
        return runCatching {
            ByteArray(16) { idx -> hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }
}

class M3u8PlaylistInputStream(private val parsed: ParsedLocalM3u8) : InputStream() {
    private var segIndex = 0
    private var currentStream: InputStream? = null
    private val keyCache = HashMap<File, ByteArray>()

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val stream = ensureSegmentStream() ?: return -1
            val n = stream.read(b, off, len)
            if (n >= 0) return n
            closeCurrentStream()
            segIndex++
        }
    }

    private fun ensureSegmentStream(): InputStream? {
        currentStream?.let { return it }
        if (segIndex >= parsed.segments.size) return null
        val seg = parsed.segments[segIndex]
        val next = if (seg.keyFile == null) {
            FileInputStream(seg.file)
        } else {
            val key = keyCache.getOrPut(seg.keyFile) { seg.keyFile.readBytes() }
            val iv = seg.explicitIv ?: ByteBuffer.allocate(16).putLong(0L).putLong(seg.sequenceNumber).array()
            val encrypted = seg.file.readBytes()
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val plain = cipher.doFinal(encrypted)
            ByteArrayInputStream(plain)
        }
        currentStream = next
        return next
    }

    private fun closeCurrentStream() {
        runCatching { currentStream?.close() }
        currentStream = null
    }

    override fun close() {
        closeCurrentStream()
        for (key in keyCache.values) VaultCrypto.wipe(key)
        keyCache.clear()
    }
}

object LocalVideoScanner {
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "rmvb", "rm", "flv", "ts", "m2ts",
        "mov", "webm", "wmv", "asf", "3gp", "m4v", "mpg", "mpeg"
    )
    private val PARTIAL_DOWNLOAD_EXTENSIONS = setOf(
        "crdownload", "part", "tmp", "downloading", "aria2", "bc!", "ut!"
    )
    private val BROWSER_FOLDER_TOKENS = setOf(
        "download", "downloads", "quark", "quarkdownloads", "ucdownloads",
        "ucvideo", "qqbrowser", "browser", "edge", "chrome", "via",
        "alook", "xbrowser", "baidu", "m3u8", "videocache"
    )
    private val SKIP_DIR_NAMES = setOf(
        ".thumbnails", ".trash", ".trashbin", "lost.dir"
    )

    fun scan(rootDir: File, maxDepth: Int = 8): List<ScannedLocalMedia> {
        if (!rootDir.isDirectory) return emptyList()
        val rootCanonical = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.absolutePath)
        val allFiles = mutableListOf<File>()
        collectFiles(rootDir, rootCanonical, 0, maxDepth, allFiles)

        val ownedSegmentPaths = HashSet<String>()
        val results = mutableListOf<ScannedLocalMedia>()

        // Pass 1: discover and aggregate local M3U8 playlists so their .ts segments are hidden.
        for (file in allFiles) {
            val ext = file.extension.lowercase()
            val isM3u8Candidate = ext == "m3u8" || ext == "m3u" ||
                (ext.isEmpty() && isInBrowserFolder(file, rootCanonical) && startsWithExtM3u(file))
            if (!isM3u8Candidate) continue
            val parsed = M3u8Parser.parseLocalPlaylist(file) ?: continue
            for (seg in parsed.segments) {
                ownedSegmentPaths.add(canonicalOf(seg.file))
            }
            for (key in parsed.keyFiles) {
                ownedSegmentPaths.add(canonicalOf(key))
            }
            val folderLabel = relativeFolder(file.parentFile, rootCanonical)
            results.add(
                ScannedLocalMedia(
                    path = canonicalOf(file),
                    displayName = parsed.displayName,
                    folderLabel = folderLabel,
                    ext = "m3u8",
                    mime = "video/mp2t",
                    kind = ScannedMediaKind.M3U8_BUNDLE,
                    sizeBytes = parsed.totalSizeBytes,
                    durationMs = parsed.totalDurationMs,
                    segmentCount = parsed.segments.size,
                    isBrowserDownload = isInBrowserFolder(file, rootCanonical),
                    lastModifiedMs = file.lastModified()
                )
            )
        }

        // Pass 2: collect normal standalone videos (excluding owned M3U8 slices & incomplete downloads).
        for (file in allFiles) {
            val canonical = canonicalOf(file)
            if (canonical in ownedSegmentPaths) continue
            val ext = file.extension.lowercase()
            if (ext in PARTIAL_DOWNLOAD_EXTENSIONS || ext == "m3u8" || ext == "m3u") continue
            if (file.length() <= 0L) continue

            val browserFolder = isInBrowserFolder(file, rootCanonical)
            val resolvedExt = when {
                ext in VIDEO_EXTENSIONS -> ext
                ext.isEmpty() && browserFolder -> sniffVideoExtension(file) ?: continue
                else -> continue
            }

            results.add(
                ScannedLocalMedia(
                    path = canonical,
                    displayName = file.name,
                    folderLabel = relativeFolder(file.parentFile, rootCanonical),
                    ext = resolvedExt,
                    mime = mimeForExt(resolvedExt),
                    kind = ScannedMediaKind.SINGLE_FILE,
                    sizeBytes = file.length(),
                    durationMs = 0L,
                    segmentCount = 1,
                    isBrowserDownload = browserFolder,
                    lastModifiedMs = file.lastModified()
                )
            )
        }

        results.sortByDescending { it.lastModifiedMs }
        return results
    }

    private fun collectFiles(
        dir: File,
        rootCanonical: String,
        depth: Int,
        maxDepth: Int,
        out: MutableList<File>
    ) {
        if (depth > maxDepth) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                val lower = name.lowercase()
                if (lower in SKIP_DIR_NAMES) continue
                // Skip Android/data and Android/obb (inaccessible app sandboxes).
                val rel = relativeFolder(child, rootCanonical).lowercase()
                if (rel == "android/data" || rel == "android/obb") continue
                collectFiles(child, rootCanonical, depth + 1, maxDepth, out)
            } else if (child.isFile) {
                out.add(child)
            }
        }
    }

    private fun isInBrowserFolder(file: File, rootCanonical: String): Boolean {
        val rel = relativeFolder(file.parentFile, rootCanonical).lowercase()
        if (rel.isEmpty()) return false
        return rel.split('/').any { seg ->
            seg in BROWSER_FOLDER_TOKENS ||
                seg.contains("download") ||
                seg.contains("quark") ||
                seg.contains("browser") ||
                seg.contains("m3u8")
        }
    }

    private fun relativeFolder(dir: File?, rootCanonical: String): String {
        if (dir == null) return ""
        val path = canonicalOf(dir).replace('\\', '/')
        val root = rootCanonical.replace('\\', '/').trimEnd('/')
        return if (path.startsWith("$root/")) path.removePrefix("$root/") else ""
    }

    private fun canonicalOf(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun startsWithExtM3u(file: File): Boolean {
        if (file.length() < 7L || file.length() > 4L * 1024L * 1024L) return false
        return runCatching {
            val header = ByteArray(7)
            RandomAccessFile(file, "r").use { it.readFully(header) }
            String(header, StandardCharsets.US_ASCII) == "#EXTM3U"
        }.getOrDefault(false)
    }

    private fun sniffVideoExtension(file: File): String? {
        if (file.length() < 12L) return null
        return runCatching {
            val buf = ByteArray(minOf(file.length(), 256L).toInt())
            RandomAccessFile(file, "r").use { it.readFully(buf) }
            when {
                buf.size >= 8 && buf[4] == 'f'.code.toByte() && buf[5] == 't'.code.toByte() &&
                    buf[6] == 'y'.code.toByte() && buf[7] == 'p'.code.toByte() -> "mp4"
                buf.size >= 4 && buf[0] == 0x1A.toByte() && buf[1] == 0x45.toByte() &&
                    buf[2] == 0xDF.toByte() && buf[3] == 0xA3.toByte() -> "mkv"
                buf.size >= 3 && buf[0] == 'F'.code.toByte() && buf[1] == 'L'.code.toByte() &&
                    buf[2] == 'V'.code.toByte() -> "flv"
                buf.size >= 189 && buf[0] == 0x47.toByte() && buf[188] == 0x47.toByte() -> "ts"
                else -> null
            }
        }.getOrNull()
    }

    fun mimeForExt(ext: String): String = when (ext.lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "ts", "m2ts" -> "video/mp2t"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        "wmv", "asf" -> "video/x-ms-wmv"
        "3gp" -> "video/3gpp"
        else -> "application/octet-stream"
    }
}

object LocalFileSourceAccessor {
    const val SCHEME_FILE = "file://"
    const val SCHEME_M3U8 = "m3u8://"

    fun inspect(uri: String): SourceFileProbe? {
        return when {
            uri.startsWith(SCHEME_FILE) -> {
                val file = File(uri.removePrefix(SCHEME_FILE))
                if (!file.isFile) return null
                SourceFileProbe(
                    uri = uri,
                    exists = true,
                    size = file.length(),
                    supportsDirectDelete = file.canWrite() || (file.parentFile?.canWrite() == true),
                    isMediaStoreUri = false
                )
            }
            uri.startsWith(SCHEME_M3U8) -> {
                val playlist = File(uri.removePrefix(SCHEME_M3U8))
                val parsed = M3u8Parser.parseLocalPlaylist(playlist) ?: return null
                SourceFileProbe(
                    uri = uri,
                    exists = true,
                    // For AES-128 segments PKCS5 unpadded plaintext size can be <= encrypted size;
                    // let full stream SHA-256 verification validate exact plaintext length!
                    size = if (parsed.hasAes128Key) null else parsed.totalSizeBytes,
                    supportsDirectDelete = playlist.canWrite() || (playlist.parentFile?.canWrite() == true),
                    isMediaStoreUri = false
                )
            }
            else -> null
        }
    }

    fun openInputStream(uri: String): InputStream? {
        return when {
            uri.startsWith(SCHEME_FILE) -> {
                val file = File(uri.removePrefix(SCHEME_FILE))
                if (file.isFile) FileInputStream(file) else null
            }
            uri.startsWith(SCHEME_M3U8) -> {
                val playlist = File(uri.removePrefix(SCHEME_M3U8))
                val parsed = M3u8Parser.parseLocalPlaylist(playlist) ?: return null
                M3u8PlaylistInputStream(parsed)
            }
            else -> null
        }
    }

    fun executePermanentDelete(
        uri: String,
        onDeletedPath: ((String) -> Unit)? = null
    ): NativeDeleteExecution {
        return when {
            uri.startsWith(SCHEME_FILE) -> {
                val file = File(uri.removePrefix(SCHEME_FILE))
                if (!file.exists()) return NativeDeleteExecution.EXECUTED
                val ok = runCatching { file.delete() }.getOrDefault(false)
                if (ok) {
                    onDeletedPath?.invoke(file.absolutePath)
                    NativeDeleteExecution.EXECUTED
                } else {
                    NativeDeleteExecution.FAILED
                }
            }
            uri.startsWith(SCHEME_M3U8) -> {
                val playlist = File(uri.removePrefix(SCHEME_M3U8))
                val ok = deleteLocalM3u8Bundle(playlist, onDeletedPath)
                if (ok) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.FAILED
            }
            else -> NativeDeleteExecution.NOT_SUPPORTED
        }
    }

    fun deleteLocalM3u8Bundle(
        playlistFile: File,
        onDeletedPath: ((String) -> Unit)? = null
    ): Boolean {
        val parsed = M3u8Parser.parseLocalPlaylist(playlistFile)
        val parentDir = playlistFile.parentFile
        var allOk = true
        if (parsed != null) {
            for (seg in parsed.segments) {
                if (seg.file.exists()) {
                    val ok = runCatching { seg.file.delete() }.getOrDefault(false)
                    if (ok) onDeletedPath?.invoke(seg.file.absolutePath) else allOk = false
                }
            }
            for (key in parsed.keyFiles) {
                if (key.exists() && key.parentFile?.canonicalPath == parentDir?.canonicalPath) {
                    val ok = runCatching { key.delete() }.getOrDefault(false)
                    if (ok) onDeletedPath?.invoke(key.absolutePath) else allOk = false
                }
            }
        }
        if (playlistFile.exists()) {
            val ok = runCatching { playlistFile.delete() }.getOrDefault(false)
            if (ok) onDeletedPath?.invoke(playlistFile.absolutePath) else allOk = false
        }
        // Clean dedicated segment subfolder if now completely empty (never delete top Download/root!).
        if (parentDir != null &&
            parentDir.isDirectory &&
            parentDir.listFiles()?.isEmpty() == true &&
            parentDir.name.lowercase() !in setOf("download", "downloads", "movies", "dcim", "camera", "0")
        ) {
            runCatching { parentDir.delete() }
        }
        return allOk
    }

    fun queryExists(uri: String): SourceExistence {
        val file = when {
            uri.startsWith(SCHEME_FILE) -> File(uri.removePrefix(SCHEME_FILE))
            uri.startsWith(SCHEME_M3U8) -> File(uri.removePrefix(SCHEME_M3U8))
            else -> return SourceExistence.UNKNOWN
        }
        return if (file.exists()) SourceExistence.EXISTS else SourceExistence.GONE
    }
}
