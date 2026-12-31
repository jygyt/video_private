package app.videoprivate.video_private

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import app.videoprivate.video_private.nas.NasProtocol
import app.videoprivate.video_private.nas.NasServerConfig
import app.videoprivate.video_private.nas.NasSubtitleRef
import app.videoprivate.video_private.nas.UntrustedCertificateException
import app.videoprivate.video_private.update.AppUpdateParser
import app.videoprivate.video_private.update.AppUpdater
import app.videoprivate.video_private.vault.AndroidBiometricGate
import app.videoprivate.video_private.vault.AndroidSourceFileAccessor
import app.videoprivate.video_private.vault.DebugCrashDiagnostics
import app.videoprivate.video_private.vault.DeleteStatus
import app.videoprivate.video_private.vault.ExternalFilePathGuard
import app.videoprivate.video_private.vault.ImportCheckResult
import app.videoprivate.video_private.vault.InvalidCurrentPasswordException
import app.videoprivate.video_private.vault.LocalFileSourceAccessor
import app.videoprivate.video_private.vault.LocalVideoScanner
import app.videoprivate.video_private.vault.M3u8Parser
import app.videoprivate.video_private.vault.M3u8PlaylistInputStream
import app.videoprivate.video_private.vault.ReturnedPickerResult
import app.videoprivate.video_private.vault.ScannedLocalMedia
import app.videoprivate.video_private.vault.ScannedMediaKind
import app.videoprivate.video_private.vault.SystemPickerRouter
import app.videoprivate.video_private.vault.UnlockOutcomeKind
import app.videoprivate.video_private.vault.VaultAppRuntime
import app.videoprivate.video_private.vault.VaultAppRuntimeHolder
import app.videoprivate.video_private.vault.VaultSessionManager
import app.videoprivate.video_private.vault.VprivWriteMeta
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : FlutterActivity() {
    private var pendingPick: MethodChannel.Result? = null
    private var pendingStorageAccess: MethodChannel.Result? = null
    @Volatile private var activeScanId: Int? = null
    private var pendingVaultImport: PendingImportRequest? = null
    private var restoredPickerId: String? = null
    private val returnedPicker = AtomicReference<ReturnedPickerResult?>(null)
    private var pendingVaultExport: PendingExportRequest? = null
    @Volatile private var pendingDeleteLatch: CountDownLatch? = null
    private val pendingDeleteApproved = AtomicBoolean(false)
    private val pendingSharedUris = mutableListOf<Uri>()
    private lateinit var runtime: VaultAppRuntimeHolder
    private val worker: ExecutorService get() = runtime.ioWorker
    private val vaultWorker: ExecutorService get() = runtime.vaultWorker
    private val vaultManager: VaultSessionManager get() = runtime.vaultManager
    private lateinit var sourceAccessor: AndroidSourceFileAccessor
    private val diagnostics: DebugCrashDiagnostics get() = runtime.diagnostics!!
    private var vaultEventsChannel: MethodChannel? = null
    private var updaterEventsChannel: MethodChannel? = null
    private lateinit var transfers: TransferUi
    private var screenReceiverRegistered = false
    private var updateReceiverRegistered = false
    private val updateDownloadActive = AtomicBoolean(false)

    private val updateInstallReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != AppUpdater.ACTION_INSTALL_RESULT) return
            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
            when (status) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (confirmIntent != null && !isFinishing && !isDestroyed) {
                        runCatching { startActivity(confirmIntent) }
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    runOnUiThread { updaterEventsChannel?.invokeMethod("install_status", "success") }
                }
                else -> {
                    runOnUiThread { updaterEventsChannel?.invokeMethod("install_status", "failed") }
                }
            }
        }
    }

    private class PendingImportRequest(
        val sessionId: String,
        val reply: MethodChannel.Result,
        var requestId: String? = null
    )

    private data class PendingExportRequest(
        val sessionId: String,
        val itemId: String,
        val reply: MethodChannel.Result
    )

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            interruptAndLock()
        }
    }

    private fun interruptAndLock() {
        activeScanId = null
        interruptTransfer()
        vaultWorker.execute {
            vaultManager.lock()
            runOnUiThread { vaultEventsChannel?.invokeMethod("screen_locked", null) }
        }
    }

    private fun interruptTransfer() {
        transfers.interrupt()
        pendingDeleteApproved.set(false)
        pendingDeleteLatch?.countDown()
    }

    override fun onResume() {
        super.onResume()
        if (::transfers.isInitialized) transfers.onResume()
    }

    override fun onPause() {
        if (::transfers.isInitialized) transfers.onPause()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        runtime = VaultAppRuntime.get(this)
        restoredPickerId = savedInstanceState?.getString(STATE_PICKER_ID)
        diagnostics.breadcrumb("ACTIVITY_CREATE savedState=${savedInstanceState != null}")
        sourceAccessor = AndroidSourceFileAccessor(this, ::launchDeleteIntentSenderAndAwait)
        super.onCreate(savedInstanceState)
        captureSharedIntent(intent)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(updateInstallReceiver, IntentFilter(AppUpdater.ACTION_INSTALL_RESULT), Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, filter)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(updateInstallReceiver, IntentFilter(AppUpdater.ACTION_INSTALL_RESULT))
        }
        screenReceiverRegistered = true
        updateReceiverRegistered = true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // No URI, filename, session ID or space identifier in Android saved state.
        (pendingVaultImport?.requestId ?: restoredPickerId)?.let { outState.putString(STATE_PICKER_ID, it) }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        flutterEngine.platformViewsController.registry.registerViewFactory(
            "vp/surface", MediaSurfaceFactory(messenger, vaultManager, diagnostics)
        )
        vaultEventsChannel = MethodChannel(messenger, "vp/vault_events")
        transfers = TransferUi(this, messenger, ::interruptAndLock) {
            diagnostics.breadcrumb("TRANSFER_SERVICE_UNAVAILABLE")
        }
        MethodChannel(messenger, "vp/vault").setMethodCallHandler { call, result ->
            handleVaultCall(call, result)
        }
        MethodChannel(messenger, "vp/scanner").setMethodCallHandler { call, result ->
            handleScannerCall(call, result)
        }
        MethodChannel(messenger, "vp/device").setMethodCallHandler { call, result ->
            handleDeviceCall(call, result)
        }
        MethodChannel(messenger, "vp/nas").setMethodCallHandler { call, result ->
            handleNasCall(call, result)
        }
        updaterEventsChannel = MethodChannel(messenger, "vp/updater_events")
        MethodChannel(messenger, "vp/updater").setMethodCallHandler { call, result ->
            handleUpdaterCall(call, result)
        }
        MethodChannel(messenger, "vp/files").setMethodCallHandler { call, result ->
            when {
                call.method != "pick" -> result.notImplemented()
                pendingPick != null -> result.error("busy", null, null)
                else -> {
                    pendingPick = result
                    val all = call.argument<Boolean>("all") == true
                    diagnostics.breadcrumb("PICK_LAUNCH all=$all")
                    val request = buildSafePickerIntent(all = all, allowMultiple = true, persistable = false)
                    try {
                        startActivityForResult(request, OPEN_VIDEO)
                    } catch (t: Throwable) {
                        diagnostics.recordThrowable("pick_launch", t)
                        pendingPick = null
                        result.error("unavailable", null, null)
                    }
                }
            }
        }
    }

    private fun handleScannerCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "permissionStatus" -> {
                val granted = hasFullStorageAccess()
                result.success(mapOf("hasAllFilesAccess" to granted, "sdkInt" to Build.VERSION.SDK_INT))
            }
            "requestAllFilesAccess" -> {
                if (hasFullStorageAccess()) {
                    result.success(true)
                    return
                }
                if (pendingStorageAccess != null) {
                    result.error("busy", null, null)
                    return
                }
                pendingStorageAccess = result
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        try {
                            startActivityForResult(intent, REQ_STORAGE_SETTINGS)
                        } catch (_: Exception) {
                            startActivityForResult(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQ_STORAGE_SETTINGS)
                        }
                    } else {
                        requestPermissions(
                            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                            REQ_LEGACY_STORAGE
                        )
                    }
                } catch (_: Exception) {
                    pendingStorageAccess = null
                    result.error("unavailable", null, null)
                }
            }
            "cancelScan" -> {
                if (activeScanId == call.argument<Int>("requestId")) activeScanId = null
                result.success(null)
            }
            "scanLocalVideos" -> {
                if (!hasFullStorageAccess()) {
                    diagnostics.breadcrumb("SCANNER_NO_PERM")
                    result.error("permission_denied", null, null)
                    return
                }
                val requestId = call.argument<Int>("requestId")
                if (requestId == null) {
                    result.error("invalid_argument", null, null)
                    return
                }
                val folder = call.argument<String>("folder")
                activeScanId = requestId
                diagnostics.breadcrumb("SCANNER_START id=$requestId folderMode=${folder != null}")
                val cancelled = { activeScanId != requestId }
                vaultWorker.execute {
                    try {
                        val root = Environment.getExternalStorageDirectory()
                        val listing = if (folder == null) {
                            val scanned = LocalVideoScanner.scan(root, cancelled = cancelled)
                            val merged = mergeWithMediaStoreVideos(root, scanned, cancelled)
                            LocalVideoScanner.Listing(emptyList(), merged)
                        } else {
                            LocalVideoScanner.listFolder(root, folder, cancelled)
                        }
                        val rows = listing.items.map {
                            if (cancelled()) throw CancellationException()
                            it.toMap()
                        }
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            if (cancelled()) {
                                result.error("cancelled", null, null)
                                return@runOnUiThread
                            }
                            activeScanId = null
                            diagnostics.breadcrumb("SCANNER_DONE id=$requestId count=${rows.size}")
                            result.success(mapOf("items" to rows, "folders" to listing.folders))
                        }
                    } catch (e: Exception) {
                        val stopped = e is CancellationException || cancelled()
                        if (stopped) diagnostics.breadcrumb("SCANNER_CANCEL id=$requestId")
                        else diagnostics.recordThrowable("scanner_scan", e)
                        runOnUiThread {
                            if (activeScanId == requestId) activeScanId = null
                            if (!isDestroyed) result.error(if (stopped) "cancelled" else "scan_failed", null, null)
                        }
                    }
                }
            }
            "importScannedItems" -> {
                val sessionId = call.argument<String>("sessionId") ?: ""
                val rawItems = call.argument<List<Map<String, Any?>>>("items").orEmpty()
                val deleteAfterVerify = call.argument<Boolean>("deleteAfterVerify") == true
                if (!vaultManager.isSessionValid(sessionId)) {
                    result.error("locked", null, null)
                    return
                }
                vaultWorker.execute {
                    var importedCount = 0
                    var skippedCount = 0
                    var failedCount = 0
                    var deletedCount = 0
                    var keptCount = 0
                    var vendorShadowCount = 0
                    diagnostics.breadcrumb("BATCH_IMPORT_START count=${rawItems.size}")
                    try {
                        transfers.begin(sessionId, rawItems.size, deleteAfterVerify).use { job ->
                            for ((index, row) in rawItems.withIndex()) {
                                if (index > 0) job.prepare(index + 1)
                                if (!vaultManager.isSessionValid(sessionId)) {
                                    runOnUiThread { result.error("locked", null, null) }
                                    return@execute
                                }
                                val path = row["path"] as? String ?: continue
                                val kind = row["kind"] as? String ?: "single_file"
                                val displayName = row["name"] as? String ?: File(path).name
                                val ext = (row["ext"] as? String).orEmpty()
                                val mime = (row["mime"] as? String).orEmpty()
                                val durationMs = (row["durationMs"] as? Number)?.toLong() ?: 0L
                                val file = File(path)
                                if (!hasFullStorageAccess() || !ExternalFilePathGuard.isAllowedExternalFile(
                                        file, Environment.getExternalStorageDirectory(), noBackupFilesDir
                                    )
                                ) {
                                    failedCount++
                                    continue
                                }
                                try {
                                    val checkResult = if (kind == "m3u8_bundle") {
                                        val parsed = M3u8Parser.parseLocalPlaylist(file)
                                            ?: throw IllegalStateException("Invalid M3U8 bundle")
                                        val probe = parsed.segments.firstOrNull()?.let { firstSeg ->
                                            if (firstSeg.keyFile == null) extractInMemoryFileProbe(firstSeg.file) else null
                                        }
                                        val finalName = if (displayName.endsWith(".ts", ignoreCase = true)) {
                                            displayName
                                        } else {
                                            "$displayName.ts"
                                        }
                                        M3u8PlaylistInputStream(parsed).use { stream ->
                                            vaultManager.importCopyOnlyChecked(
                                                sessionId = sessionId,
                                                videoStream = stream,
                                                metadata = VprivWriteMeta(
                                                    originalName = finalName,
                                                    ext = "ts",
                                                    mime = "video/mp2t",
                                                    durationMs = parsed.totalDurationMs.takeIf { it > 0L }
                                                        ?: (probe?.durationMs ?: durationMs),
                                                    width = probe?.width ?: 0,
                                                    height = probe?.height ?: 0,
                                                    thumbnailMime = if (probe?.thumbnailJpeg != null) "image/jpeg" else null
                                                ),
                                                thumbnailBytes = probe?.thumbnailJpeg,
                                                sourceUri = "${LocalFileSourceAccessor.SCHEME_M3U8}${file.canonicalPath}",
                                                skipIfDuplicate = true,
                                                expectedSize = parsed.totalSizeBytes.takeUnless { parsed.hasAes128Key },
                                                onProgress = job::report
                                            )
                                        }
                                    } else {
                                        val originalLength = file.length()
                                        val probe = extractInMemoryFileProbe(file)
                                        val resolvedExt = ext.ifBlank { file.extension.lowercase() }
                                        val resolvedMime = mime.ifBlank { LocalVideoScanner.mimeForExt(resolvedExt) }
                                        FileInputStream(file).use { stream ->
                                            vaultManager.importCopyOnlyChecked(
                                                sessionId = sessionId,
                                                videoStream = stream,
                                                metadata = VprivWriteMeta(
                                                    originalName = displayName,
                                                    ext = resolvedExt,
                                                    mime = resolvedMime,
                                                    durationMs = probe.durationMs,
                                                    width = probe.width,
                                                    height = probe.height,
                                                    thumbnailMime = if (probe.thumbnailJpeg != null) "image/jpeg" else null
                                                ),
                                                thumbnailBytes = probe.thumbnailJpeg,
                                                sourceUri = "${LocalFileSourceAccessor.SCHEME_FILE}${file.canonicalPath}",
                                                skipIfDuplicate = true,
                                                expectedSize = originalLength,
                                                onProgress = job::report
                                            )
                                        }
                                    }
                                    if (checkResult.duplicateSkipped) {
                                        // Spec §5.3.2 #4 / I05: never delete original when skipped as duplicate!
                                        skippedCount++
                                        keptCount++
                                    } else {
                                        importedCount++
                                        if (deleteAfterVerify) {
                                            val del = vaultManager.deleteOriginalVerified(
                                                sessionId,
                                                checkResult.record.id,
                                                sourceAccessor,
                                                job::report
                                            )
                                            if (del.deleteStatus == DeleteStatus.DELETED) {
                                                deletedCount++
                                                if (del.reason == "deleted_vendor_recycle_shadow") vendorShadowCount++
                                            } else {
                                                keptCount++
                                            }
                                        } else {
                                            keptCount++
                                        }
                                    }
                                } catch (_: SecurityException) {
                                    runOnUiThread { result.error("locked", null, null) }
                                    return@execute
                                } catch (_: Exception) {
                                    failedCount++
                                }
                            }
                            if (!vaultManager.isSessionValid(sessionId)) {
                                runOnUiThread { result.error("locked", null, null) }
                                return@execute
                            }
                        }
                        val summary = mapOf(
                            "imported" to importedCount,
                            "skipped" to skippedCount,
                            "failed" to failedCount,
                            "deleted" to deletedCount,
                            "kept" to keptCount,
                            "vendorShadow" to vendorShadowCount
                        )
                        diagnostics.breadcrumb("BATCH_IMPORT_DONE imported=$importedCount skipped=$skippedCount failed=$failedCount")
                        runOnUiThread { result.success(summary) }
                    } catch (_: Throwable) {
                        runOnUiThread { result.error("import_failed", null, null) }
                    }
                }
            }
            else -> result.notImplemented()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_LEGACY_STORAGE) completeStorageAccessRequest()
        else super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun completeStorageAccessRequest() {
        val reply = pendingStorageAccess ?: return
        pendingStorageAccess = null
        reply.success(hasFullStorageAccess())
    }

    private fun hasFullStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun mergeWithMediaStoreVideos(
        root: File,
        fsItems: List<ScannedLocalMedia>,
        cancelled: () -> Boolean
    ): List<ScannedLocalMedia> {
        val byPath = LinkedHashMap<String, ScannedLocalMedia>(fsItems.size + 64)
        for (item in fsItems) byPath[item.path] = item
        val rootPath = runCatching { root.canonicalPath }.getOrDefault(root.path).trimEnd('/')
        val cols = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.Video.VideoColumns.DURATION,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE
        )
        runCatching {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                cols,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    if (cancelled()) throw CancellationException()
                    val path = c.getString(0) ?: continue
                    if (path in byPath) continue
                    val f = File(path)
                    if (!f.isFile) continue
                    val ext = f.extension.lowercase()
                    if (ext == "ts" && f.parentFile?.name?.lowercase()?.contains("m3u8") == true) continue
                    val size = c.getLong(2).takeIf { it > 0L } ?: f.length()
                    if (size <= 0L) continue
                    val duration = c.getLong(3).coerceAtLeast(0L)
                    val modifiedMs = (c.getLong(4) * 1000L).takeIf { it > 0L } ?: f.lastModified()
                    val mime = c.getString(5)?.takeIf { it.isNotBlank() } ?: LocalVideoScanner.mimeForExt(ext)
                    val relDir = f.parentFile?.path
                        ?.removePrefix(rootPath)
                        ?.trimStart('/')
                        .orEmpty()
                    val isBrowser = relDir.lowercase().let {
                        it.contains("download") || it.contains("quark") || it.contains("browser") || it.contains("m3u8")
                    }
                    byPath[path] = ScannedLocalMedia(
                        path = path,
                        displayName = c.getString(1)?.takeIf { it.isNotBlank() } ?: f.name,
                        folderLabel = relDir,
                        ext = ext.ifEmpty { "mp4" },
                        mime = mime,
                        kind = ScannedMediaKind.SINGLE_FILE,
                        sizeBytes = size,
                        durationMs = duration,
                        segmentCount = 1,
                        isBrowserDownload = isBrowser,
                        lastModifiedMs = modifiedMs
                    )
                }
            }
        }
        return byPath.values.sortedByDescending { it.lastModifiedMs }
    }

    private fun extractInMemoryFileProbe(file: File) = probeVideo { it.setDataSource(file.absolutePath) }

    private fun extractInMemoryVideoProbe(uri: Uri) = probeVideo { it.setDataSource(this, uri) }

    private fun probeVideo(setSource: (MediaMetadataRetriever) -> Unit): InMemoryVideoProbe {
        val retriever = MediaMetadataRetriever()
        return try {
            setSource(retriever)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val time = if (duration > 2000L) 1_000_000L else 0L
            val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            val jpeg = runCatching {
                val bitmap = when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 ->
                        retriever.getScaledFrameAtTime(time, option, 480, 480)
                    width in 1..1280 && height in 1..1280 -> retriever.getFrameAtTime(time, option)
                    else -> null
                }
                bitmap?.let { compressThumbnailBitmap(it) }
            }.getOrNull()
            InMemoryVideoProbe(duration, width, height, jpeg)
        } catch (_: Exception) {
            InMemoryVideoProbe(0L, 0, 0, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun compressThumbnailBitmap(bmp: Bitmap): ByteArray? = try {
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

    private fun handleVaultCall(call: MethodCall, result: MethodChannel.Result) {
        if (call.method == "lock") interruptTransfer()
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
                val req = PendingImportRequest(sessionId, result)
                pendingVaultImport = req
                vaultWorker.execute {
                    try {
                        val requestId = vaultManager.beginPickerImport(sessionId)
                        runOnUiThread {
                            if (pendingVaultImport !== req || isFinishing || isDestroyed) return@runOnUiThread
                            req.requestId = requestId
                            launchVaultPicker(req, all)
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            if (pendingVaultImport !== req) return@runOnUiThread
                            pendingVaultImport = null
                            result.error(if (e is SecurityException) "locked" else "vault_error", null, null)
                        }
                    }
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
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            SystemPickerRouter.shouldAvoidDocumentsUi(Build.BRAND, Build.MANUFACTURER)
                        ) {
                            exportDirectToDownloads(sessionId, itemId, safeName, mime, result)
                            return@execute
                        }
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
                    "biometricStatus" -> {
                        val gate = AndroidBiometricGate(noBackupFilesDir)
                        val available = gate.isAvailable(this@MainActivity)
                        val enabled = gate.isEnabled(this@MainActivity)
                        runOnUiThread {
                            result.success(mapOf("available" to available, "enabled" to enabled))
                        }
                    }
                    "enableBiometric" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val payload = vaultManager.exportActiveBiometricPayload(sessionId)
                        val gate = AndroidBiometricGate(noBackupFilesDir)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) {
                                payload.wipe()
                                result.error("biometric_cancelled", null, null)
                                return@runOnUiThread
                            }
                            gate.authenticateAndWrap(this@MainActivity, payload) { res ->
                                res.fold(
                                    onSuccess = { result.success(true) },
                                    onFailure = { err ->
                                        val code = err.message?.takeIf { it.startsWith("biometric_") }
                                            ?: "biometric_error"
                                        result.error(code, null, null)
                                    }
                                )
                            }
                        }
                    }
                    "disableBiometric" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        if (!vaultManager.isSessionValid(sessionId)) throw SecurityException("Locked")
                        AndroidBiometricGate(noBackupFilesDir).clearAll()
                        runOnUiThread { result.success(true) }
                    }
                    "unlockWithBiometric" -> {
                        val gate = AndroidBiometricGate(noBackupFilesDir)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) {
                                result.error("biometric_cancelled", null, null)
                                return@runOnUiThread
                            }
                            gate.authenticateAndUnwrap(this@MainActivity) { res ->
                                res.fold(
                                    onSuccess = { payload ->
                                        vaultWorker.execute {
                                            try {
                                                val snap = vaultManager.activateBiometricSlot(payload).toMap()
                                                runOnUiThread { result.success(snap) }
                                            } catch (_: Exception) {
                                                payload.wipe()
                                                gate.clearAll()
                                                runOnUiThread { result.error("biometric_invalidated", null, null) }
                                            }
                                        }
                                    },
                                    onFailure = { err ->
                                        val code = err.message?.takeIf { it.startsWith("biometric_") }
                                            ?: "biometric_error"
                                        result.error(code, null, null)
                                    }
                                )
                            }
                        }
                    }
                    "pickerRecovery" -> {
                        val sid = call.argument<String>("sessionId").orEmpty()
                        val recovery = vaultManager.pickerRecovery(sid, returnedPicker.get())
                        runOnUiThread {
                            result.success(recovery?.let {
                                mapOf("requestId" to it.requestId, "canResume" to it.canResume)
                            })
                        }
                    }
                    "resolvePickerRecovery" -> {
                        val sid = call.argument<String>("sessionId").orEmpty()
                        val requestId = call.argument<String>("requestId").orEmpty()
                        val resume = call.argument<Boolean>("resume") == true
                        val selection = returnedPicker.get()?.takeIf { it.requestId == requestId }
                        val uri = vaultManager.finishPickerImport(
                            sid, requestId, if (resume) checkNotNull(selection) else null
                        )
                        if (selection != null) returnedPicker.compareAndSet(selection, null)
                        if (uri == null) {
                            runOnUiThread { result.success(false) }
                            return@execute
                        }
                        try {
                            val imported = transfers.begin(sid).use { job ->
                                importPickedVideo(sid, Uri.parse(uri), copyOnly = true, job = job)
                            }
                            diagnostics.breadcrumb("PICKER_RECOVERY_DONE duplicate=${imported.duplicateSkipped}")
                            runOnUiThread { result.success(!imported.duplicateSkipped) }
                        } catch (e: Exception) {
                            val code = when {
                                !vaultManager.isSessionValid(sid) -> "locked"
                                e is SecurityException || e is java.io.FileNotFoundException -> "unreadable"
                                else -> "import_failed"
                            }
                            diagnostics.breadcrumb("PICKER_RECOVERY_FAILED code=$code")
                            runOnUiThread { result.error(code, null, null) }
                        }
                    }
                    "listItems" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val rows = vaultManager.listVaultItems(sessionId).map { it.toMap() }
                        runOnUiThread { result.success(rows) }
                    }
                    "renameVaultItem" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemId = call.argument<String>("itemId") ?: ""
                        val newName = call.argument<String>("newName") ?: ""
                        val updated = vaultManager.renameVaultItem(sessionId, itemId, newName).toMap()
                        runOnUiThread { result.success(updated) }
                    }
                    "deleteVaultItems" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemIds = call.argument<List<String>>("itemIds").orEmpty()
                        val deleted = vaultManager.deleteVaultItems(sessionId, itemIds)
                        runOnUiThread { result.success(deleted) }
                    }
                    "listVaultFolders" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val folders = vaultManager.listVaultFolders(sessionId)
                        runOnUiThread { result.success(folders) }
                    }
                    "createVaultFolder" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val name = call.argument<String>("name") ?: ""
                        val folders = vaultManager.createVaultFolder(sessionId, name)
                        runOnUiThread { result.success(folders) }
                    }
                    "renameVaultFolder" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val oldName = call.argument<String>("oldName") ?: ""
                        val newName = call.argument<String>("newName") ?: ""
                        val folders = vaultManager.renameVaultFolder(sessionId, oldName, newName)
                        runOnUiThread { result.success(folders) }
                    }
                    "deleteVaultFolder" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val name = call.argument<String>("name") ?: ""
                        val folders = vaultManager.deleteVaultFolder(sessionId, name)
                        runOnUiThread { result.success(folders) }
                    }
                    "moveVaultItemsToFolder" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val itemIds = call.argument<List<String>>("itemIds").orEmpty()
                        val folderName = call.argument<String>("folderName") ?: ""
                        val moved = vaultManager.moveVaultItemsToFolder(sessionId, itemIds, folderName)
                        runOnUiThread { result.success(moved) }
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
                        val outcome = transfers.begin(sessionId).use { job ->
                            vaultManager.deleteOriginalVerified(sessionId, itemId, sourceAccessor, job::report).toMap()
                        }
                        runOnUiThread { result.success(outcome) }
                    }
                    "reconcilePendingDeleteRequests" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val list = vaultManager.reconcilePendingDeleteRequests(sessionId, sourceAccessor)
                            .map { it.toMap() }
                        runOnUiThread { result.success(list) }
                    }
                    "readDebugCrash" -> {
                        val manual = call.argument<Boolean>("manual") == true
                        val text = if (manual) {
                            diagnostics.readManualDiagnosticDump()
                        } else {
                            diagnostics.readAutoCrashReport()
                        }
                        runOnUiThread { result.success(text) }
                    }
                    "debugBreadcrumb" -> {
                        val tag = call.argument<String>("tag") ?: ""
                        if (tag.isNotEmpty()) diagnostics.breadcrumb(tag)
                        runOnUiThread { result.success(null) }
                    }
                    "configureDecoyPassword" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val realPwd = (call.argument<String>("realPassword") ?: "").toCharArray()
                        val decoyPwd = (call.argument<String>("decoyPassword") ?: "").toCharArray()
                        val map = vaultManager.configureDecoyPassword(sessionId, realPwd, decoyPwd).toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "disableDecoySpace" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val realPwd = (call.argument<String>("realPassword") ?: "").toCharArray()
                        val map = vaultManager.disableDecoySpace(sessionId, realPwd).toMap()
                        runOnUiThread { result.success(map) }
                    }
                    "pendingShareCount" -> {
                        val count = synchronized(pendingSharedUris) { pendingSharedUris.size }
                        runOnUiThread { result.success(count) }
                    }
                    "dismissPendingShares" -> {
                        synchronized(pendingSharedUris) { pendingSharedUris.clear() }
                        runOnUiThread { result.success(null) }
                    }
                    "importPendingShares" -> {
                        val sessionId = call.argument<String>("sessionId") ?: ""
                        val uris = synchronized(pendingSharedUris) {
                            val copy = pendingSharedUris.toList()
                            pendingSharedUris.clear()
                            copy
                        }
                        var imported = 0
                        var skipped = 0
                        var failed = 0
                        transfers.begin(sessionId, uris.size).use { job ->
                            for ((index, uri) in uris.withIndex()) {
                                if (index > 0) job.prepare(index + 1)
                                try {
                                    val res = importPickedVideo(sessionId, uri, copyOnly = true, job = job)
                                    if (res.duplicateSkipped) skipped++ else imported++
                                } catch (_: Exception) {
                                    if (!vaultManager.isSessionValid(sessionId)) throw SecurityException()
                                    failed++
                                }
                            }
                            if (!vaultManager.isSessionValid(sessionId)) throw SecurityException()
                        }
                        runOnUiThread {
                            result.success(mapOf("imported" to imported, "skipped" to skipped, "failed" to failed))
                        }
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
        try {
            diagnostics.breadcrumb("ACTIVITY_RESULT req=$requestCode res=$resultCode")
            when (requestCode) {
                REQ_STORAGE_SETTINGS -> completeStorageAccessRequest()
                OPEN_VIDEO -> handleOrdinaryPickResult(resultCode, data)
                IMPORT_VAULT_VIDEO -> handleVaultImportResult(resultCode, data)
                EXPORT_VAULT_VIDEO -> handleVaultExportResult(resultCode, data)
                DELETE_CONFIRM_SENDER -> {
                    pendingDeleteApproved.set(resultCode == Activity.RESULT_OK)
                    pendingDeleteLatch?.countDown()
                }
                else -> super.onActivityResult(requestCode, resultCode, data)
            }
        } catch (t: Throwable) {
            diagnostics.recordThrowable("onActivityResult_$requestCode", t)
            pendingPick?.let { p ->
                pendingPick = null
                runCatching { p.error("picker_failed", null, null) }
            }
            pendingVaultImport?.let { imp ->
                pendingVaultImport = null
                runCatching { imp.reply.error("import_failed", null, null) }
            }
            pendingVaultExport?.let { exp ->
                pendingVaultExport = null
                runCatching { exp.reply.error("export_failed", null, null) }
            }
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
                    var displayName: String? = null
                    var fileSize: Long? = null
                    runCatching {
                        contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) displayName = cursor.getString(nameIdx)
                                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) fileSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                    val fallbackName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "本地视频"
                    mapOf(
                        "uri" to uri.toString(),
                        "name" to (displayName?.ifBlank { null } ?: fallbackName),
                        "size" to fileSize
                    )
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

    private fun buildSafePickerIntent(all: Boolean, allowMultiple: Boolean, persistable: Boolean): Intent {
        val mime = if (all) "*/*" else "video/*"
        if (SystemPickerRouter.shouldAvoidDocumentsUi(Build.BRAND, Build.MANUFACTURER)) {
            val probe = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mime
            }
            val resolved = runCatching {
                packageManager.queryIntentActivities(probe, 0)
                    .mapNotNull { it.activityInfo?.packageName }
            }.getOrDefault(emptyList())
            val safePackages = SystemPickerRouter.selectSafePackages(resolved, all = all)
            if (safePackages.isNotEmpty()) {
                fun makeTargeted(pkg: String) = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mime
                    setPackage(pkg)
                    if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                if (safePackages.size == 1) {
                    return makeTargeted(safePackages.first())
                }
                val primary = makeTargeted(safePackages.first())
                val extras = safePackages.drop(1).map { makeTargeted(it) }.toTypedArray()
                return Intent.createChooser(primary, if (all) "选择文件" else "选择视频").apply {
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, extras)
                }
            }
        }
        return Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (persistable) {
                flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            }
            addFlags(flags)
        }
    }

    private fun exportDirectToDownloads(
        sessionId: String,
        itemId: String,
        safeName: String,
        mime: String,
        result: MethodChannel.Result
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runOnUiThread { result.error("export_failed", null, null) }
            return
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/VideoPrivateExport")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val targetUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (targetUri == null) {
            runOnUiThread { result.error("export_failed", null, null) }
            return
        }
        try {
            val res = transfers.begin(sessionId).use { job ->
                vaultManager.exportDecrypted(
                    sessionId = sessionId,
                    itemId = itemId,
                    outputSupplier = {
                        contentResolver.openOutputStream(targetUri, "w")
                            ?: throw IllegalStateException("Cannot open export target")
                    },
                    readbackInputSupplier = {
                        runCatching { contentResolver.openInputStream(targetUri) }.getOrNull()
                    },
                    onProgress = job::report
                )
            }
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(targetUri, publish, null, null)
            val map = res.toMap()
            runOnUiThread { result.success(map) }
        } catch (e: SecurityException) {
            runCatching { contentResolver.delete(targetUri, null, null) }
            runOnUiThread { result.error("locked", null, null) }
        } catch (_: Exception) {
            runCatching { contentResolver.delete(targetUri, null, null) }
            runOnUiThread { result.error("export_failed", null, null) }
        }
    }

    private fun launchVaultPicker(req: PendingImportRequest, all: Boolean) {
        if (!vaultManager.isSessionValid(req.sessionId)) {
            pendingVaultImport = null
            req.reply.error("locked", null, null)
            return
        }
        val intent = buildSafePickerIntent(all = all, allowMultiple = false, persistable = true)
        try {
            diagnostics.breadcrumb("VAULT_IMPORT_LAUNCH all=$all")
            startActivityForResult(intent, IMPORT_VAULT_VIDEO)
        } catch (e: Exception) {
            diagnostics.recordThrowable("vault_import_launch", e)
            pendingVaultImport = null
            vaultWorker.execute {
                runCatching { vaultManager.finishPickerImport(req.sessionId, checkNotNull(req.requestId)) }
                runOnUiThread { req.reply.error("unavailable", null, null) }
            }
        }
    }

    private fun handleVaultImportResult(resultCode: Int, data: Intent?) {
        val req = pendingVaultImport
        val requestId = req?.requestId ?: restoredPickerId ?: return
        pendingVaultImport = null
        restoredPickerId = null
        val pickedUri = data?.data
            ?: data?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        val uri = pickedUri?.takeIf {
            resultCode == Activity.RESULT_OK && it.scheme == "content" && !it.authority.isNullOrEmpty()
        }
        if (req == null || !vaultManager.isSessionValid(req.sessionId)) {
            // The originating Flutter engine or session is gone. Never access the
            // provider here. Wait for matching-space unlock and a fresh confirmation.
            returnedPicker.set(ReturnedPickerResult(requestId, uri?.toString()))
            diagnostics.breadcrumb("PICKER_RESULT_DEFERRED hasSelection=${uri != null}")
            req?.reply?.success(null)
            return
        }
        val takeFlags = (data?.flags ?: 0) and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        vaultWorker.execute {
            try {
                vaultManager.finishPickerImport(req.sessionId, requestId)
                if (uri == null) {
                    runOnUiThread { req.reply.success(null) }
                    return@execute
                }
                if (takeFlags != 0) {
                    runCatching { contentResolver.takePersistableUriPermission(uri, takeFlags) }
                }
                val map = transfers.begin(req.sessionId).use { job ->
                    importPickedVideo(req.sessionId, uri, copyOnly = false, job = job).record.toMap()
                }
                runOnUiThread { req.reply.success(map) }
            } catch (_: Exception) {
                val code = if (vaultManager.isSessionValid(req.sessionId)) "import_failed" else "locked"
                runOnUiThread { req.reply.error(code, null, null) }
            }
        }
    }

    private fun importPickedVideo(
        sessionId: String, uri: Uri, copyOnly: Boolean, job: TransferUi.Job
    ): ImportCheckResult {
        if (!vaultManager.isSessionValid(sessionId)) throw SecurityException()
        val (displayName, mime, size) = querySourceInfo(uri)
        val probe = extractInMemoryVideoProbe(uri)
        val stream = contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
        return stream.use { input ->
            vaultManager.importCopyOnlyChecked(
                sessionId = sessionId,
                videoStream = input,
                metadata = VprivWriteMeta(
                    originalName = displayName,
                    ext = displayName.substringAfterLast('.', "").lowercase(),
                    mime = mime,
                    durationMs = probe.durationMs,
                    width = probe.width,
                    height = probe.height,
                    thumbnailMime = if (probe.thumbnailJpeg != null) "image/jpeg" else null
                ),
                thumbnailBytes = probe.thumbnailJpeg,
                // Recovered results and read-only shares never grant source deletion.
                sourceUri = if (copyOnly) null else uri.toString(),
                skipIfDuplicate = copyOnly,
                expectedSize = size,
                onProgress = job::report
            )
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
                val res = transfers.begin(req.sessionId).use { job ->
                    vaultManager.exportDecrypted(
                        sessionId = req.sessionId,
                        itemId = req.itemId,
                        outputSupplier = {
                            contentResolver.openOutputStream(targetUri, "w")
                                ?: throw IllegalStateException("Cannot open export target")
                        },
                        readbackInputSupplier = {
                            runCatching { contentResolver.openInputStream(targetUri) }.getOrNull()
                        },
                        onProgress = job::report
                    )
                }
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

    private data class SourceInfo(val name: String, val mime: String, val size: Long?)

    private fun querySourceInfo(uri: Uri): SourceInfo {
        var name = "私密视频.mp4"
        var size: Long? = null
        runCatching {
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            contentResolver.query(uri, columns, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0 && !c.isNull(nameCol)) name = c.getString(nameCol) ?: name
                    if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol).takeIf { it > 0 }
                }
            }
        }
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        return SourceInfo(name, mime, size)
    }

    private data class InMemoryVideoProbe(
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val thumbnailJpeg: ByteArray?
    )

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureSharedIntent(intent)
    }

    private fun captureSharedIntent(intent: Intent?) {
        if (intent == null) return
        val incoming = linkedSetOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null && uri.scheme == "content") incoming.add(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.filter { it.scheme == "content" }?.forEach { incoming.add(it) }
            }
            Intent.ACTION_VIEW -> {
                val uri = intent.data
                if (uri != null && uri.scheme == "content") incoming.add(uri)
            }
        }
        if (incoming.isEmpty()) return
        val total = synchronized(pendingSharedUris) {
            pendingSharedUris.clear()
            pendingSharedUris.addAll(incoming)
            pendingSharedUris.size
        }
        // Only emit count; never read or expose shared filenames before unlock!
        runOnUiThread {
            vaultEventsChannel?.invokeMethod("pending_share", total)
        }
    }

    private fun handleDeviceCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            when (call.method) {
                "getVolume" -> {
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    result.success(cur.toDouble() / max.toDouble())
                }
                "setVolume" -> {
                    val value = ((call.arguments as? Number)?.toDouble() ?: 0.5).coerceIn(0.0, 1.0)
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = (value * max).toInt().coerceIn(0, max)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                    result.success(target.toDouble() / max.toDouble())
                }
                "getBrightness" -> {
                    val lp = window.attributes
                    val value = if (lp.screenBrightness < 0f) 0.5 else lp.screenBrightness.toDouble()
                    result.success(value.coerceIn(0.0, 1.0))
                }
                "setBrightness" -> {
                    val raw = (call.arguments as? Number)?.toFloat() ?: -1f
                    val lp = window.attributes
                    lp.screenBrightness = if (raw < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else raw.coerceIn(0.01f, 1f)
                    window.attributes = lp
                    result.success(null)
                }
                "enterPictureInPicture" -> {
                    val allowPip = (call.arguments as? Map<*, *>)?.get("allowPip") == true
                    if (!allowPip) {
                        result.success(false)
                        return
                    }
                    val ok = runCatching {
                        enterPictureInPictureMode(PictureInPictureParams.Builder().build())
                        true
                    }.getOrDefault(false)
                    result.success(ok)
                }
                else -> result.notImplemented()
            }
        } catch (_: Throwable) {
            result.success(null)
        }
    }

    private fun handleNasCall(call: MethodCall, result: MethodChannel.Result) {
        vaultWorker.execute {
            try {
                when (call.method) {
                    "listServers" -> {
                        val sid = call.argument<String>("sessionId") ?: ""
                        val list = vaultManager.listNasServers(sid).map { it.toSafeMap() }
                        runOnUiThread { result.success(list) }
                    }
                    "saveServer" -> {
                        val sid = call.argument<String>("sessionId") ?: ""
                        val server = NasServerConfig(
                            id = call.argument<String>("id") ?: "",
                            name = call.argument<String>("name") ?: "",
                            protocol = NasProtocol.fromString(call.argument<String>("protocol")),
                            baseUrl = call.argument<String>("baseUrl") ?: "",
                            shareName = call.argument<String>("shareName") ?: "",
                            domain = call.argument<String>("domain") ?: "",
                            username = call.argument<String>("username") ?: "",
                            password = call.argument<String>("password") ?: "",
                            allowPlaintextNoAuth = call.argument<Boolean>("allowPlaintextNoAuth") == true,
                            trustedCertSha256 = call.argument<String>("trustedCertSha256")
                        )
                        val saved = vaultManager.saveNasServer(sid, server).toSafeMap()
                        runOnUiThread { result.success(saved) }
                    }
                    "deleteServer" -> {
                        val sid = call.argument<String>("sessionId") ?: ""
                        val serverId = call.argument<String>("serverId") ?: ""
                        vaultManager.deleteNasServer(sid, serverId)
                        runOnUiThread { result.success(null) }
                    }
                    "browse" -> {
                        val sid = call.argument<String>("sessionId") ?: ""
                        val serverId = call.argument<String>("serverId") ?: ""
                        val subPath = call.argument<String>("subPath") ?: ""
                        val entries = vaultManager.browseNasDirectory(sid, serverId, subPath)
                            .map { it.toMap() }
                        runOnUiThread { result.success(entries) }
                    }
                    "createPlaybackGrant" -> {
                        val sid = call.argument<String>("sessionId") ?: ""
                        val serverId = call.argument<String>("serverId") ?: ""
                        val remotePath = call.argument<String>("remotePath") ?: ""
                        val displayName = call.argument<String>("name") ?: "NAS 视频"
                        val mime = call.argument<String>("mime") ?: "application/octet-stream"
                        val rawSubs = call.argument<List<Map<String, Any?>>>("subtitles").orEmpty()
                        val subs = rawSubs.mapNotNull { row ->
                            val p = row["path"] as? String ?: return@mapNotNull null
                            val n = row["name"] as? String ?: "字幕"
                            val f = row["format"] as? String ?: "srt"
                            NasSubtitleRef(p, n, f)
                        }
                        val grant = vaultManager.createNasPlaybackGrant(
                            sid,
                            serverId,
                            remotePath,
                            displayName,
                            mime,
                            subs
                        ).toMap()
                        runOnUiThread { result.success(grant) }
                    }
                    else -> runOnUiThread { result.notImplemented() }
                }
            } catch (t: Throwable) {
                val cert = UntrustedCertificateException.findInCauseChain(t)
                when {
                    cert != null -> runOnUiThread { result.error("untrusted_cert", cert.certSha256Hex, null) }
                    t is SecurityException -> runOnUiThread { result.error("locked", null, null) }
                    t is IllegalArgumentException -> runOnUiThread { result.error("invalid_argument", t.message, null) }
                    else -> runOnUiThread { result.error("nas_error", null, null) }
                }
            }
        }
    }

    private fun handleUpdaterCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getVersionInfo" -> {
                val (vName, vCode) = AppUpdater.getInstalledVersion(this)
                result.success(
                    mapOf(
                        "versionName" to vName,
                        "versionCode" to vCode,
                        "serverUrl" to AppUpdateParser.DEFAULT_BASE_URL
                    )
                )
            }
            "checkUpdate" -> {
                worker.execute {
                    try {
                        val res = AppUpdater.checkForUpdate(this).toMap()
                        runOnUiThread { result.success(res) }
                    } catch (e: Exception) {
                        runOnUiThread { result.error("check_failed", e.message, null) }
                    }
                }
            }
            "downloadAndInstall" -> {
                val downloadUrl = call.argument<String>("downloadUrl")?.trim().orEmpty()
                val expectedSha256 = call.argument<String>("sha256")?.trim().orEmpty()
                val expectedSize = (call.argument<Number>("fileSize")?.toLong() ?: 0L).coerceAtLeast(0L)
                if (downloadUrl.isEmpty() || !downloadUrl.startsWith(AppUpdateParser.DEFAULT_BASE_URL)) {
                    result.error("invalid_url", null, null)
                    return
                }
                if (!AppUpdater.canRequestPackageInstalls(this)) {
                    AppUpdater.openInstallPermissionSettings(this)
                    result.error("permission_required", null, null)
                    return
                }
                if (!updateDownloadActive.compareAndSet(false, true)) {
                    result.error("busy", null, null)
                    return
                }
                worker.execute {
                    try {
                        AppUpdater.downloadAndCommitInstall(
                            context = applicationContext,
                            downloadUrl = downloadUrl,
                            expectedSha256 = expectedSha256,
                            expectedSize = expectedSize,
                            onProgress = { pct, received, total ->
                                runOnUiThread {
                                    updaterEventsChannel?.invokeMethod(
                                        "progress",
                                        mapOf("percent" to pct, "downloaded" to received, "total" to total)
                                    )
                                }
                            }
                        )
                        runOnUiThread { result.success("installing") }
                    } catch (_: SecurityException) {
                        runOnUiThread { result.error("sha256_mismatch", null, null) }
                    } catch (e: Exception) {
                        runOnUiThread { result.error("download_failed", e.message, null) }
                    } finally {
                        updateDownloadActive.set(false)
                    }
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun launchDeleteIntentSenderAndAwait(sender: IntentSender): Boolean {
        val job = transfers.current ?: return false
        val latch = CountDownLatch(1)
        pendingDeleteApproved.set(false)
        pendingDeleteLatch = latch
        var launched = false
        runOnUiThread {
            if (transfers.current !== job || pendingDeleteLatch !== latch || isFinishing || isDestroyed) {
                latch.countDown()
                return@runOnUiThread
            }
            try {
                vaultEventsChannel?.invokeMethod("delete_confirmation", mapOf(
                    "sessionId" to job.sessionId, "visible" to true
                ))
                startIntentSenderForResult(sender, DELETE_CONFIRM_SENDER, null, 0, 0, 0)
                launched = true
            } catch (t: Throwable) {
                diagnostics.recordThrowable("delete_intent_sender", t)
                pendingDeleteApproved.set(false)
                latch.countDown()
            }
        }
        return try {
            latch.await(120, TimeUnit.SECONDS) && launched && pendingDeleteApproved.get() &&
                transfers.current === job && vaultManager.isSessionValid(job.sessionId)
        } finally {
            if (pendingDeleteLatch === latch) pendingDeleteLatch = null
            runOnUiThread {
                vaultEventsChannel?.invokeMethod("delete_confirmation", mapOf(
                    "sessionId" to job.sessionId, "visible" to false
                ))
            }
        }
    }

    override fun onDestroy() {
        activeScanId = null
        val interrupted = ::transfers.isInitialized && transfers.dispose()
        if (::runtime.isInitialized) {
            val pickerAbandoned = pendingPick != null || pendingVaultImport != null ||
                pendingVaultExport != null || pendingDeleteLatch != null || pendingStorageAccess != null
            diagnostics.breadcrumb(
                "APP_DESTROY finishing=$isFinishing changingCfg=$isChangingConfigurations picker=$pickerAbandoned transfer=$interrupted"
            )
            if (interrupted) vaultManager.lock()
            else runtime.onActivityDestroyed(isFinishing, isChangingConfigurations, pickerAbandoned)
        }
        restoredPickerId = null
        returnedPicker.set(null)
        pendingStorageAccess = null
        pendingPick = null
        pendingVaultImport = null
        pendingVaultExport = null
        pendingDeleteApproved.set(false)
        pendingDeleteLatch?.countDown()
        pendingDeleteLatch = null
        vaultEventsChannel = null
        updaterEventsChannel = null
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenReceiverRegistered = false
        }
        if (updateReceiverRegistered) {
            runCatching { unregisterReceiver(updateInstallReceiver) }
            updateReceiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val STATE_PICKER_ID = "vp.pendingVaultPickerId"
        private const val OPEN_VIDEO = 5018
        private const val IMPORT_VAULT_VIDEO = 5019
        private const val EXPORT_VAULT_VIDEO = 5020
        private const val DELETE_CONFIRM_SENDER = 5021
        private const val REQ_LEGACY_STORAGE = 5022
        private const val REQ_STORAGE_SETTINGS = 5023
    }
}
