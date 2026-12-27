package dev.falcon.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class AppRelease(
    val versionName: String,
    val tagName: String,
    val downloadUrl: String,
    val assetName: String,
    val sizeBytes: Long,
    val releaseNotes: String,
    val htmlUrl: String
)

enum class AppUpdatePhase {
    IDLE,
    CHECKING,
    AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL
}

data class AppUpdateState(
    val phase: AppUpdatePhase = AppUpdatePhase.IDLE,
    val release: AppRelease? = null,
    val progress: Float = -1f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val apkFile: File? = null
)

object AppUpdater {

    private const val REPO_OWNER = "RahulKartikey"
    private const val REPO_NAME = "Falcon"
    private const val PREFERRED_APK = "Falcon.apk"
    private const val LATEST_API =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    private const val PREFS_NAME = "falcon_updater"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_CACHED_JSON = "cached_release_json"
    private const val KEY_DISMISSED_TAG = "dismissed_tag"
    private const val CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L

    interface Listener {
        fun onAppUpdateChanged(state: AppUpdateState)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-app-updater").apply { isDaemon = true }
    }
    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)

    @Volatile
    var state: AppUpdateState = AppUpdateState()
        private set

    @Volatile
    private var pendingInstallApk: File? = null

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun installedVersionName(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.trim().orEmpty().ifBlank { "1.0.0" }
        } catch (_: Throwable) {
            "1.0.0"
        }
    }

    fun checkIfDue(context: Context) {
        val appCtx = context.applicationContext
        restoreCachedIfNewer(appCtx)
        val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = sp.getLong(KEY_LAST_CHECK, 0L)
        if (System.currentTimeMillis() - last >= CHECK_INTERVAL_MS) {
            checkNow(appCtx, manual = false)
        }
    }

    fun checkNow(context: Context, manual: Boolean) {
        if (downloading.get()) return
        if (!checking.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val installed = installedVersionName(appCtx)
        if (manual) {
            emitState(state.copy(phase = AppUpdatePhase.CHECKING))
        }
        executor.execute {
            try {
                val release = fetchLatestRelease(installed)
                val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                sp.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()

                if (release != null && isNewerVersion(release.versionName, installed)) {
                    sp.edit().putString(KEY_CACHED_JSON, encodeRelease(release)).apply()
                    val dismissed = sp.getString(KEY_DISMISSED_TAG, null)
                    val existingApk = existingValidApk(appCtx, release)
                    if (!manual && dismissed == release.tagName && existingApk == null) {
                        emitState(AppUpdateState(AppUpdatePhase.IDLE))
                        return@execute
                    }
                    if (manual && dismissed == release.tagName) {
                        sp.edit().remove(KEY_DISMISSED_TAG).apply()
                    }
                    emitState(
                        if (existingApk != null) {
                            AppUpdateState(
                                phase = AppUpdatePhase.READY_TO_INSTALL,
                                release = release,
                                progress = 100f,
                                downloadedBytes = existingApk.length(),
                                totalBytes = existingApk.length(),
                                apkFile = existingApk
                            )
                        } else {
                            AppUpdateState(AppUpdatePhase.AVAILABLE, release = release)
                        }
                    )
                    if (manual) {
                        toast(appCtx, "Update available: v${release.versionName}")
                    }
                } else {
                    sp.edit().remove(KEY_CACHED_JSON).apply()
                    cleanOldApks(appCtx)
                    emitState(AppUpdateState(AppUpdatePhase.IDLE))
                    if (manual) {
                        toast(appCtx, "Falcon is up to date (v$installed)")
                    }
                }
            } catch (_: Throwable) {
                if (manual) {
                    val prev = state.release
                    emitState(
                        if (prev != null && isNewerVersion(prev.versionName, installed)) {
                            AppUpdateState(AppUpdatePhase.AVAILABLE, release = prev)
                        } else {
                            AppUpdateState(AppUpdatePhase.IDLE)
                        }
                    )
                    toast(appCtx, "Could not check updates — check internet")
                }
            } finally {
                checking.set(false)
            }
        }
    }

    fun dismissCurrent(context: Context) {
        val tag = state.release?.tagName ?: return
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DISMISSED_TAG, tag)
            .apply()
        emitState(AppUpdateState(AppUpdatePhase.IDLE))
    }

    fun startDownloadOrInstall(activity: Activity) {
        val current = state
        val release = current.release ?: return
        if (current.phase == AppUpdatePhase.READY_TO_INSTALL && current.apkFile?.exists() == true) {
            triggerInstall(activity, current.apkFile)
            return
        }
        val cached = existingValidApk(activity, release)
        if (cached != null) {
            emitState(
                AppUpdateState(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    release = release,
                    progress = 100f,
                    downloadedBytes = cached.length(),
                    totalBytes = cached.length(),
                    apkFile = cached
                )
            )
            triggerInstall(activity, cached)
            return
        }
        if (!downloading.compareAndSet(false, true)) return
        val appCtx = activity.applicationContext
        emitState(
            AppUpdateState(
                phase = AppUpdatePhase.DOWNLOADING,
                release = release,
                progress = -1f,
                downloadedBytes = 0L,
                totalBytes = release.sizeBytes
            )
        )
        executor.execute {
            val updatesDir = File(appCtx.cacheDir, ApkFileProvider.UPDATES_DIR).apply { mkdirs() }
            val destFile = File(updatesDir, release.assetName.ifBlank { PREFERRED_APK })
            val partFile = File(updatesDir, "${destFile.name}.part")
            try {
                cleanOldApks(appCtx)
                updatesDir.mkdirs()
                val conn = openFollowingRedirects(release.downloadUrl, "Falcon-Android")
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.sizeBytes
                    var downloaded = 0L
                    var lastEmit = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmit >= 75L) {
                                    lastEmit = now
                                    val pct = if (total > 0L) {
                                        (downloaded.toFloat() * 100f / total.toFloat()).coerceIn(0f, 99.5f)
                                    } else {
                                        -1f
                                    }
                                    emitState(
                                        AppUpdateState(
                                            phase = AppUpdatePhase.DOWNLOADING,
                                            release = release,
                                            progress = pct,
                                            downloadedBytes = downloaded,
                                            totalBytes = total
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }
                    if (!isValidApkFile(appCtx, partFile)) {
                        partFile.delete()
                        throw IllegalStateException("Downloaded APK is invalid")
                    }
                    if (destFile.exists()) destFile.delete()
                    if (!partFile.renameTo(destFile)) {
                        partFile.copyTo(destFile, overwrite = true)
                        partFile.delete()
                    }
                    emitState(
                        AppUpdateState(
                            phase = AppUpdatePhase.READY_TO_INSTALL,
                            release = release,
                            progress = 100f,
                            downloadedBytes = destFile.length(),
                            totalBytes = destFile.length(),
                            apkFile = destFile
                        )
                    )
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            triggerInstall(activity, destFile)
                        } else {
                            pendingInstallApk = destFile
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Throwable) {
                partFile.delete()
                emitState(AppUpdateState(AppUpdatePhase.AVAILABLE, release = release))
                toast(appCtx, "Update download failed — tap to retry")
            } finally {
                downloading.set(false)
            }
        }
    }

    fun resumePendingInstallIfPermitted(activity: Activity) {
        val apk = pendingInstallApk ?: return
        if (!apk.exists()) {
            pendingInstallApk = null
            return
        }
        if (activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = null
            triggerInstall(activity, apk)
        }
    }

    private fun triggerInstall(activity: Activity, apkFile: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apkFile
            toast(activity, "Allow 'Install unknown apps', then return")
            try {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                )
            } catch (_: Throwable) {
                toast(activity, "Enable Install unknown apps in Settings")
            }
            return
        }
        try {
            val uri = ApkFileProvider.uriFor(activity, apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, ApkFileProvider.APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Throwable) {
            toast(activity, "Could not launch installer")
        }
    }

    private fun restoreCachedIfNewer(appCtx: Context) {
        if (state.phase != AppUpdatePhase.IDLE) return
        val sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_CACHED_JSON, null) ?: return
        val rel = decodeRelease(raw) ?: return
        val installed = installedVersionName(appCtx)
        if (!isNewerVersion(rel.versionName, installed)) {
            sp.edit().remove(KEY_CACHED_JSON).apply()
            cleanOldApks(appCtx)
            return
        }
        if (sp.getString(KEY_DISMISSED_TAG, null) == rel.tagName) return
        val existingApk = existingValidApk(appCtx, rel)
        emitState(
            if (existingApk != null) {
                AppUpdateState(
                    phase = AppUpdatePhase.READY_TO_INSTALL,
                    release = rel,
                    progress = 100f,
                    downloadedBytes = existingApk.length(),
                    totalBytes = existingApk.length(),
                    apkFile = existingApk
                )
            } else {
                AppUpdateState(AppUpdatePhase.AVAILABLE, release = rel)
            }
        )
    }

    private fun fetchLatestRelease(installed: String): AppRelease? {
        val conn = openFollowingRedirects(LATEST_API, "$REPO_NAME-Android/$installed")
        return try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isBlank()) return null
            val version = tag.removePrefix("v").removePrefix("V").trim()
            val htmlUrl = json.optString("html_url").trim()
            val notes = json.optString("body").trim()
            val assets = json.optJSONArray("assets") ?: return null
            var chosenUrl: String? = null
            var chosenName = PREFERRED_APK
            var chosenSize = 0L
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name").trim()
                if (!name.endsWith(".apk", ignoreCase = true)) continue
                val url = a.optString("browser_download_url").trim()
                if (!url.startsWith("https://")) continue
                val size = a.optLong("size", 0L)
                if (name.equals(PREFERRED_APK, ignoreCase = true)) {
                    chosenUrl = url
                    chosenName = name
                    chosenSize = size
                    break
                } else if (chosenUrl == null) {
                    chosenUrl = url
                    chosenName = name
                    chosenSize = size
                }
            }
            if (chosenUrl == null) return null
            AppRelease(
                versionName = version,
                tagName = tag,
                downloadUrl = chosenUrl,
                assetName = chosenName,
                sizeBytes = chosenSize,
                releaseNotes = notes,
                htmlUrl = htmlUrl
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(startUrl: String, userAgent: String): HttpURLConnection {
        var urlStr = startUrl
        repeat(6) {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 15000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", userAgent)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                if (!next.isNullOrBlank() && next.startsWith("https://")) {
                    urlStr = next
                } else {
                    throw IllegalStateException("Invalid redirect")
                }
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun existingValidApk(ctx: Context, release: AppRelease): File? {
        val f = File(File(ctx.cacheDir, ApkFileProvider.UPDATES_DIR), release.assetName.ifBlank { PREFERRED_APK })
        if (!f.exists()) return null
        if (release.sizeBytes > 0L && f.length() != release.sizeBytes) return null
        return f.takeIf { isValidApkFile(ctx, it) }
    }

    private fun isValidApkFile(ctx: Context, file: File): Boolean {
        if (!file.isFile || file.length() < 10_000L) return false
        val magic = ByteArray(2)
        val okMagic = try {
            FileInputStream(file).use { it.read(magic) == 2 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() }
        } catch (_: Throwable) {
            false
        }
        if (!okMagic) return false
        return try {
            val archiveInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
            archiveInfo == null || archiveInfo.packageName == ctx.packageName
        } catch (_: Throwable) {
            true
        }
    }

    private fun cleanOldApks(ctx: Context) {
        try {
            File(ctx.cacheDir, ApkFileProvider.UPDATES_DIR).listFiles()?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = parseVersionParts(remote)
        val lParts = parseVersionParts(local)
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
        return clean.split('.').mapNotNull { it.toIntOrNull() }
    }

    private fun encodeRelease(r: AppRelease): String = JSONObject().apply {
        put("v", r.versionName)
        put("t", r.tagName)
        put("u", r.downloadUrl)
        put("n", r.assetName)
        put("s", r.sizeBytes)
        put("b", r.releaseNotes)
        put("h", r.htmlUrl)
    }.toString()

    private fun decodeRelease(raw: String): AppRelease? = try {
        val o = JSONObject(raw)
        val u = o.optString("u")
        if (!u.startsWith("https://")) null else AppRelease(
            versionName = o.optString("v"),
            tagName = o.optString("t"),
            downloadUrl = u,
            assetName = o.optString("n", PREFERRED_APK),
            sizeBytes = o.optLong("s", 0L),
            releaseNotes = o.optString("b"),
            htmlUrl = o.optString("h")
        )
    } catch (_: Throwable) {
        null
    }

    private fun emitState(next: AppUpdateState) {
        state = next
        mainHandler.post {
            listeners.forEach { it.onAppUpdateChanged(next) }
        }
    }

    private fun toast(ctx: Context, msg: String) {
        mainHandler.post {
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
