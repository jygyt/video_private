package app.videoprivate.video_private

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import app.videoprivate.video_private.vault.TransferProgress
import app.videoprivate.video_private.vault.TransferStage
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.Closeable

/** One visible operation, including the gaps between batch items. */
internal class TransferUi(
    private val activity: Activity,
    messenger: BinaryMessenger,
    private val onTimeout: () -> Unit,
    private val onServiceUnavailable: () -> Unit
) {
    private val channel = MethodChannel(messenger, "vp/transfers")
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: Job? = null
    val current: Job? get() = active
    private var visible: Job? = null
    private var resumed = false
    private var disposed = false

    @Synchronized
    fun begin(sessionId: String, count: Int = 1, checkOriginal: Boolean = false): Job {
        check(!disposed && active == null) { "Transfer unavailable" }
        val job = Job(sessionId, count, checkOriginal)
        active = job
        job.prepare(1)
        return job
    }

    inner class Job(
        val sessionId: String,
        private val count: Int,
        private val checkOriginal: Boolean
    ) : Closeable {
        private var index = 1
        private var lastStage: TransferStage? = null
        private var lastSent = 0L
        var percentage: Int? = null
            private set

        fun prepare(number: Int) {
            index = number
            report(TransferProgress(TransferStage.PREPARING, 0L, null))
        }

        fun report(progress: TransferProgress) {
            if (active !== this) throw SecurityException("Transfer interrupted")
            val now = SystemClock.elapsedRealtime()
            if (progress.stage == lastStage && now - lastSent < 250L && progress.bytes != progress.total) return
            lastStage = progress.stage
            lastSent = now
            val item = index
            main.post {
                if (disposed || active !== this) return@post
                percentage = progress.overallPercent(item, count, checkOriginal)
                if (visible !== this) {
                    visible = this
                    if (resumed) show(this)
                }
                channel.invokeMethod("progress", mapOf(
                    "sessionId" to sessionId, "index" to item, "count" to count,
                    "stage" to progress.stage.name, "bytes" to progress.bytes, "total" to progress.total
                ))
                TransferService.update(this, percentage)
            }
        }

        override fun close() = synchronized(this@TransferUi) {
            if (active === this) {
                active = null
                main.post { hide(this) }
            }
            Unit
        }
    }

    fun onResume() {
        resumed = true
        visible?.let { show(it) }
    }

    fun onPause() {
        resumed = false
        if (visible != null) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun show(job: Job) {
        if (active !== job) return
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Avoid starting a service for a tiny file or while returning from a picker.
        main.postDelayed({
            if (resumed && active === job && !disposed &&
                !TransferService.start(activity, job, job.percentage, onTimeout)
            ) onServiceUnavailable()
        }, 750L)
    }

    private fun hide(job: Job) {
        TransferService.stop(job)
        if (visible !== job) return
        visible = null
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (!disposed) channel.invokeMethod("end", mapOf("sessionId" to job.sessionId))
    }

    fun interrupt() {
        active?.close()
        visible?.let { hide(it) }
    }

    @Synchronized
    fun dispose(): Boolean {
        disposed = true
        val wasActive = active != null
        interrupt()
        return wasActive
    }
}
