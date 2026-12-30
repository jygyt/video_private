package app.videoprivate.video_private

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executors

class MainActivity : FlutterActivity() {
    private var pending: MethodChannel.Result? = null
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        flutterEngine.platformViewsController.registry.registerViewFactory(
            "vp/surface", MediaSurfaceFactory(messenger)
        )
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
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val OPEN_VIDEO = 5018
    }
}
