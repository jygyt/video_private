package app.videoprivate.video_private.nas

import app.videoprivate.video_private.vault.LocalVideoScanner
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

object SmbNasClient {
    private val VIDEO_EXTS = setOf(
        "mp4", "mkv", "avi", "rmvb", "rm", "flv", "ts", "m2ts",
        "mov", "webm", "wmv", "asf", "3gp", "m4v", "mpg", "mpeg"
    )
    private val SUB_EXTS = setOf("srt", "ass", "ssa", "vtt")

    fun parseHostAndPort(raw: String): Pair<String, Int> {
        val cleaned = raw.trim().removePrefix("smb://").substringBefore('/')
        val colon = cleaned.lastIndexOf(':')
        return if (colon > 0) {
            val port = cleaned.substring(colon + 1).toIntOrNull() ?: 445
            cleaned.substring(0, colon) to port
        } else {
            cleaned to 445
        }
    }

    fun buildAuth(server: NasServerConfig): AuthenticationContext =
        if (server.username.isBlank() && server.password.isBlank()) {
            AuthenticationContext.anonymous()
        } else {
            AuthenticationContext(
                server.username,
                server.password.toCharArray(),
                server.domain.ifBlank { null }
            )
        }

    fun buildClient(): SMBClient = SMBClient(
        SmbConfig.builder()
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(20, TimeUnit.SECONDS)
            .build()
    )

    fun listDirectory(server: NasServerConfig, subPath: String = ""): List<NasMediaEntry> {
        NasSecurityPolicy.validateServerEndpoint(
            server.protocol,
            server.baseUrl,
            server.username,
            server.password,
            server.allowPlaintextNoAuth,
            server.shareName
        )
        val (host, port) = parseHostAndPort(server.baseUrl)
        val smbDirPath = subPath.trim('/').replace('/', '\\')
        val client = buildClient()
        try {
            client.connect(host, port).use { conn ->
                conn.authenticate(buildAuth(server)).use { session ->
                    (session.connectShare(server.shareName) as DiskShare).use { share ->
                        val folders = mutableListOf<NasMediaEntry>()
                        val rawVideos = mutableListOf<NasMediaEntry>()
                        val rawSubs = mutableListOf<NasSubtitleRef>()

                        for (info in share.list(smbDirPath)) {
                            val name = info.fileName ?: continue
                            if (name == "." || name == ".." || name.startsWith(".")) continue
                            val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                            val relPath = if (smbDirPath.isEmpty()) name else "$smbDirPath/$name".replace('\\', '/')
                            if (isDir) {
                                folders.add(
                                    NasMediaEntry(
                                        path = relPath,
                                        name = name,
                                        isDirectory = true,
                                        sizeBytes = 0L,
                                        ext = "",
                                        mime = "inode/directory"
                                    )
                                )
                            } else {
                                val ext = name.substringAfterLast('.', "").lowercase()
                                when {
                                    ext in VIDEO_EXTS -> rawVideos.add(
                                        NasMediaEntry(
                                            path = relPath,
                                            name = name,
                                            isDirectory = false,
                                            sizeBytes = info.endOfFile,
                                            ext = ext,
                                            mime = LocalVideoScanner.mimeForExt(ext)
                                        )
                                    )
                                    ext in SUB_EXTS -> rawSubs.add(
                                        NasSubtitleRef(path = relPath, name = name, format = ext)
                                    )
                                }
                            }
                        }

                        val paired = rawVideos.map { video ->
                            val stem = video.name.substringBeforeLast('.').lowercase()
                            val subs = rawSubs.filter { sub ->
                                val lower = sub.name.lowercase()
                                lower == "$stem.${sub.format}" || lower.startsWith("$stem.")
                            }
                            video.copy(pairedSubtitles = subs)
                        }.sortedBy { it.name.lowercase() }

                        folders.sortBy { it.name.lowercase() }
                        return folders + paired
                    }
                }
            }
        } finally {
            runCatching { client.close() }
        }
    }

    fun readSubtitleBytes(server: NasServerConfig, remotePath: String): ByteArray {
        val (host, port) = parseHostAndPort(server.baseUrl)
        val smbPath = remotePath.trim('/').replace('/', '\\')
        val client = buildClient()
        try {
            client.connect(host, port).use { conn ->
                conn.authenticate(buildAuth(server)).use { session ->
                    (session.connectShare(server.shareName) as DiskShare).use { share ->
                        share.openFile(
                            smbPath,
                            EnumSet.of(AccessMask.GENERIC_READ),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null
                        ).use { file ->
                            val out = ByteArrayOutputStream()
                            file.inputStream.use { it.copyTo(out) }
                            return out.toByteArray()
                        }
                    }
                }
            }
        } finally {
            runCatching { client.close() }
        }
    }
}

class SmbRemoteSource private constructor(
    private val client: SMBClient,
    private val connection: Connection,
    private val session: Session,
    private val share: DiskShare,
    private val smbFile: SmbFile,
    override val length: Long,
    override val mimeType: String
) : RemoteRandomAccessSource {
    private val ioLock = Any()
    @Volatile
    private var closed = false

    override val seekable: Boolean = true

    override fun readRange(offset: Long, length: Int): ByteArray = synchronized(ioLock) {
        if (closed) throw IOException("SmbRemoteSource is closed")
        if (offset < 0L || offset >= this.length || length <= 0) return ByteArray(0)
        val want = minOf(length.toLong(), this.length - offset).toInt()
        val buf = ByteArray(want)
        var totalRead = 0
        while (totalRead < want) {
            val n = smbFile.read(buf, offset + totalRead.toLong(), totalRead, want - totalRead)
            if (n <= 0) break
            totalRead += n
        }
        return if (totalRead == buf.size) buf else buf.copyOf(totalRead)
    }

    override fun close() {
        synchronized(ioLock) {
            if (closed) return
            closed = true
            runCatching { smbFile.close() }
            runCatching { share.close() }
            runCatching { session.close() }
            runCatching { connection.close() }
            runCatching { client.close() }
        }
    }

    companion object {
        fun open(
            server: NasServerConfig,
            remotePath: String,
            mimeType: String
        ): SmbRemoteSource {
            NasSecurityPolicy.validateServerEndpoint(
                server.protocol,
                server.baseUrl,
                server.username,
                server.password,
                server.allowPlaintextNoAuth,
                server.shareName
            )
            val (host, port) = SmbNasClient.parseHostAndPort(server.baseUrl)
            val smbPath = remotePath.trim('/').replace('/', '\\')
            val client = SmbNasClient.buildClient()
            var connection: Connection? = null
            var session: Session? = null
            var share: DiskShare? = null
            var file: SmbFile? = null
            try {
                connection = client.connect(host, port)
                session = connection.authenticate(SmbNasClient.buildAuth(server))
                share = session.connectShare(server.shareName) as DiskShare
                file = share.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null
                )
                val size = file.fileInformation.standardInformation.endOfFile
                return SmbRemoteSource(
                    client = client,
                    connection = connection,
                    session = session,
                    share = share,
                    smbFile = file,
                    length = size,
                    mimeType = mimeType.ifBlank { "application/octet-stream" }
                )
            } catch (e: Exception) {
                runCatching { file?.close() }
                runCatching { share?.close() }
                runCatching { session?.close() }
                runCatching { connection?.close() }
                runCatching { client.close() }
                throw IOException("Failed to open SMB video", e)
            }
        }
    }
}
