package dev.falcon.app

import android.app.Application
import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class FalconApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DownloadRepository.ensureLoaded(this)
        initEngineAsync(this)
    }

    companion object {
        private const val TAG = "Falcon"
        private const val PREF_LAST_UPDATE_CHECK = "last_ytdlp_check_ms"
        private const val PREF_CACHED_LATEST = "cached_ytdlp_latest"
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val NIGHTLY_API_URL =
            "https://api.github.com/repos/yt-dlp/yt-dlp-nightly-builds/releases/latest"

        private val engineExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "fl-engine").apply { isDaemon = true }
        }
        private val checkExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "fl-ver-check").apply { isDaemon = true }
        }
        private val initLock = Any()
        private val initStarted = AtomicBoolean(false)

        @Volatile
        private var initLatch = CountDownLatch(1)
        private val updating = AtomicBoolean(false)
        private val checkingUpdate = AtomicBoolean(false)

        @Volatile
        private var engineReady = false

        @Volatile
        private var initError: String? = null

        @Volatile
        private var activeUpdateLatch: CountDownLatch? = null

        fun initEngineAsync(context: Context, forceRetry: Boolean = false) {
            val latchToCountDown: CountDownLatch
            synchronized(initLock) {
                if (!forceRetry && !initStarted.compareAndSet(false, true)) return
                if (forceRetry && engineReady) return
                if (forceRetry) {
                    initStarted.set(true)
                    initLatch = CountDownLatch(1)
                }
                latchToCountDown = initLatch
            }
            val appCtx = context.applicationContext
            DownloadRepository.updateEngine(EngineState(EngineStatus.INITIALIZING))
            engineExecutor.execute {
                try {
                    YoutubeDL.getInstance().init(appCtx)
                    try {
                        FFmpeg.getInstance().init(appCtx)
                    } catch (ft: Throwable) {
                        Log.w(TAG, "FFmpeg init warning", ft)
                    }
                    val ver = safeVersion(appCtx)
                    engineReady = true
                    initError = null
                    Log.i(TAG, "Engine ready, yt-dlp=$ver")

                    val sp = appCtx.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)
                    val cachedLatest = sp.getString(PREF_CACHED_LATEST, null)
                    val hasKnownUpdate = isNewerVersion(cachedLatest, ver)

                    DownloadRepository.updateEngine(
                        EngineState(
                            status = if (hasKnownUpdate) EngineStatus.UPDATE_AVAILABLE else EngineStatus.READY,
                            version = ver,
                            latestVersion = if (hasKnownUpdate) cachedLatest else null
                        )
                    )
                    // Fix first-launch race: if bundled yt-dlp has never been updated yet,
                    // kick off silent nightly update right after init finishes!
                    if (ver.isNullOrBlank()) {
                        updateYtDlpAsync(appCtx, silent = true)
                    }
                } catch (t: Throwable) {
                    engineReady = false
                    initError = t.message ?: "Engine init failed"
                    Log.e(TAG, "Engine init failed", t)
                    DownloadRepository.updateEngine(
                        EngineState(EngineStatus.ERROR, errorDetail = initError)
                    )
                } finally {
                    latchToCountDown.countDown()
                }
            }
        }

        fun checkUpdatesOnForeground(context: Context, force: Boolean = false) {
            if (!engineReady || updating.get()) return
            val appCtx = context.applicationContext
            val sp = appCtx.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)
            if (!force) {
                val lastCheck = sp.getLong(PREF_LAST_UPDATE_CHECK, 0L)
                if (System.currentTimeMillis() - lastCheck < CHECK_INTERVAL_MS) return
            }

            if (!checkingUpdate.compareAndSet(false, true)) return
            checkExecutor.execute {
                try {
                    val latest = fetchLatestReleaseTag()
                    if (!latest.isNullOrBlank()) {
                        sp.edit()
                            .putLong(PREF_LAST_UPDATE_CHECK, System.currentTimeMillis())
                            .putString(PREF_CACHED_LATEST, latest)
                            .apply()

                        val installedNow = safeVersion(appCtx)
                        val newer = isNewerVersion(latest, installedNow)
                        Log.i(TAG, "yt-dlp check: installed=$installedNow latest=$latest updateAvailable=$newer force=$force")
                        if (!updating.get()) {
                            DownloadRepository.updateEngine(
                                EngineState(
                                    status = if (newer) EngineStatus.UPDATE_AVAILABLE else EngineStatus.READY,
                                    version = installedNow,
                                    latestVersion = if (newer) latest else null
                                )
                            )
                            if (newer && (force || installedNow.isNullOrBlank())) {
                                updateYtDlpAsync(appCtx, silent = true)
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    checkingUpdate.set(false)
                }
            }
        }

        fun awaitEngineReady(context: Context): Boolean {
            if (!engineReady) {
                initEngineAsync(context)
                try {
                    initLatch.await(30, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            try {
                activeUpdateLatch?.await(25, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (!engineReady) {
                try {
                    val appCtx = context.applicationContext
                    YoutubeDL.getInstance().init(appCtx)
                    try {
                        FFmpeg.getInstance().init(appCtx)
                    } catch (_: Throwable) {
                    }
                    engineReady = true
                    DownloadRepository.updateEngine(
                        EngineState(EngineStatus.READY, version = safeVersion(appCtx))
                    )
                } catch (t: Throwable) {
                    initError = t.message ?: "Engine unavailable"
                    Log.e(TAG, "Synchronous engine init retry failed", t)
                    DownloadRepository.updateEngine(
                        EngineState(EngineStatus.ERROR, errorDetail = initError)
                    )
                }
            }
            return engineReady
        }

        fun updateYtDlpAsync(context: Context, silent: Boolean = false) {
            if (!updating.compareAndSet(false, true)) return
            val latch = CountDownLatch(1)
            activeUpdateLatch = latch
            val appCtx = context.applicationContext
            val prevState = DownloadRepository.engineState
            DownloadRepository.updateEngine(
                EngineState(EngineStatus.UPDATING, version = prevState.version)
            )
            engineExecutor.execute {
                try {
                    if (!engineReady) {
                        try {
                            initLatch.await(30, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                    if (!engineReady) {
                        if (!silent) DownloadRepository.emitMessage("Engine failed to initialize")
                        return@execute
                    }
                    val status = try {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            appCtx,
                            YoutubeDL.UpdateChannel.NIGHTLY
                        )
                    } catch (_: Throwable) {
                        YoutubeDL.getInstance().updateYoutubeDL(
                            appCtx,
                            YoutubeDL.UpdateChannel.STABLE
                        )
                    }
                    val newVer = safeVersion(appCtx)
                    Log.i(TAG, "yt-dlp update status=$status version=$newVer")
                    appCtx.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putLong(PREF_LAST_UPDATE_CHECK, System.currentTimeMillis())
                        .putString(PREF_CACHED_LATEST, newVer ?: "")
                        .apply()

                    DownloadRepository.updateEngine(
                        EngineState(EngineStatus.READY, version = newVer, latestVersion = null)
                    )
                    if (!silent) {
                        when (status) {
                            YoutubeDL.UpdateStatus.DONE ->
                                DownloadRepository.emitMessage("Downloader core updated")
                            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE ->
                                DownloadRepository.emitMessage("Everything is up to date")
                            else ->
                                DownloadRepository.emitMessage("Update check complete")
                        }
                    } else if (status == YoutubeDL.UpdateStatus.DONE) {
                        DownloadRepository.emitMessage("Downloader core updated")
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "yt-dlp update failed: ${t.javaClass.simpleName}")
                    DownloadRepository.updateEngine(
                        EngineState(
                            status = if (engineReady) {
                                if (prevState.status == EngineStatus.UPDATE_AVAILABLE) {
                                    EngineStatus.UPDATE_AVAILABLE
                                } else {
                                    EngineStatus.READY
                                }
                            } else {
                                EngineStatus.ERROR
                            },
                            version = prevState.version,
                            latestVersion = prevState.latestVersion,
                            errorDetail = t.message
                        )
                    )
                    if (!silent) {
                        DownloadRepository.emitMessage("Update failed — check internet")
                    }
                } finally {
                    latch.countDown()
                    if (activeUpdateLatch === latch) {
                        activeUpdateLatch = null
                    }
                    updating.set(false)
                }
            }
        }

        private fun fetchLatestReleaseTag(): String? {
            val conn = (URL(NIGHTLY_API_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Falcon-Android")
            }
            return try {
                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    JSONObject(body).optString("tag_name").trim().takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        }

        private fun isNewerVersion(latest: String?, current: String?): Boolean {
            if (latest.isNullOrBlank()) return false
            if (current.isNullOrBlank()) return true
            if (latest.trim() == current.trim()) return false
            val lParts = parseVersionParts(latest)
            val cParts = parseVersionParts(current)
            if (lParts.isEmpty() || cParts.isEmpty()) return false
            val maxLen = maxOf(lParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val l = lParts.getOrElse(i) { 0L }
                val c = cParts.getOrElse(i) { 0L }
                if (l != c) return l > c
            }
            return false
        }

        private fun parseVersionParts(raw: String): List<Long> {
            val clean = raw.trim().removePrefix("v").removePrefix("V")
                .substringBefore('-').substringBefore('+')
            return clean.split('.').mapNotNull { seg ->
                seg.trim().takeWhile(Char::isDigit).toLongOrNull()
            }
        }

        fun ytDlpCacheDir(context: Context): java.io.File =
            java.io.File(context.applicationContext.cacheDir, "ytdlp_cache").apply { mkdirs() }

        fun shortVersion(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.trim().split('.')
            return if (parts.size >= 3) "${parts[0]}.${parts[1]}.${parts[2]}" else raw.trim()
        }

        private fun safeVersion(context: Context): String? {
            return try {
                YoutubeDL.getInstance().version(context)?.trim()?.takeIf { it.isNotBlank() }
                    ?: YoutubeDL.getInstance().versionName(context)?.trim()?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
        }
    }
}
