package app.videoprivate.video_private.vault

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException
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
    val hasAes128Key: Boolean,
    val ownedDirs: Set<String> = emptySet(),
    val segmentCountOverride: Int = segments.size
) {
    val effectiveSegmentCount: Int get() = if (segmentCountOverride > 0) segmentCountOverride else segments.size
}

object M3u8Parser {
    private val GENERIC_STEMS = setOf(
        "index", "playlist", "video", "stream", "main", "master", "m3u8", "local", "play"
    )

    fun parseLocalPlaylist(
        playlistFile: File,
        cancelled: () -> Boolean = { false },
        fastScan: Boolean = false
    ): ParsedLocalM3u8? {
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
        val rawSegRefs = mutableListOf<Triple<String, Long, Long>>() // ref, durationMs, seq
        val keyBySeq = mutableMapOf<Long, Pair<File?, ByteArray?>>()
        var totalDuration = 0L

        for (rawLine in lines) {
            if (cancelled()) throw CancellationException()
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
                    val seq = mediaSequence + rawSegRefs.size.toLong()
                    rawSegRefs.add(Triple(line, pendingDurationMs, seq))
                    if (currentKeyFile != null) keyBySeq[seq] = currentKeyFile to currentIv
                    totalDuration += pendingDurationMs
                    pendingDurationMs = 0L
                }
            }
        }
        if (rawSegRefs.isEmpty()) return null

        val stem = playlistFile.nameWithoutExtension.trim()
        val friendlyName = if (stem.isEmpty() ||
            stem.lowercase() in GENERIC_STEMS ||
            stem.all { it.isDigit() }
        ) {
            parentDir.name.ifBlank { stem.ifEmpty { "M3U8视频" } }
        } else {
            stem
        }

        // Fast-scan mode for playlists with > 24 segments: avoids 500-1000+ FUSE stat() calls per video!
        // Samples up to 5 evenly-spaced segments to confirm local presence & estimate size;
        // exact full-segment validation always runs during import (fastScan = false).
        if (fastScan && rawSegRefs.size > 24) {
            val sampleIndices = linkedSetOf(
                0,
                rawSegRefs.size / 4,
                rawSegRefs.size / 2,
                (rawSegRefs.size * 3) / 4,
                rawSegRefs.lastIndex
            )
            var sampledBytes = 0L
            var sampledValid = 0
            val ownedDirs = linkedSetOf<String>()
            val sampledSegs = mutableListOf<M3u8Segment>()
            for (idx in sampleIndices) {
                if (cancelled()) throw CancellationException()
                val (ref, dur, seq) = rawSegRefs[idx]
                val segFile = resolveLocalFile(parentDir, ref) ?: continue
                val len = segFile.length()
                if (len <= 0L) continue
                sampledBytes += len
                sampledValid++
                segFile.parentFile?.path?.takeIf { it != parentDir.path }?.let { ownedDirs.add(it) }
                val kp = keyBySeq[seq]
                sampledSegs.add(M3u8Segment(segFile, dur, seq, kp?.first, kp?.second))
            }
            if (sampledValid == 0) return null
            val estimatedTotal = (sampledBytes / sampledValid.toLong()) * rawSegRefs.size.toLong()
            return ParsedLocalM3u8(
                playlistFile = playlistFile,
                displayName = friendlyName,
                segments = sampledSegs,
                totalSizeBytes = estimatedTotal,
                totalDurationMs = totalDuration,
                keyFiles = keyFiles,
                hasAes128Key = hasAes128,
                ownedDirs = ownedDirs,
                segmentCountOverride = rawSegRefs.size
            )
        }

        val segments = mutableListOf<M3u8Segment>()
        val ownedDirs = linkedSetOf<String>()
        var totalSize = 0L
        for ((ref, dur, seq) in rawSegRefs) {
            if (cancelled()) throw CancellationException()
            val segFile = resolveLocalFile(parentDir, ref)
            if (segFile != null && segFile.isFile && segFile.length() > 0L) {
                val kp = keyBySeq[seq]
                segments.add(
                    M3u8Segment(
                        file = segFile,
                        durationMs = dur,
                        sequenceNumber = seq,
                        keyFile = kp?.first,
                        explicitIv = kp?.second
                    )
                )
                totalSize += segFile.length()
                segFile.parentFile?.path?.takeIf { it != parentDir.path }?.let { ownedDirs.add(it) }
            }
        }
        if (segments.isEmpty()) return null

        return ParsedLocalM3u8(
            playlistFile = playlistFile,
            displayName = friendlyName,
            segments = segments,
            totalSizeBytes = totalSize,
            totalDurationMs = totalDuration,
            keyFiles = keyFiles,
            hasAes128Key = hasAes128,
            ownedDirs = ownedDirs,
            segmentCountOverride = segments.size
        )
    }

    private fun resolveLocalFile(baseDir: File, ref: String): File? {
        val cleaned = ref.trim().trim('"')
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("file://", ignoreCase = true)) {
            val f = runCatching { File(URI(cleaned)) }.getOrNull()
                ?: File(cleaned.removePrefix("file://"))
            if (f.isFile) return f
            val siblingDir = f.parentFile?.name
            if (!siblingDir.isNullOrEmpty()) {
                val nested = File(File(baseDir, siblingDir), f.name)
                if (nested.isFile) return nested
            }
            val byName = File(baseDir, f.name)
            return if (byName.isFile) byName else null
        }
        val direct = if (cleaned.startsWith("/")) File(cleaned) else File(baseDir, cleaned)
        if (direct.isFile) return direct
        // Some Android browsers rewrite absolute paths from another mount; try parent-subdir/name or basename.
        val parsed = File(cleaned)
        val parsedParent = parsed.parentFile?.name
        if (!parsedParent.isNullOrEmpty()) {
            val nested = File(File(baseDir, parsedParent), parsed.name)
            if (nested.isFile) return nested
        }
        val byName = File(baseDir, parsed.name)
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
    private var closed = false
    private var currentStream: InputStream? = null
    private val keyCache = HashMap<File, ByteArray>()

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else single[0].toInt() and 0xFF
    }

    @Synchronized
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Playlist stream closed")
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
            val key = keyCache.getOrPut(seg.keyFile) {
                DataInputStream(FileInputStream(seg.keyFile)).use { input ->
                    val bytes = ByteArray(16)
                    input.readFully(bytes)
                    if (input.read() != -1) throw IOException("Invalid segment key length")
                    bytes
                }
            }
            val iv = seg.explicitIv ?: ByteBuffer.allocate(16).putLong(0L).putLong(seg.sequenceNumber).array()
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            DecryptingSegmentStream(FileInputStream(seg.file), cipher)
        }
        currentStream = next
        return next
    }

    private fun closeCurrentStream() {
        runCatching { currentStream?.close() }
        currentStream = null
    }

    @Synchronized
    override fun close() {
        closed = true
        closeCurrentStream()
        for (key in keyCache.values) VaultCrypto.wipe(key)
        keyCache.clear()
    }
}

/** Bounded input and output buffers. Propagate final-block errors to the importer. */
private class DecryptingSegmentStream(
    private val input: FileInputStream,
    private val cipher: Cipher
) : InputStream() {
    private val encrypted = ByteArray(64 * 1024)
    private val plain = ByteArray(cipher.getOutputSize(encrypted.size) + cipher.blockSize)
    private var position = 0
    private var availableBytes = 0
    private var finished = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (position == availableBytes) {
            if (finished) return -1
            val n = input.read(encrypted)
            position = 0
            availableBytes = try {
                if (n == -1) {
                    finished = true
                    cipher.doFinal(plain, 0)
                } else {
                    cipher.update(encrypted, 0, n, plain, 0)
                }
            } catch (e: java.security.GeneralSecurityException) {
                throw IOException("Invalid encrypted segment", e)
            }
        }
        val take = minOf(len, availableBytes - position)
        plain.copyInto(b, off, position, position + take)
        position += take
        return take
    }

    override fun close() {
        finished = true
        availableBytes = 0
        position = 0
        VaultCrypto.wipe(plain)
        input.close()
    }
}

object LocalVideoScanner {
    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "rmvb", "rm", "flv", "ts", "m2ts",
        "mov", "webm", "wmv", "asf", "3gp", "m4v", "mpg", "mpeg"
    )
    private val BROWSER_FOLDER_TOKENS = setOf(
        "download", "downloads", "quark", "quarkdownloads", "ucdownloads",
        "ucvideo", "qqbrowser", "browser", "edge", "chrome", "via",
        "alook", "xbrowser", "baidu", "m3u8", "videocache"
    )
    private val SKIP_DIR_NAMES = setOf(
        ".thumbnails", ".trash", ".trashbin", "lost.dir",
        "fonts", "log", "logs", "huaweiwallet", "googleinstaller",
        "backup", "backups", "cache", "caches", "thumbnails",
        "avatar", "emoji", "voice2", "image2", "sns"
    )
    private val M3U8_CONTENT_DIR_SUFFIXES = listOf(
        ".m3u8_contents", "_m3u8_contents", ".m3u8.contents", ".ts_cache"
    )

    data class Listing(val folders: List<String>, val items: List<ScannedLocalMedia>)

    fun scan(
        rootDir: File,
        maxDepth: Int = 5,
        cancelled: () -> Boolean = { false }
    ): List<ScannedLocalMedia> {
        if (!rootDir.isDirectory) return emptyList()
        return collect(rootDir.canonicalFile, "", maxDepth, cancelled).items
    }

    fun listFolder(rootDir: File, folder: String, cancelled: () -> Boolean = { false }): Listing {
        val root = rootDir.canonicalFile
        var dir = root
        if (folder.isNotEmpty()) {
            for (name in folder.split('/')) {
                if (name.isEmpty() || '\\' in name || !allowedDirectory(dir, root, name)) {
                    throw SecurityException("Invalid folder")
                }
                val child = File(dir, name)
                if (child.canonicalFile != child) throw SecurityException("Invalid folder")
                dir = child
            }
        }
        if (!dir.isDirectory) throw IOException("Folder unavailable")
        return collect(root, folder, null, cancelled)
    }

    private fun isM3u8ContentDirName(name: String): Boolean {
        val lower = name.lowercase()
        return M3U8_CONTENT_DIR_SUFFIXES.any { lower.endsWith(it) }
    }

    private fun allowedDirectory(parent: File, root: File, name: String): Boolean {
        val lower = name.lowercase()
        if (name.startsWith('.') || lower in SKIP_DIR_NAMES) return false
        return !(parent.parentFile == root && parent.name.equals("Android", true) &&
            (name.equals("data", true) || name.equals("obb", true)))
    }

    // A null depth lists just one folder. Recursive scans parse .m3u8 playlists BEFORE
    // recursing into subdirectories, skipping owned .m3u8_contents segment folders and
    // using single-call BasicFileAttributes to avoid 100k+ FUSE syscalls on real phones.
    private fun collect(
        root: File,
        folder: String,
        maxDepth: Int?,
        cancelled: () -> Boolean
    ): Listing {
        val folders = mutableListOf<String>()
        val items = mutableListOf<ScannedLocalMedia>()
        val ownedPaths = HashSet<String>()
        val ownedSegmentDirs = HashSet<String>()
        val fastScan = maxDepth != null

        fun visit(dir: File, relative: String, depth: Int) {
            if (cancelled()) throw CancellationException()
            val browser = relative.lowercase().split('/').any { part ->
                part in BROWSER_FOLDER_TOKENS || part.contains("download") ||
                    part.contains("quark") || part.contains("browser") || part.contains("m3u8")
            }
            val entries = try {
                Files.newDirectoryStream(dir.toPath())
            } catch (e: IOException) {
                if (depth == 0) throw e
                return
            }

            val m3u8Files = mutableListOf<Pair<File, Long>>()
            val videoFiles = mutableListOf<Triple<File, String, Pair<Long, Long>>>()
            val unknownFiles = mutableListOf<Triple<File, Long, Long>>()
            val childDirs = mutableListOf<Pair<File, String>>()

            entries.use { stream ->
                for (path in stream) {
                    if (cancelled()) throw CancellationException()
                    val file = path.toFile()
                    val name = file.name
                    if (name.startsWith('.')) continue
                    val attrs = try {
                        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: Exception) {
                        continue
                    }
                    if (attrs.isSymbolicLink) continue
                    if (attrs.isDirectory) {
                        if (!allowedDirectory(dir, root, name)) continue
                        if (fastScan && isM3u8ContentDirName(name)) continue
                        if (maxDepth == null) {
                            if (!isM3u8ContentDirName(name)) folders.add(name)
                        } else if (depth < maxDepth) {
                            childDirs.add(file to name)
                        }
                        continue
                    }
                    if (!attrs.isRegularFile) continue
                    val size = attrs.size()
                    if (size <= 0L) continue
                    val mtime = attrs.lastModifiedTime().toMillis()
                    val ext = file.extension.lowercase()
                    when {
                        ext == "m3u8" || ext == "m3u" -> m3u8Files.add(file to mtime)
                        ext in VIDEO_EXTENSIONS -> videoFiles.add(Triple(file, ext, size to mtime))
                        ext.isEmpty() && browser -> unknownFiles.add(Triple(file, size, mtime))
                    }
                }
            }

            // Phase 1: Parse local .m3u8 playlists first so owned slices & segment folders are skipped!
            for ((file, mtime) in m3u8Files) {
                if (cancelled()) throw CancellationException()
                val parsed = M3u8Parser.parseLocalPlaylist(file, cancelled, fastScan = fastScan) ?: continue
                for (seg in parsed.segments) {
                    ownedPaths.add(seg.file.path)
                }
                for (key in parsed.keyFiles) ownedPaths.add(key.path)
                ownedSegmentDirs.addAll(parsed.ownedDirs)
                items.add(
                    ScannedLocalMedia(
                        file.path, parsed.displayName, relative, "m3u8", "video/mp2t",
                        ScannedMediaKind.M3U8_BUNDLE, parsed.totalSizeBytes, parsed.totalDurationMs,
                        parsed.effectiveSegmentCount, browser, mtime
                    )
                )
            }

            // Phase 2: Add standalone video files not owned by any local playlist.
            for ((file, ext, sizeAndTime) in videoFiles) {
                if (file.path in ownedPaths) continue
                items.add(
                    ScannedLocalMedia(
                        file.path, file.name, relative, ext, mimeForExt(ext),
                        ScannedMediaKind.SINGLE_FILE, sizeAndTime.first, 0L, 1, browser, sizeAndTime.second
                    )
                )
            }

            // Phase 3: Bounded sniffing of extensionless files in browser folders (never flood huge slice caches!).
            if (unknownFiles.isNotEmpty() && unknownFiles.size <= 32) {
                var sniffed = 0
                for ((file, size, mtime) in unknownFiles) {
                    if (cancelled()) throw CancellationException()
                    if (file.path in ownedPaths) continue
                    if (sniffed >= 24) break
                    sniffed++
                    val detected = sniffUnknownMedia(file, size) ?: continue
                    if (detected == "m3u8") {
                        val parsed = M3u8Parser.parseLocalPlaylist(file, cancelled, fastScan = fastScan) ?: continue
                        for (seg in parsed.segments) ownedPaths.add(seg.file.path)
                        for (key in parsed.keyFiles) ownedPaths.add(key.path)
                        ownedSegmentDirs.addAll(parsed.ownedDirs)
                        items.add(
                            ScannedLocalMedia(
                                file.path, parsed.displayName, relative, "m3u8", "video/mp2t",
                                ScannedMediaKind.M3U8_BUNDLE, parsed.totalSizeBytes, parsed.totalDurationMs,
                                parsed.effectiveSegmentCount, browser, mtime
                            )
                        )
                    } else {
                        items.add(
                            ScannedLocalMedia(
                                file.path, file.name, relative, detected, mimeForExt(detected),
                                ScannedMediaKind.SINGLE_FILE, size, 0L, 1, browser, mtime
                            )
                        )
                    }
                }
            }

            // Phase 4: Recurse only into non-segment subdirectories.
            for ((subDir, name) in childDirs) {
                if (cancelled()) throw CancellationException()
                if (subDir.path in ownedSegmentDirs) continue
                visit(subDir, if (relative.isEmpty()) name else "$relative/$name", depth + 1)
            }
        }

        visit(if (folder.isEmpty()) root else File(root, folder), folder, 0)
        if (cancelled()) throw CancellationException()
        items.removeAll { it.kind == ScannedMediaKind.SINGLE_FILE && it.path in ownedPaths }
        items.sortByDescending { it.lastModifiedMs }
        folders.sortWith(String.CASE_INSENSITIVE_ORDER)
        return Listing(folders, items)
    }

    private fun sniffUnknownMedia(file: File, size: Long): String? {
        if (size < 7L) return null
        return runCatching {
            val buf = ByteArray(minOf(size, 256L).toInt())
            RandomAccessFile(file, "r").use { it.readFully(buf) }
            when {
                size <= 4L * 1024L * 1024L && buf.size >= 7 &&
                    String(buf, 0, 7, StandardCharsets.US_ASCII) == "#EXTM3U" -> "m3u8"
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

    data class M3u8DeleteResult(
        val allDeleted: Boolean,
        val vendorShadowDetected: Boolean
    )

    private fun hasVendorShadowBackup(file: File): Boolean {
        val parent = file.parentFile ?: return false
        // Huawei EMUI/HarmonyOS FUSE MediaProvider creates hidden ".<name>.hwbk" shadow copies
        // on third-party unlink() before moving them to system "Recently Deleted".
        return File(parent, ".${file.name}.hwbk").exists()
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
                    if (hasVendorShadowBackup(file)) {
                        NativeDeleteExecution.EXECUTED_WITH_VENDOR_SHADOW
                    } else {
                        NativeDeleteExecution.EXECUTED
                    }
                } else {
                    NativeDeleteExecution.FAILED
                }
            }
            uri.startsWith(SCHEME_M3U8) -> {
                val playlist = File(uri.removePrefix(SCHEME_M3U8))
                val res = deleteLocalM3u8BundleDetailed(playlist, onDeletedPath)
                when {
                    !res.allDeleted -> NativeDeleteExecution.FAILED
                    res.vendorShadowDetected -> NativeDeleteExecution.EXECUTED_WITH_VENDOR_SHADOW
                    else -> NativeDeleteExecution.EXECUTED
                }
            }
            else -> NativeDeleteExecution.NOT_SUPPORTED
        }
    }

    fun deleteLocalM3u8Bundle(
        playlistFile: File,
        onDeletedPath: ((String) -> Unit)? = null
    ): Boolean = deleteLocalM3u8BundleDetailed(playlistFile, onDeletedPath).allDeleted

    fun deleteLocalM3u8BundleDetailed(
        playlistFile: File,
        onDeletedPath: ((String) -> Unit)? = null
    ): M3u8DeleteResult {
        val parsed = M3u8Parser.parseLocalPlaylist(playlistFile)
        val parentDir = playlistFile.parentFile
        var allOk = true
        var vendorShadow = false
        if (parsed != null) {
            for (seg in parsed.segments) {
                if (seg.file.exists()) {
                    val ok = runCatching { seg.file.delete() }.getOrDefault(false)
                    if (ok) {
                        if (hasVendorShadowBackup(seg.file)) vendorShadow = true
                        onDeletedPath?.invoke(seg.file.absolutePath)
                    } else {
                        allOk = false
                    }
                }
            }
            for (key in parsed.keyFiles) {
                if (key.exists() && key.parentFile?.canonicalPath == parentDir?.canonicalPath) {
                    val ok = runCatching { key.delete() }.getOrDefault(false)
                    if (ok) {
                        if (hasVendorShadowBackup(key)) vendorShadow = true
                        onDeletedPath?.invoke(key.absolutePath)
                    } else {
                        allOk = false
                    }
                }
            }
        }
        if (playlistFile.exists()) {
            val ok = runCatching { playlistFile.delete() }.getOrDefault(false)
            if (ok) {
                if (hasVendorShadowBackup(playlistFile)) vendorShadow = true
                onDeletedPath?.invoke(playlistFile.absolutePath)
            } else {
                allOk = false
            }
        }
        // Clean dedicated segment subfolder if now completely empty (never delete top Download/root!).
        if (parentDir != null &&
            parentDir.isDirectory &&
            parentDir.listFiles()?.isEmpty() == true &&
            parentDir.name.lowercase() !in setOf("download", "downloads", "movies", "dcim", "camera", "0")
        ) {
            runCatching { parentDir.delete() }
        }
        return M3u8DeleteResult(allDeleted = allOk, vendorShadowDetected = vendorShadow)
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
