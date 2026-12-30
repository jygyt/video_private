package app.videoprivate.video_private.vault

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.FileNotFoundException
import java.io.InputStream

class AndroidSourceFileAccessor(
    private val activity: Activity,
    private val launchIntentSenderAndAwait: (IntentSender) -> Boolean
) : SourceFileAccessor {

    override fun inspect(uri: String): SourceFileProbe? {
        if (uri.startsWith(LocalFileSourceAccessor.SCHEME_FILE) ||
            uri.startsWith(LocalFileSourceAccessor.SCHEME_M3U8)
        ) {
            return LocalFileSourceAccessor.inspect(uri)
        }
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
        if (parsed.scheme != "content") return null
        val isMediaStore = parsed.authority == MediaStore.AUTHORITY
        val isDoc = DocumentsContract.isDocumentUri(activity, parsed)
        var size: Long? = null
        var supportsDelete = false
        val exists = runCatching {
            val cols = if (isDoc) {
                arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_FLAGS)
            } else {
                arrayOf(OpenableColumns.SIZE)
            }
            activity.contentResolver.query(parsed, cols, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use false
                if (!c.isNull(0)) size = c.getLong(0)
                if (isDoc && c.columnCount > 1 && !c.isNull(1)) {
                    val flags = c.getInt(1)
                    supportsDelete = (flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
                }
                true
            } ?: false
        }.getOrDefault(false)
        if (!exists) return null
        return SourceFileProbe(
            uri = uri,
            exists = true,
            size = size,
            supportsDirectDelete = supportsDelete,
            isMediaStoreUri = isMediaStore
        )
    }

    override fun openInputStream(uri: String): InputStream? {
        if (uri.startsWith(LocalFileSourceAccessor.SCHEME_FILE) ||
            uri.startsWith(LocalFileSourceAccessor.SCHEME_M3U8)
        ) {
            return LocalFileSourceAccessor.openInputStream(uri)
        }
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
        if (parsed.scheme != "content") return null
        return runCatching { activity.contentResolver.openInputStream(parsed) }.getOrNull()
    }

    override fun executePermanentDelete(uri: String): NativeDeleteExecution {
        if (uri.startsWith(LocalFileSourceAccessor.SCHEME_FILE) ||
            uri.startsWith(LocalFileSourceAccessor.SCHEME_M3U8)
        ) {
            return LocalFileSourceAccessor.executePermanentDelete(uri) { deletedPath ->
                notifyMediaRemoved(deletedPath)
            }
        }
        val parsed = runCatching { Uri.parse(uri) }.getOrNull()
            ?: return NativeDeleteExecution.NOT_SUPPORTED
        if (parsed.scheme != "content") return NativeDeleteExecution.NOT_SUPPORTED
        val resolver = activity.contentResolver

        if (parsed.authority == MediaStore.AUTHORITY) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val pending = MediaStore.createDeleteRequest(resolver, listOf(parsed))
                val approved = launchIntentSenderAndAwait(pending.intentSender)
                if (approved) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.USER_CANCELLED
            } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                try {
                    val count = resolver.delete(parsed, null, null)
                    if (count > 0) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.FAILED
                } catch (sec: RecoverableSecurityException) {
                    val approved = launchIntentSenderAndAwait(sec.userAction.actionIntent.intentSender)
                    if (!approved) return NativeDeleteExecution.USER_CANCELLED
                    val count = resolver.delete(parsed, null, null)
                    if (count > 0) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.FAILED
                } catch (_: Exception) {
                    NativeDeleteExecution.FAILED
                }
            } else {
                val count = runCatching { resolver.delete(parsed, null, null) }.getOrDefault(0)
                if (count > 0) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.FAILED
            }
        }

        if (DocumentsContract.isDocumentUri(activity, parsed)) {
            val probe = inspect(uri) ?: return NativeDeleteExecution.FAILED
            if (!probe.supportsDirectDelete) return NativeDeleteExecution.NOT_SUPPORTED
            val deleted = runCatching {
                DocumentsContract.deleteDocument(resolver, parsed)
            }.getOrDefault(false)
            return if (deleted) NativeDeleteExecution.EXECUTED else NativeDeleteExecution.FAILED
        }

        return NativeDeleteExecution.NOT_SUPPORTED
    }

    override fun queryExists(uri: String): SourceExistence {
        if (uri.startsWith(LocalFileSourceAccessor.SCHEME_FILE) ||
            uri.startsWith(LocalFileSourceAccessor.SCHEME_M3U8)
        ) {
            return LocalFileSourceAccessor.queryExists(uri)
        }
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return SourceExistence.UNKNOWN
        if (parsed.scheme != "content") return SourceExistence.UNKNOWN
        return try {
            val cursor = activity.contentResolver.query(
                parsed,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )
            cursor?.use { c ->
                if (c.moveToFirst()) SourceExistence.EXISTS else SourceExistence.GONE
            } ?: SourceExistence.GONE
        } catch (_: FileNotFoundException) {
            SourceExistence.GONE
        } catch (_: SecurityException) {
            SourceExistence.GONE
        } catch (_: IllegalArgumentException) {
            SourceExistence.GONE
        } catch (_: Exception) {
            SourceExistence.UNKNOWN
        }
    }

    override fun queryMediaIndexExists(uri: String): SourceExistence = queryExists(uri)

    private fun notifyMediaRemoved(path: String) {
        runCatching {
            MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(path), null, null)
        }
        runCatching {
            activity.contentResolver.delete(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(path)
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                activity.contentResolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.MediaColumns.DATA} = ?",
                    arrayOf(path)
                )
            }
        }
    }
}
