package app.videoprivate.video_private.update

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.videoprivate.video_private.vault.VprivFormat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class AppReleaseInfo(
    val id: Long,
    val version: String,
    val versionCode: Long,
    val arch: String,
    val fileName: String,
    val fileSize: Long,
    val sha256: String,
    val changelog: String,
    val forceUpdate: Boolean,
    val downloadUrl: String
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id,
        "version" to version,
        "versionCode" to versionCode,
        "arch" to arch,
        "fileName" to fileName,
        "fileSize" to fileSize,
        "sha256" to sha256,
        "changelog" to changelog,
        "forceUpdate" to forceUpdate,
        "downloadUrl" to downloadUrl
    )
}

data class UpdateCheckResult(
    val currentVersion: String,
    val currentVersionCode: Long,
    val hasUpdate: Boolean,
    val release: AppReleaseInfo?
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "currentVersion" to currentVersion,
        "currentVersionCode" to currentVersionCode,
        "hasUpdate" to hasUpdate,
        "release" to release?.toMap()
    )
}

/**
 * Pure-Kotlin JSON parser for jygyt_web public software release payloads
 * (GET /api/public/software/<slug>) — zero Android org.json stub dependency for JVM tests.
 */
object AppUpdateParser {
    const val DEFAULT_BASE_URL = "http://222.30.195.143:8080"
    const val APP_SLUG = "video-private"

    fun parseAndSelectUpdate(
        jsonText: String,
        baseUrl: String,
        currentVersion: String,
        currentVersionCode: Long,
        deviceAbis: List<String> = listOf("arm64-v8a")
    ): UpdateCheckResult {
        val root = MiniJson.parse(jsonText) as? Map<*, *>
            ?: throw IOException("Invalid update JSON")
        val code = (root["code"] as? Number)?.toInt() ?: -1
        if (code != 0) {
            return UpdateCheckResult(currentVersion, currentVersionCode, false, null)
        }
        val data = root["data"] as? Map<*, *>
            ?: return UpdateCheckResult(currentVersion, currentVersionCode, false, null)
        val rawReleases = data["releases"] as? List<*> ?: emptyList<Any?>()
        val normalizedBase = baseUrl.trimEnd('/')
        val wantsArm64 = deviceAbis.any { it.contains("arm64", ignoreCase = true) }

        val candidates = rawReleases.mapNotNull { row ->
            val obj = row as? Map<*, *> ?: return@mapNotNull null
            val platform = (obj["platform"] as? String)?.lowercase().orEmpty()
            if (platform != "android") return@mapNotNull null
            val isVisible = (obj["isVisible"] as? Boolean) ?: true
            val updateEnabled = (obj["updateEnabled"] as? Boolean) ?: true
            if (!isVisible || !updateEnabled) return@mapNotNull null
            val arch = (obj["arch"] as? String)?.lowercase().orEmpty()
            val archOk = when (arch) {
                "", "any", "universal" -> true
                "arm64", "arm64-v8a" -> wantsArm64
                else -> deviceAbis.any { it.equals(arch, ignoreCase = true) }
            }
            if (!archOk) return@mapNotNull null
            val id = (obj["id"] as? Number)?.toLong() ?: return@mapNotNull null
            val version = (obj["version"] as? String)?.trim().orEmpty()
            val versionCode = (obj["versionCode"] as? Number)?.toLong() ?: 0L
            if (version.isEmpty() || versionCode <= 0L) return@mapNotNull null
            val minSupported = (obj["minSupportedCode"] as? Number)?.toLong()
            val rawForce = (obj["forceUpdate"] as? Boolean) == true
            val effectiveForce = rawForce || (minSupported != null && currentVersionCode < minSupported)
            val isLatest = (obj["isLatest"] as? Boolean) == true
            val sha = (obj["sha256"] as? String)?.trim()?.lowercase().orEmpty()
            val info = AppReleaseInfo(
                id = id,
                version = version,
                versionCode = versionCode,
                arch = arch.ifEmpty { "arm64" },
                fileName = (obj["fileName"] as? String)?.trim().orEmpty(),
                fileSize = (obj["fileSize"] as? Number)?.toLong() ?: 0L,
                sha256 = sha,
                changelog = (obj["changelog"] as? String)?.trim().orEmpty(),
                forceUpdate = effectiveForce,
                downloadUrl = "$normalizedBase/api/public/downloads/$id"
            )
            info to isLatest
        }

        val best = candidates
            .sortedWith(
                compareByDescending<Pair<AppReleaseInfo, Boolean>> { it.first.versionCode }
                    .thenByDescending { it.second }
            )
            .firstOrNull()
            ?.first

        if (best == null || best.versionCode <= currentVersionCode) {
            return UpdateCheckResult(currentVersion, currentVersionCode, false, best)
        }
        return UpdateCheckResult(currentVersion, currentVersionCode, true, best)
    }
}

object AppUpdater {
    const val ACTION_INSTALL_RESULT = "app.videoprivate.video_private.ACTION_UPDATE_INSTALL_RESULT"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000

    fun getInstalledVersion(context: Context): Pair<String, Long> {
        val pkg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val vName = pkg.versionName ?: "0.1.0"
        val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkg.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkg.versionCode.toLong()
        }
        return vName to vCode
    }

    fun checkForUpdate(
        context: Context,
        baseUrl: String = AppUpdateParser.DEFAULT_BASE_URL,
        slug: String = AppUpdateParser.APP_SLUG
    ): UpdateCheckResult {
        val (curName, curCode) = getInstalledVersion(context)
        val url = "${baseUrl.trimEnd('/')}/api/public/software/$slug"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            if (code == 404) {
                return UpdateCheckResult(curName, curCode, false, null)
            }
            if (code !in 200..299) {
                throw IOException("Update server returned HTTP $code")
            }
            val body = conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return AppUpdateParser.parseAndSelectUpdate(
                jsonText = body,
                baseUrl = baseUrl,
                currentVersion = curName,
                currentVersionCode = curCode,
                deviceAbis = Build.SUPPORTED_ABIS.toList()
            )
        } finally {
            conn.disconnect()
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(intent)
        }
    }

    /**
     * Streams APK from jygyt_web into internal cache/updates/, validates SHA-256 against
     * server digest, commits into Android PackageInstaller session (no FileProvider needed!),
     * and deletes the cached APK file immediately after streaming into the session.
     */
    fun downloadAndCommitInstall(
        context: Context,
        downloadUrl: String,
        expectedSha256: String,
        expectedSize: Long,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit
    ) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean any old leftover APKs first.
        updatesDir.listFiles()?.forEach { runCatching { it.delete() } }
        val apkFile = File(updatesDir, "update_${System.currentTimeMillis()}.apk")

        try {
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 60_000
                instanceFollowRedirects = true
                requestMethod = "GET"
            }
            val actualSha: String
            val downloadedBytes: Long
            try {
                if (conn.responseCode !in 200..299) {
                    throw IOException("APK download failed: HTTP ${conn.responseCode}")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var lastPct = -1
                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            received += n.toLong()
                            val pct = if (total > 0L) {
                                ((received * 100L) / total).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct, received, total)
                            }
                        }
                        out.fd.sync()
                    }
                }
                downloadedBytes = received
                actualSha = VprivFormat.toHex(digest.digest())
            } finally {
                conn.disconnect()
            }

            if (downloadedBytes <= 0L) throw IOException("Downloaded APK is empty")
            val normExpected = expectedSha256.trim().lowercase()
            if (normExpected.isNotEmpty() && actualSha != normExpected) {
                throw SecurityException("APK SHA-256 integrity mismatch")
            }

            // Stream into Android PackageInstaller session (zero FileProvider required!).
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setSize(apkFile.length())
            val sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                session.openWrite("video_private_update.apk", 0, apkFile.length()).use { out ->
                    FileInputStream(apkFile).use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    session.fsync(out)
                }
                val callbackIntent = Intent(ACTION_INSTALL_RESULT).apply {
                    setPackage(context.packageName)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val sender = PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags).intentSender
                session.commit(sender)
            } catch (e: Exception) {
                runCatching { session.abandon() }
                throw e
            } finally {
                runCatching { session.close() }
            }
        } finally {
            runCatching { apkFile.delete() }
            runCatching { if (updatesDir.listFiles()?.isEmpty() == true) updatesDir.delete() }
        }
    }
}

internal object MiniJson {
    fun parse(text: String): Any? = Parser(text).parseValue()

    private class Parser(private val s: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expect("true", true)
                'f' -> expect("false", false)
                'n' -> expect("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < s.length && s[pos] == '}') {
                pos++
                return map
            }
            while (pos < s.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos >= s.length || s[pos] != ':') throw IOException("Expected ':' at $pos")
                pos++
                map[key] = parseValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < s.length && s[pos] == '}') {
                    pos++
                    return map
                }
                throw IOException("Malformed JSON object at $pos")
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < s.length && s[pos] == ']') {
                pos++
                return list
            }
            while (pos < s.length) {
                list.add(parseValue())
                skipWs()
                if (pos < s.length && s[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < s.length && s[pos] == ']') {
                    pos++
                    return list
                }
                throw IOException("Malformed JSON array at $pos")
            }
            return list
        }

        private fun parseString(): String {
            if (pos >= s.length || s[pos] != '"') throw IOException("Expected '\"' at $pos")
            pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < s.length) {
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val hex = s.substring(pos, minOf(pos + 4, s.length))
                            pos += 4
                            sb.append(hex.toInt(16).toChar())
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IOException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < s.length && s[pos] == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val token = s.substring(start, pos)
            return if (token.contains('.') || token.contains('e', true)) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }

        private fun <T> expect(lit: String, value: T): T {
            if (!s.startsWith(lit, pos)) throw IOException("Expected '$lit' at $pos")
            pos += lit.length
            return value
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }
}
