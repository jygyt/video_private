package app.videoprivate.video_private.vault

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import app.videoprivate.video_private.nas.RemoteRandomAccessSource
import java.io.File
import java.io.IOException

@UnstableApi
class VprivAwareDataSourceFactory(
    private val context: Context,
    private val vaultManager: VaultSessionManager
) : DataSource.Factory {
    private val defaultFactory = DefaultDataSource.Factory(context)

    override fun createDataSource(): DataSource =
        RoutingDataSource(context.applicationContext, defaultFactory.createDataSource(), vaultManager)

    private class RoutingDataSource(
        private val appContext: Context,
        private val fallback: DataSource,
        private val vaultManager: VaultSessionManager
    ) : BaseDataSource(/* isNetwork = */ false) {
        private var activeFallback: DataSource? = null
        private var activeReader: VprivReader? = null
        private var activeNasSource: RemoteRandomAccessSource? = null
        private var subtitleBytes: ByteArray? = null
        private var currentUri: Uri? = null
        private var position: Long = 0L
        private var bytesRemaining: Long = 0L

        override fun open(dataSpec: DataSpec): Long {
            val uri = dataSpec.uri
            currentUri = uri
            return when (uri.scheme) {
                "vpriv" -> openVideo(uri, dataSpec)
                "vpriv-sub" -> openSubtitle(uri, dataSpec)
                "nas" -> openNasVideo(uri, dataSpec)
                "nas-sub" -> openNasSubtitle(uri, dataSpec)
                "content" -> {
                    activeFallback = fallback
                    fallback.open(dataSpec)
                }
                "file" -> {
                    val path = uri.path ?: throw IOException("Missing file path")
                    val candidate = File(path)
                    if (!ExternalFilePathGuard.isAllowedExternalFile(
                            candidate,
                            Environment.getExternalStorageDirectory(),
                            appContext.noBackupFilesDir
                        )
                    ) {
                        throw IOException("Forbidden internal file path")
                    }
                    activeFallback = fallback
                    fallback.open(dataSpec)
                }
                else -> throw IOException("Unsupported data source scheme: ${uri.scheme}")
            }
        }

        private fun openVideo(uri: Uri, dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val sessionId = uri.host.orEmpty()
            val itemId = uri.pathSegments.firstOrNull().orEmpty()
            if (sessionId.isEmpty() || itemId.isEmpty()) {
                throw IOException("Invalid vpriv URI")
            }
            val reader = try {
                vaultManager.openDirectVprivReader(sessionId, itemId)
            } catch (e: Exception) {
                throw IOException("Vault playback unauthorized or unavailable", e)
            }
            activeReader = reader
            val total = reader.plaintextSize
            if (dataSpec.position < 0L || dataSpec.position > total) {
                close()
                throw IOException("Position out of range")
            }
            position = dataSpec.position
            val available = total - position
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(available, dataSpec.length)
            } else {
                available
            }
            transferStarted(dataSpec)
            return bytesRemaining
        }

        private fun openSubtitle(uri: Uri, dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val sessionId = uri.host.orEmpty()
            val segments = uri.pathSegments
            val itemId = segments.getOrNull(0).orEmpty()
            val subIdx = segments.getOrNull(1)?.toIntOrNull()
            if (sessionId.isEmpty() || itemId.isEmpty() || subIdx == null) {
                throw IOException("Invalid vpriv-sub URI")
            }
            val bytes = try {
                vaultManager.readSubtitleBytes(sessionId, itemId, subIdx)
            } catch (e: Exception) {
                throw IOException("Vault subtitle unauthorized or unavailable", e)
            }
            subtitleBytes = bytes
            if (dataSpec.position < 0L || dataSpec.position > bytes.size.toLong()) {
                close()
                throw IOException("Subtitle position out of range")
            }
            position = dataSpec.position
            val available = bytes.size.toLong() - position
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(available, dataSpec.length)
            } else {
                available
            }
            transferStarted(dataSpec)
            return bytesRemaining
        }

        private fun openNasVideo(uri: Uri, dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val sessionId = uri.host.orEmpty()
            val streamId = uri.pathSegments.firstOrNull().orEmpty()
            if (sessionId.isEmpty() || streamId.isEmpty()) {
                throw IOException("Invalid nas URI")
            }
            val source = vaultManager.getDirectNasSource(sessionId, streamId)
            activeNasSource = source
            val total = source.length
            position = dataSpec.position
            bytesRemaining = if (total > 0L) {
                if (position < 0L || position > total) throw IOException("NAS position out of range")
                val available = total - position
                if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(available, dataSpec.length) else available
            } else {
                C.LENGTH_UNSET.toLong()
            }
            transferStarted(dataSpec)
            return bytesRemaining
        }

        private fun openNasSubtitle(uri: Uri, dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            val sessionId = uri.host.orEmpty()
            val segments = uri.pathSegments
            val streamId = segments.getOrNull(0).orEmpty()
            val subIdx = segments.getOrNull(1)?.toIntOrNull()
            if (sessionId.isEmpty() || streamId.isEmpty() || subIdx == null) {
                throw IOException("Invalid nas-sub URI")
            }
            val bytes = vaultManager.readNasSubtitleBytes(sessionId, streamId, subIdx)
            subtitleBytes = bytes
            position = dataSpec.position
            val available = bytes.size.toLong() - position
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(available, dataSpec.length)
            } else {
                available
            }
            transferStarted(dataSpec)
            return bytesRemaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            activeFallback?.let { return it.read(buffer, offset, length) }
            if (length == 0) return 0
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            val toRead = if (bytesRemaining > 0L) minOf(length.toLong(), bytesRemaining).toInt() else length
            val readCount = when {
                activeReader != null -> activeReader!!.readVideoRange(position, toRead, buffer, offset)
                activeNasSource != null -> {
                    val bytes = activeNasSource!!.readRange(position, toRead)
                    if (bytes.isEmpty()) -1 else {
                        System.arraycopy(bytes, 0, buffer, offset, bytes.size)
                        bytes.size
                    }
                }
                subtitleBytes != null -> {
                    System.arraycopy(subtitleBytes!!, position.toInt(), buffer, offset, toRead)
                    toRead
                }
                else -> return C.RESULT_END_OF_INPUT
            }
            if (readCount <= 0) return C.RESULT_END_OF_INPUT
            position += readCount.toLong()
            if (bytesRemaining > 0L) bytesRemaining -= readCount.toLong()
            bytesTransferred(readCount)
            return readCount
        }

        override fun getUri(): Uri? = activeFallback?.uri ?: currentUri

        override fun close() {
            activeFallback?.let {
                activeFallback = null
                it.close()
                currentUri = null
                return
            }
            val hadTransfer = activeReader != null || activeNasSource != null || subtitleBytes != null
            activeReader?.let {
                activeReader = null
                vaultManager.releaseDirectVprivReader(it)
            }
            activeNasSource = null
            subtitleBytes?.let {
                VaultCrypto.wipe(it)
                subtitleBytes = null
            }
            currentUri = null
            position = 0L
            bytesRemaining = 0L
            if (hadTransfer) transferEnded()
        }
    }
}
