package app.videoprivate.video_private.vault

import android.content.Context
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

object ExternalFilePathGuard {
    fun isAllowedExternalFile(
        candidate: File,
        externalStorageRoot: File?,
        internalNoBackupRoot: File
    ): Boolean {
        if (!candidate.isFile) return false
        val path = runCatching { candidate.canonicalPath }.getOrNull() ?: return false
        val internalPrefix = runCatching { internalNoBackupRoot.canonicalPath }.getOrNull()
        if (internalPrefix != null && (path == internalPrefix || path.startsWith("$internalPrefix${File.separator}"))) {
            return false
        }
        // Strictly reject /data/ app sandbox paths on Android.
        val norm = path.replace('\\', '/')
        if (norm.startsWith("/data/")) return false
        val extPrefix = externalStorageRoot?.let { runCatching { it.canonicalPath }.getOrNull() }
            ?: return false
        return path == extPrefix || path.startsWith("$extPrefix${File.separator}")
    }
}

/**
 * Process-scoped holder so Activity destruction/recreation (e.g., Huawei iAwareF /
 * Don't Keep Activities / system file picker transitions) never shuts down the
 * vault worker (preventing RejectedExecutionException) or wipes an active picker session.
 */
class VaultAppRuntimeHolder(
    val noBackupRoot: File,
    val diagnostics: DebugCrashDiagnostics? = null,
    val vaultManager: VaultSessionManager = VaultSessionManager(noBackupRoot)
) {
    val vaultWorker: ExecutorService = Executors.newFixedThreadPool(4)
    val ioWorker: ExecutorService = Executors.newSingleThreadExecutor()
    private val activeSystemPickers = AtomicInteger(0)

    fun beginSystemPicker() {
        activeSystemPickers.incrementAndGet()
    }

    fun endSystemPicker() {
        activeSystemPickers.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
    }

    fun isSystemPickerActive(): Boolean = activeSystemPickers.get() > 0

    fun onActivityDestroyed(isFinishing: Boolean, isChangingConfigurations: Boolean) {
        // Never shut down process-scoped executors here; Flutter teardown may still
        // dispatch a final MethodChannel lock/cleanup call right after onDestroy().
        if (isFinishing && !isChangingConfigurations && !isSystemPickerActive()) {
            vaultManager.lock()
        }
    }

    fun shutdownForTests() {
        runCatching { vaultManager.close() }
        vaultWorker.shutdownNow()
        ioWorker.shutdownNow()
    }
}

object VaultAppRuntime {
    @Volatile
    private var instance: VaultAppRuntimeHolder? = null

    fun get(context: Context): VaultAppRuntimeHolder {
        instance?.let { return it }
        return synchronized(this) {
            instance ?: run {
                val appCtx = context.applicationContext
                val diag = DebugCrashDiagnostics(appCtx).also { it.installOnLaunch() }
                VaultAppRuntimeHolder(appCtx.noBackupFilesDir, diag).also { instance = it }
            }
        }
    }
}
