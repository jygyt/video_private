package app.videoprivate.video_private

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.WindowManager
import app.videoprivate.video_private.vault.AndroidSourceFileAccessor
import app.videoprivate.video_private.vault.InvalidCurrentPasswordException
import app.videoprivate.video_private.vault.UnlockOutcomeKind
import app.videoprivate.video_private.vault.VaultSessionManager
import app.videoprivate.video_private.vault.VprivWriteMeta
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : FlutterActivity() {
    private var pendingPick: MethodChannel.Result? = null
    private var pendingVaultImport: PendingImportRequest? = null
    private var pendingVaultExport: PendingExportRequest? = null
    private var pendingDeleteLatch: CountDownLatch? = null
    private val pendingDeleteApproved = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()
    private val vaultWorker = Executors.newFixedThreadPool(4)
    private lateinit var vaultManager: VaultSessionManager
    private lateinit var sourceAccessor: AndroidSourceFileAccessor
    private var vaultEventsChannel: MethodChannel? = null
    private var screenReceiverRegistered = false

    private data class PendingImportRequest(
        val sessionId: String,
        val reply: MethodChannel.Result
    )

    private data class PendingExportRequest(
        val sessionId: String,
        val itemId: String,
        val reply: MethodChannel.Result
    )

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            vaultWorker.execute {
                vaultManager.lock()
                runOnUiThread {
                    vaultEventsChannel?.invokeMethod("screen_locked", null)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        vaultManager = VaultSessionManager(noBackupFilesDir)
        sourceAccessor = AndroidSourceFileAccessor(this, ::launchDeleteIntentSenderAndAwait)
        super.onCreate(savedInstanceState)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, filter)
        }
        screenReceiverRegistered = true
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        flutterEngine.platformViewsController.registry.registerViewFactory(
            "vp/surface", MediaSurfaceFactory(messenger, vaultManager)
        )
        vaultEventsChannel = MethodChannel(messenger, "vp/vault_events")
        MethodChannel(messenger, "vp/vault").setMethodCallHandler { call, result ->
            handleVaultCall(call, result)
        }
        MethodChannel(messenger, "vp/files").setMethodCallHandler { call, result ->
            when {
                call.method != "pick" -> result.notImplemented()
                pendingPick != null -> result.error("busy", null, null)
                else -> {
                    pendingPick = result
                    val request = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = if (call.argument<Boolean>("all") == true) "*/*" else "video/*"
                        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    try {
                        startActivityForResult(request, OPEN_VIDEO)
                    } catch (_: Exception) {
                        pendingPick = null
                        result.error("unavailable", null, null)
                    }
                }
            }
        }
    }

    private fun handleVaultCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "importPickCopyOnly" -> {
                val sessionId = call.argument<String>("sessionId") ?: ""
                val all = call.argument<Boolean>("all") == true
                if (!vaultManager.isSessionValid(sessionId)) {
                    result.error("locked", null, null)
                    return
                }
                if (pendingVaultImport != null) {
                    result.error("busy", null, null)
                    return
                }
                pendingVaultImport = PendingImportRequest(sessionId, result)
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (all) "*/*" else "video/*"
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                try {
                    startActivityForResult(intent, IMPORT_VAULT_VIDEO)
                } catch (_: Exception) {
                    pendingVaultImport = null
                    result.error("unavailable", null, null)
                }
                return
            }
            "exportPickDecrypted" -> {
                val sessionId = call.argument<String>("sessionId") ?: ""
                val itemId = call.argument<String>("itemId") ?: ""
                if (pendingVaultExport != null) {
                    result.error("busy", null, null)
                    return
                }
                vaultWorker.execute {
                    try {
                        val item = vaultManager.getVaultItem(sessionId, itemId)
                        val safeName = VaultSessionManager.sanitizeExportFileName(item.displayName, item.ext)
                        val mime = item.mime.ifBlank { "application/octet-stream" }
                        runOnUiThread {
                            pendingVaultExport = PendingExportRequest(sessionId, itemId, result)
                            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = mime
                                putExtra(Intent.EXTRA_TITLE, safeName)
                                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                            }
                            try {
                                startActivityForResult(intent, EXPORT_VAULT_VIDEO)
                            } catch (_: Exception) {
                                pendingVaultExport = null
                                result.error("unavailable", null, null)
                            }
                        }
                    } catch (_: SecurityException) {
                        runOnUiThread { result.error("locked", null, null) }
                    } catch (_: Exception) {
                        runOnUiThread { result.error("vault_error", null, null) }
                    }
                }
                return
            }
        }

        vaultWorker.execute {
            try {
                when (call.method) {
                    "status" -> {
                        val map = vaultManager.status().toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "setup" -> {
                        val displayName = call.argument<String>("displayName") ?: ""
                        val password = (call.argument<String>("password") ?: "").toCharArray()
                        val map = vaultManager.setup(displayName, password).toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "unlock" -> {
                        val password = (call.argument<String>("password") ?: "").toCharArray()
                        val response = vaultManager.unlock(password)
                        val payload = mapOf(
                            "outcome" to when (response.outcome) {
                                UnlockOutcomeKind.SUCCESS -> "success"
                                UnlockOutcomeKind.INVALID -> "invalid"
                                UnlockOutcomeKind.UNINITIALIZED -> "uninitialized"
                                UnlockOutcomeKind.CORRUPTED -> "corrupted"
                            },
                            "snapshot" to response.snapshot.toMap()
                        )
                        runOnUiThread { result.success(payload) }
                    }
                    "changePassword" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val current = (call.argument<String>("currentPassword") ?: "").toCharArray()
                        val next = (call.argument<String>("newPassword") ?: "").toCharArray()
                        val map = vaultManager.changePassword(sessionId, current, next).toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "setAutoLockSeconds" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val seconds = call.argument<Number>("seconds")?.toInt() ?: -1
                        val map = vaultManager.setAutoLockSeconds(sessionId, seconds).toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "lock" -> {
                        val map = vaultManager.lock().toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "verifySession" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val valid = vaultManager.isSessionValid(sessionId)
                        runOnUiThread { result.success(valid) }
                    }
                    "listItems" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val rows = vaultManager.listVaultItems(sessionId).map { it.toMap() }
                        runOnUiThread { result.success(rows) }
                    }
                    "readThumbnail" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemId = call.argument<String>("itemId") ?: ""
                        val bytes = vaultManager.readThumbnail(sessionId, itemId)
                        runOnUiThread { result.success(bytes) }
                    }
                    "createPlaybackGrant" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemId = call.argument<String>("itemId") ?: ""
                        val grant = vaultManager.createPlaybackGrant(sessionId, itemId).toMap()
                        runOnUiThread { result.success(grant) }
                    }
                    "closePlaybackGrant" -> {
                        val streamId = call.argument<String>("streamId") ?: ""
                        vaultManager.closePlaybackGrant(streamId)
                        runOnUiThread { result.success(null) }
                    }
                    "runHealthCheckAndRebuild" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val report = vaultManager.runHealthCheckAndRebuild(sessionId).toMap()
                        runOnUiThread { result.success(report) }
                    }
                    "deleteOriginalVerified" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemId = call.argument<String>("itemId") ?: ""
                        val outcome = vaultManager.deleteOriginalVerified(sessionId, itemId, sourceAccessor).toMap()
                        runOnUiThread { result.success(outcome) }
                    }
                    "reconcilePendingDeleteRequests" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val list = vaultManager.reconcilePendingDeleteRequests(sessionId, sourceAccessor)
                            .map { it.toMap() }
                        runOnUiThread { result.success(list) }
                    }
                    "saveHistory" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val keyHash = call.argument<String>("keyHash") ?: ""
                        val positionMs = call.argument<Number>("positionMs")?.toLong() ?: 0L
                        val durationMs = call.argument<Number>("durationMs")?.toLong() ?: 0L
                        vaultManager.saveHistory(sessionId, keyHash, positionMs, durationMs)
                        runOnUiThread { result.success(null) }
                    }
                    "getHistory" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val keyHash = call.argument<String>("keyHash") ?: ""
                        val pos = vaultManager.getHistory(sessionId, keyHash)
                        runOnUiThread { result.success(pos) }
                    }
                    "clearHistory" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        vaultManager.clearHistory(sessionId)
                        runOnUiThread { result.success(null) }
                    }
                    else -> runOnUiThread { result.notImplemented() }
                }
            } catch (_: InvalidCurrentPasswordException) {
                runOnUiThread { result.error("invalid_password", null, null) }
            } catch (_: SecurityException) {
                runOnUiThread { result.error("locked", null, null) }
            } catch (_: IllegalArgumentException) {
                runOnUiThread { result.error("invalid_argument", null, null) }
            } catch (_: IllegalStateException) {
                runOnUiThread { result.error("invalid_state", null, null) }
            } catch (_: Exception) {
                runOnUiThread { result.error("vault_error", null, null) }
            }
        }
    }

    @Deprecated("FlutterActivity forwards legacy activity results")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        when (requestCode) {
            OPEN_VIDEO -> handleOrdinaryPickResult(resultCode, data)
            IMPORT_VAULT_VIDEO -> handleVaultImportResult(resultCode, data)
            EXPORT_VAULT_VIDEO -> handleVaultExportResult(resultCode, data)
            DELETE_CONFIRM_SENDER -> {
                pendingDeleteApproved.set(resultCode == Activity.RESULT_OK)
                pendingDeleteLatch?.countDown()
            }
            else -> super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun handleOrdinaryPickResult(resultCode: Int, data: Intent?) {
        val reply = pendingPick ?: return
        val uris = linkedSetOf<Uri>()
        if (resultCode == Activity.RESULT_OK) {
            data?.data?.let { uris.add(it) }
            data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        worker.execute {
            val items = uris.filter { it.scheme == "content" }.mapNotNull { uri ->
                runCatching {
                    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
                    contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        mapOf(
                            "uri" to uri.toString(),
                            "name" to (cursor.getString(0) ?: "本地视频"),
                            "size" to if (cursor.isNull(1)) null else cursor.getLong(1)
                        )
                    }
                }.getOrNull()
            }
            runOnUiThread {
                if (pendingPick !== reply) return@runOnUiThread
                pendingPick = null
                if (uris.isNotEmpty() && items.isEmpty()) reply.error("unreadable", null, null)
                else reply.success(items)
            }
        }
    }

    private fun handleVaultImportResult(resultCode: Int, data: Intent?) {
        val req = pendingVaultImport ?: return
        pendingVaultImport = null
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (uri == null || uri.scheme != "content") {
            req.reply.success(null)
            return
        }
        val takeFlags = (data?.flags ?: 0) and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (takeFlags != 0) {
            runCatching { contentResolver.takePersistableUriPermission(uri, takeFlags) }
        }
        vaultWorker.execute {
            try {
                val (displayName, mime) = queryDisplayNameAndMime(uri)
                val ext = displayName.substringAfterLast('.', "").lowercase()
                val probe = extractInMemoryVideoProbe(uri)
                val stream = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("Cannot open selected video stream")
                val imported = stream.use { input ->
                    vaultManager.importCopyOnly(
                        sessionId = req.sessionId,
                        videoStream = input,
                        metadata = VprivWriteMeta(
                            originalName = displayName,
                            ext = ext,
                            mime = mime,
                            durationMs = probe.durationMs,
                            width = probe.width,
                            height = probe.height,
                            thumbnailMime = if (probe.thumbnailJpeg != null) "image/jpeg" else null
                        ),
                        thumbnailBytes = probe.thumbnailJpeg,
                        sourceUri = uri.toString()
                    )
                }
                val map = imported.toMap()
                runOnUiThread { req.reply.success(map) }
            } catch (_: SecurityException) {
                runOnUiThread { req.reply.error("locked", null, null) }
            } catch (_: Exception) {
                runOnUiThread { req.reply.error("import_failed", null, null) }
            }
        }
    }

    private fun handleVaultExportResult(resultCode: Int, data: Intent?) {
        val req = pendingVaultExport ?: return
        pendingVaultExport = null
        val targetUri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (targetUri == null || targetUri.scheme != "content") {
            req.reply.success(null)
            return
        }
        vaultWorker.execute {
            try {
                val res = vaultManager.exportDecrypted(
                    sessionId = req.sessionId,
                    itemId = req.itemId,
                    outputSupplier = {
                        contentResolver.openOutputStream(targetUri, "w")
                            ?: throw IllegalStateException("Cannot open export target")
                    },
                    readbackInputSupplier = {
                        runCatching { contentResolver.openInputStream(targetUri) }.getOrNull()
                    }
                )
                val map = res.toMap()
                runOnUiThread { req.reply.success(map) }
            } catch (e: SecurityException) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, targetUri) }
                runOnUiThread { req.reply.error("locked", null, null) }
            } catch (_: Exception) {
                runCatching { DocumentsContract.deleteDocument(contentResolver, targetUri) }
                runOnUiThread { req.reply.error("export_failed", null, null) }
            }
        }
    }

    private fun queryDisplayNameAndMime(uri: Uri): Pair<String, String> {
        var name = "私密视频.mp4"
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    name = c.getString(0) ?: name
                }
            }
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return name to mime
    }

    private data class InMemoryVideoProbe(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val thumbnailJpeg: ByteArray?
    )

    private fun extractInMemoryVideoProbe(uri: Uri): InMemoryVideoProbe {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val bitmap = retriever.getFrameAtTime(
                if (duration > 2000L) 1_000_000L else 0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            )
            val jpeg = bitmap?.let { bmp ->
                try {
                    val maxDim = 480
                    val scaled = if (bmp.width > maxDim || bmp.height > maxDim) {
                        val scale = maxDim.toFloat() / maxOf(bmp.width, bmp.height).toFloat()
                        Bitmap.createScaledBitmap(
                            bmp,
                            (bmp.width * scale).toInt().coerceAtLeast(1),
                            (bmp.height * scale).toInt().coerceAtLeast(1),
                            true
                        )
                    } else {
                        bmp
                    }
                    try {
                        ByteArrayOutputStream().use { out ->
                            scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
                            out.toByteArray()
                        }
                    } finally {
                        if (scaled !== bmp) scaled.recycle()
                    }
                } finally {
                    bmp.recycle()
                }
            }
            InMemoryVideoProbe(duration, width, height, jpeg)
        } catch (_: Exception) {
            InMemoryVideoProbe(0L, 0, 0, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun launchDeleteIntentSenderAndAwait(sender: IntentSender): Boolean {
        val latch = CountDownLatch(1)
        pendingDeleteApproved.set(false)
        pendingDeleteLatch = latch
        var launched = false
        runOnUiThread {
            try {
                startIntentSenderForResult(sender, DELETE_CONFIRM_SENDER, null, 0, 0, 0)
                launched = true
            } catch (_: Exception) {
                pendingDeleteApproved.set(false)
                latch.countDown()
            }
        }
        latch.await(120, TimeUnit.SECONDS)
        if (pendingDeleteLatch === latch) pendingDeleteLatch = null
        return launched && pendingDeleteApproved.get()
    }

    override fun onDestroy() {
        pendingPick = null
        pendingVaultImport = null
        pendingVaultExport = null
        pendingDeleteApproved.set(false)
        pendingDeleteLatch?.countDown()
        pendingDeleteLatch = null
        vaultEventsChannel = null
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenReceiverRegistered = false
        }
        if (::vaultManager.isInitialized) {
            runCatching { vaultManager.close() }
        }
        worker.shutdownNow()
        vaultWorker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val OPEN_VIDEO = 5018
        private const val IMPORT_VAULT_VIDEO = 5019
        private const val EXPORT_VAULT_VIDEO = 5020
        private const val DELETE_CONFIRM_SENDER = 5021
    }
}
