package app.videoprivate.video_private

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock

/**
 * Process-local lifetime for a user-initiated transfer. Only the anonymous
 * percentage reaches Android. No URI, title or session is carried by the Intent.
 * All entry points run on the main thread.
 */
class TransferService : Service() {
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var lastUpdate = 0L
    private var lastPercent: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "处理进度", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                }
            )
            startForeground(ID, notification(percent))
            instance = this
            lastUpdate = SystemClock.elapsedRealtime()
            lastPercent = percent
            // A very short job may already have finished before Android started us.
            if (owner == null) stopSelf(startId)
        } catch (_: RuntimeException) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun notification(value: Int?): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(value?.let { "$it%" } ?: "处理中")
        .setProgress(100, value ?: 0, value == null)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_SECRET)
        .setShowWhen(false)
        .build()

    private fun refresh(value: Int?) {
        val now = SystemClock.elapsedRealtime()
        if (value == lastPercent || now - lastUpdate < 1000L) return
        lastUpdate = now
        lastPercent = value
        runCatching {
            if (notifications.areNotificationsEnabled()) notifications.notify(ID, notification(value))
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
        timeout?.invoke()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "transfer_progress"
        private const val ID = 2403
        private var instance: TransferService? = null
        private var owner: Any? = null
        private var percent: Int? = null
        private var timeout: (() -> Unit)? = null

        fun start(context: Context, token: Any, value: Int?, onTimeout: () -> Unit): Boolean {
            if (owner === token) return true
            owner = token
            percent = value
            timeout = onTimeout
            return try {
                context.startForegroundService(Intent(context, TransferService::class.java))
                true
            } catch (_: RuntimeException) {
                stop(token)
                false
            }
        }

        fun update(token: Any, value: Int?) {
            if (owner !== token) return
            percent = value
            instance?.refresh(value)
        }

        fun stop(token: Any) {
            if (owner !== token) return
            owner = null
            timeout = null
            percent = null
            instance?.apply {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            instance = null
        }
    }
}
