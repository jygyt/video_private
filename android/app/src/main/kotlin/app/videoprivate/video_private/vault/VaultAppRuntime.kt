package app.videoprivate.video_private.vault

import android.content.Context
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
 * Workers live with the process. Picker callbacks belong to the originating
 * Activity and cannot keep a session open after that Activity goes away.
 */
class VaultAppRuntimeHolder(
    val noBackupRoot: File,
    val diagnostics: DebugCrashDiagnostics? = null,
    val vaultManager: VaultSessionManager = VaultSessionManager(
        noBackupRoot = noBackupRoot,
        onBiometricInvalidated = { AndroidBiometricGate(noBackupRoot).clearAll() }
    )
) {
    val vaultWorker: ExecutorService = Executors.newFixedThreadPool(4)
    val ioWorker: ExecutorService = Executors.newSingleThreadExecutor()

    fun onActivityDestroyed(isFinishing: Boolean, isChangingConfigurations: Boolean, pickerAbandoned: Boolean) {
        // Never shut down process-scoped executors here; Flutter teardown may still
        // dispatch a final MethodChannel lock/cleanup call right after onDestroy().
        if (pickerAbandoned || (isFinishing && !isChangingConfigurations)) {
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
