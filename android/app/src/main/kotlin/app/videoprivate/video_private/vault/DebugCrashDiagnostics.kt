package app.videoprivate.video_private.vault

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DebugCrashDiagnostics(private val context: Context) {
    private val isDebug: Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val rootDir: File = context.noBackupFilesDir
    private val crashFile = File(rootDir, "debug_last_crash.txt")
    private val currentTraceFile = File(rootDir, "debug_trace_cur.log")
    private val previousTraceFile = File(rootDir, "debug_trace_prev.log")
    private val lastExitTsFile = File(rootDir, "debug_last_exit_ts.txt")
    private val lock = Any()
    private val inMemorySteps = ArrayDeque<String>(64)

    fun installOnLaunch() {
        if (!isDebug) return
        synchronized(lock) {
            // Rotate previous session's breadcrumb log before starting fresh trace.
            if (currentTraceFile.isFile) {
                runCatching {
                    previousTraceFile.writeText(currentTraceFile.readText())
                    currentTraceFile.delete()
                }
            }
            inMemorySteps.clear()
        }
        breadcrumb("APP_CREATE pid=${android.os.Process.myPid()} sdk=${Build.VERSION.SDK_INT} abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}")

        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordThrowable("Uncaught/${thread.name}", throwable)
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun breadcrumb(tag: String) {
        if (!isDebug) return
        val cleanTag = scrub(tag).take(140)
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$ts | $cleanTag"
        synchronized(lock) {
            if (inMemorySteps.size >= 45) inMemorySteps.removeFirst()
            inMemorySteps.addLast(line)
            runCatching {
                FileOutputStream(currentTraceFile, false).use { fos ->
                    fos.write(inMemorySteps.joinToString("\n").toByteArray(Charsets.UTF_8))
                    fos.flush()
                    fos.fd.sync()
                }
            }
        }
    }

    fun recordThrowable(tag: String, throwable: Throwable) {
        if (!isDebug) return
        breadcrumb("THROWABLE:$tag:${throwable.javaClass.simpleName}")
        val sb = StringBuilder()
        sb.append("[Java/Kotlin Crash] ").append(scrub(tag))
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n")
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 4) {
            if (depth > 0) sb.append("Caused by: ")
            sb.append(cur.javaClass.name).append('\n')
            cur.stackTrace.take(16).forEach { frame ->
                sb.append("  at ")
                    .append(frame.className).append('.')
                    .append(frame.methodName)
                    .append('(').append(frame.fileName ?: "?").append(':').append(frame.lineNumber).append(")\n")
            }
            cur = cur.cause
            depth++
        }
        synchronized(lock) {
            runCatching {
                FileOutputStream(crashFile, false).use { fos ->
                    fos.write(sb.toString().toByteArray(Charsets.UTF_8))
                    fos.flush()
                    fos.fd.sync()
                }
            }
        }
    }

    /**
     * Auto-popup check: returns a report if there is a recorded uncaught throwable,
     * a new abnormal Android ProcessExitInfo (ANY non-normal reason, including SIGNALED/LOW_MEMORY),
     * OR an interrupted critical breadcrumb from the previous launch.
     */
    fun readAutoCrashReport(): String? {
        if (!isDebug) return null
        val sections = mutableListOf<String>()
        var hasAbnormalSignal = false

        synchronized(lock) {
            if (crashFile.isFile) {
                val text = runCatching { crashFile.readText() }.getOrNull()
                runCatching { crashFile.delete() }
                if (!text.isNullOrBlank()) {
                    sections.add(text.trim())
                    hasAbnormalSignal = true
                }
            }
        }

        val exitInfo = readExitInfoSection(onlyNewAbnormal = true)
        if (!exitInfo.isNullOrBlank()) {
            sections.add(exitInfo)
            hasAbnormalSignal = true
        }

        val prevTrace = synchronized(lock) {
            if (previousTraceFile.isFile) runCatching { previousTraceFile.readText().trim() }.getOrNull() else null
        }
        if (!prevTrace.isNullOrBlank()) {
            val lastLine = prevTrace.lines().lastOrNull().orEmpty()
            val interruptedCritical = listOf(
                "PICK_LAUNCH",
                "PICK_RESULT",
                "VAULT_IMPORT_",
                "SCANNER_START",
                "BATCH_IMPORT_START",
                "MEDIA3_",
                "MPV_",
                "PLAYER_PAGE_INIT",
                "THROWABLE:"
            ).any { lastLine.contains(it) } && !lastLine.contains("APP_DESTROY")
            if (interruptedCritical) hasAbnormalSignal = true
            if (hasAbnormalSignal) {
                sections.add("[上次运行轨迹]\n$prevTrace")
                synchronized(lock) { runCatching { previousTraceFile.delete() } }
            }
        }

        if (!hasAbnormalSignal) return null

        val logcat = captureOwnErrorLogcat()
        if (!logcat.isNullOrBlank()) {
            sections.add("[进程自身 Error Logcat]\n$logcat")
        }
        return sections.joinToString("\n\n")
    }

    /**
     * Manual full diagnostic dump (always returns device info, previous & current breadcrumbs,
     * historical exit reasons, and self error logcat — never returns empty in Debug builds).
     */
    fun readManualDiagnosticDump(): String? {
        if (!isDebug) return null
        val sections = mutableListOf<String>()
        sections.add(
            "[设备环境] SDK=${Build.VERSION.SDK_INT} Brand=${Build.BRAND} Model=${Build.MODEL} ABI=${Build.SUPPORTED_ABIS.joinToString(",")}"
        )
        synchronized(lock) {
            if (crashFile.isFile) {
                runCatching { crashFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                    sections.add(it)
                }
            }
            if (previousTraceFile.isFile) {
                runCatching { previousTraceFile.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
                    sections.add("[上次运行轨迹]\n$it")
                }
            }
            if (inMemorySteps.isNotEmpty()) {
                sections.add("[本次运行轨迹]\n${inMemorySteps.joinToString("\n")}")
            }
        }
        readExitInfoSection(onlyNewAbnormal = false)?.let { sections.add(it) }
        captureOwnErrorLogcat()?.let { sections.add("[进程 Error Logcat]\n$it") }
        return sections.joinToString("\n\n")
    }

    private fun readExitInfoSection(onlyNewAbnormal: Boolean): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (reasons.isEmpty()) return null

            val lastSeen = runCatching { lastExitTsFile.readText().trim().toLong() }.getOrDefault(0L)
            val abnormalReasons = setOf(
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_SIGNALED,
                ApplicationExitInfo.REASON_ANR,
                ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                ApplicationExitInfo.REASON_OTHER
            )
            val targetList = if (onlyNewAbnormal) {
                val newest = reasons.firstOrNull { it.reason in abnormalReasons && it.timestamp > lastSeen }
                    ?: return null
                runCatching { lastExitTsFile.writeText(newest.timestamp.toString()) }
                listOf(newest)
            } else {
                reasons.take(3)
            }

            val sb = StringBuilder("[Android ProcessExitInfo]\n")
            val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
            for (info in targetList) {
                sb.append("• ").append(timeFormat.format(Date(info.timestamp)))
                    .append(" pid=").append(info.pid)
                    .append(" reason=").append(exitReasonName(info.reason))
                    .append(" status=").append(info.status)
                    .append(" importance=").append(info.importance)
                    .append(" pssKB=").append(info.pss).append('\n')
                val desc = info.description?.let { scrub(it).take(260) }
                if (!desc.isNullOrBlank()) sb.append("  desc=").append(desc).append('\n')
                val trace = runCatching {
                    info.traceInputStream?.bufferedReader()?.use { r ->
                        val lines = mutableListOf<String>()
                        repeat(20) {
                            val l = r.readLine() ?: return@repeat
                            lines.add("  " + scrub(l).take(160))
                        }
                        lines.joinToString("\n")
                    }
                }.getOrNull()
                if (!trace.isNullOrBlank()) sb.append(trace).append('\n')
            }
            sb.toString().trim()
        }.getOrNull()
    }

    private fun captureOwnErrorLogcat(): String? {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "80", "*:E"))
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.destroy()
            val lines = text.lines()
                .filter { it.isNotBlank() && !it.startsWith("---------") }
                .takeLast(30)
                .map { scrub(it).take(180) }
            if (lines.isEmpty()) null else lines.joinToString("\n")
        }.getOrNull()
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "CODE_$reason"
    }

    private fun scrub(input: String): String = input
        .replace(Regex("content://[^\\s\\])'\"]+"), "<content-uri>")
        .replace(Regex("file://[^\\s\\])'\"]+"), "<file-uri>")
        .replace(Regex("/storage/[^\\s\\])'\"]+"), "<storage-path>")
        .replace(Regex("/data/[^\\s\\])'\"]+"), "<app-path>")
}
