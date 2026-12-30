package app.videoprivate.video_private

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import app.videoprivate.video_private.vault.InvalidCurrentPasswordException
import app.videoprivate.video_private.vault.UnlockOutcomeKind
import app.videoprivate.video_private.vault.VaultSessionManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    private var pending: MethodChannel.Result? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val vaultWorker = Executors.newSingleThreadExecutor()
    private lateinit var vaultManager: VaultSessionManager
    private var vaultEventsChannel: MethodChannel? = null
    private var screenReceiverRegistered = false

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
            "vp/surface", MediaSurfaceFactory(messenger)
        )
        vaultEventsChannel = MethodChannel(messenger, "vp/vault_events")
        MethodChannel(messenger, "vp/vault").setMethodCallHandler { call, result ->
            handleVaultCall(call, result)
        }
        MethodChannel(messenger, "vp/files").setMethodCallHandler { call, result ->
            when {
                call.method != "pick" -> result.notImplemented()
                pending != null -> result.error("busy", null, null)
                else -> {
                    pending = result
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
                        pending = null
                        result.error("unavailable", null, null)
                    }
                }
            }
        }
    }

    private fun handleVaultCall(call: MethodCall, result: MethodChannel.Result) {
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
        if (requestCode != OPEN_VIDEO) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val reply = pending ?: return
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
                if (pending !== reply) return@runOnUiThread
                pending = null
                if (uris.isNotEmpty() && items.isEmpty()) reply.error("unreadable", null, null)
                else reply.success(items)
            }
        }
    }

    override fun onDestroy() {
        pending = null
        vaultEventsChannel = null
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenReceiverRegistered = false
        }
        if (::vaultManager.isInitialized) {
            runCatching { vaultManager.lock() }
        }
        worker.shutdownNow()
        vaultWorker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val OPEN_VIDEO = 5018
    }
}
