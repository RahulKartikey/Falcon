package dev.falcon.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * On-demand Android 14/15/16 compliant foreground download service (`dataSync`).
 * v1.1.0 upgrades:
 * - Instant YouTube start via `--load-info-json` reuse (zero double QuickJS!) + persistent `--cache-dir`
 * - Per-video sequential Batch/Playlist queue (saves each video immediately, zero data loss on error/cancel)
 * - Optional local user cookies (`CookieStore`) for Instagram Stories & age-restricted videos
 * - True Pause & Resume preserving pending queue items & cleaning abandoned `.part` storage
 * - Safe audio cover art (MP3/M4A only, avoids WebM postprocessing crash)
 */
class DownloadService : Service() {

    private data class MediaJob(
        val id: String,
        val partialKey: String,
        val url: String,
        val titleHint: String,
        val kind: MediaKind,
        val formatSelector: String,
        val sortSpec: String,
        val audioFormat: String,
        val formatLabel: String,
        val trimStart: String,
        val trimEnd: String,
        val includeSubtitles: Boolean,
        val downloadPlaylist: Boolean,
        val preThumbPath: String?,
        val infoJsonPath: String? = null,
        val batchId: String = "",
        val batchIndex: Int = 0,
        val batchTotal: Int = 0,
        val directSlides: List<DirectSlideItem> = emptyList(),
        val directVideoUrl: String? = null,
        val directAudioUrl: String? = null,
        val directVideoMime: String = "",
        val directAudioMime: String = "",
        val directUserAgent: String = "",
        val directVideoBytes: Long = 0L,
        val directAudioBytes: Long = 0L,
        val uploader: String = ""
    )

    data class DirectSlideItem(
        val downloadUrl: String,
        val isVideo: Boolean
    )

    data class BatchEntry(
        val url: String,
        val title: String
    )

    private data class BatchStats(
        val total: Int,
        var succeeded: Int = 0,
        var failed: Int = 0,
        var lastRecent: RecentDownload? = null,
        val kind: MediaKind = MediaKind.VIDEO
    )

    private val queue = ConcurrentLinkedQueue<MediaJob>()
    private val batchStatsMap = ConcurrentHashMap<String, BatchStats>()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-download-worker").apply { isDaemon = true }
    }
    private val thumbExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-thumb").apply { isDaemon = true }
    }

    private val isProcessing = AtomicBoolean(false)
    private val activeProcessId = AtomicReference<String?>(null)
    private val activeJobRef = AtomicReference<MediaJob?>(null)
    private val stopSignal = AtomicReference<String?>(null) // "PAUSE" or "CANCEL"
    private var lastNotifUpdateMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                pauseActiveJob()
                return START_NOT_STICKY
            }

            ACTION_CANCEL -> {
                cancelActiveOrPausedJob()
                return START_NOT_STICKY
            }

            ACTION_CLEAR_QUEUE -> {
                queue.clear()
                val paused = Prefs(this).loadPausedJob()
                if (paused != null && (paused.pendingBatchJson.isNotBlank() || paused.batchTotal > 1)) {
                    Prefs(this).savePausedJob(
                        paused.copy(
                            batchId = "",
                            batchIndex = 0,
                            batchTotal = 0,
                            batchSucceeded = 0,
                            batchFailed = 0,
                            pendingBatchJson = ""
                        )
                    )
                }
                if (paused?.batchId?.isNotBlank() == true) {
                    batchStatsMap.remove(paused.batchId)
                }
                DownloadRepository.activeDownload?.let { cur ->
                    DownloadRepository.updateActive(
                        cur.copy(
                            queuedTitles = emptyList(),
                            batchIndex = if (cur.phase == DownloadPhase.PAUSED) 0 else cur.batchIndex,
                            batchTotal = if (cur.phase == DownloadPhase.PAUSED) 0 else cur.batchTotal
                        )
                    )
                }
                return START_NOT_STICKY
            }

            ACTION_RESUME -> {
                val paused = Prefs(this).loadPausedJob()
                if (paused == null) {
                    enterForegroundMinimalAndStop()
                    return START_NOT_STICKY
                }
                Prefs(this).savePausedJob(null)
                if (paused.batchTotal > 1 && paused.batchId.isNotBlank()) {
                    batchStatsMap[paused.batchId] = BatchStats(
                        total = paused.batchTotal,
                        succeeded = paused.batchSucceeded,
                        failed = paused.batchFailed,
                        kind = paused.kind
                    )
                }
                val job = MediaJob(
                    id = paused.jobId.ifBlank { UUID.randomUUID().toString() },
                    partialKey = paused.partialKey.ifBlank { makePartialKey(paused.url, paused.formatLabel) },
                    url = paused.url,
                    titleHint = paused.title,
                    kind = paused.kind,
                    formatSelector = paused.formatSelector,
                    sortSpec = paused.sortSpec,
                    audioFormat = paused.audioFormat,
                    formatLabel = paused.formatLabel,
                    trimStart = paused.trimStart,
                    trimEnd = paused.trimEnd,
                    includeSubtitles = paused.includeSubtitles,
                    downloadPlaylist = paused.downloadPlaylist,
                    preThumbPath = paused.thumbnailPath,
                    infoJsonPath = paused.infoJsonPath,
                    batchId = paused.batchId,
                    batchIndex = paused.batchIndex,
                    batchTotal = paused.batchTotal,
                    directVideoUrl = paused.directVideoUrl,
                    directAudioUrl = paused.directAudioUrl,
                    directVideoMime = paused.directVideoMime,
                    directAudioMime = paused.directAudioMime,
                    directUserAgent = paused.directUserAgent,
                    directVideoBytes = paused.directVideoBytes,
                    directAudioBytes = paused.directAudioBytes,
                    uploader = paused.uploader
                )
                val restoredBatch = parsePendingBatchJobs(paused)
                // Re-insert resumed job + its remaining batch items at the front while preserving any newly queued items!
                val remaining = ArrayList<MediaJob>()
                while (true) remaining.add(queue.poll() ?: break)
                queue.offer(job)
                restoredBatch.forEach { queue.offer(it) }
                remaining.forEach { queue.offer(it) }
                activateQueue(job, initialProgress = paused.progress)
            }

            ACTION_ENQUEUE -> {
                val url = intent.getStringExtra(EXTRA_URL)?.trim()
                if (url.isNullOrBlank()) {
                    enterForegroundMinimalAndStop()
                    return START_NOT_STICKY
                }
                val kind = MediaKind.fromId(intent.getIntExtra(EXTRA_KIND, MediaKind.VIDEO.id))
                val formatLabel = intent.getStringExtra(EXTRA_FORMAT_LABEL).orEmpty()
                    .ifBlank { if (kind == MediaKind.AUDIO) "Audio" else "Video" }
                val partialKey = makePartialKey(url, formatLabel)
                cleanupPausedFilesIfSameKey(setOf(partialKey))
                val job = MediaJob(
                    id = UUID.randomUUID().toString(),
                    partialKey = partialKey,
                    url = url,
                    titleHint = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                        .ifBlank { UrlExtractor.hostLabel(url) },
                    kind = kind,
                    formatSelector = intent.getStringExtra(EXTRA_FORMAT_SELECTOR).orEmpty(),
                    sortSpec = intent.getStringExtra(EXTRA_SORT_SPEC).orEmpty(),
                    audioFormat = intent.getStringExtra(EXTRA_AUDIO_FORMAT).orEmpty(),
                    formatLabel = formatLabel,
                    trimStart = intent.getStringExtra(EXTRA_TRIM_START).orEmpty(),
                    trimEnd = intent.getStringExtra(EXTRA_TRIM_END).orEmpty(),
                    includeSubtitles = intent.getBooleanExtra(EXTRA_SUBTITLES, false),
                    downloadPlaylist = intent.getBooleanExtra(EXTRA_PLAYLIST, false),
                    preThumbPath = intent.getStringExtra(EXTRA_THUMB_PATH),
                    infoJsonPath = intent.getStringExtra(EXTRA_INFO_JSON_PATH),
                    directVideoUrl = intent.getStringExtra(EXTRA_DIRECT_VIDEO_URL),
                    directAudioUrl = intent.getStringExtra(EXTRA_DIRECT_AUDIO_URL),
                    directVideoMime = intent.getStringExtra(EXTRA_DIRECT_VIDEO_MIME).orEmpty(),
                    directAudioMime = intent.getStringExtra(EXTRA_DIRECT_AUDIO_MIME).orEmpty(),
                    directUserAgent = intent.getStringExtra(EXTRA_DIRECT_UA).orEmpty(),
                    directVideoBytes = intent.getLongExtra(EXTRA_DIRECT_VIDEO_BYTES, 0L),
                    directAudioBytes = intent.getLongExtra(EXTRA_DIRECT_AUDIO_BYTES, 0L),
                    uploader = intent.getStringExtra(EXTRA_UPLOADER).orEmpty()
                )
                enqueueJob(job)
            }

            ACTION_ENQUEUE_BATCH -> {
                val rawBatch = intent.getStringExtra(EXTRA_BATCH_JSON).orEmpty()
                val entries = parseBatchJson(rawBatch)
                if (entries.isEmpty()) {
                    enterForegroundMinimalAndStop()
                    return START_NOT_STICKY
                }
                val kind = MediaKind.fromId(intent.getIntExtra(EXTRA_KIND, MediaKind.VIDEO.id))
                val sortSpec = intent.getStringExtra(EXTRA_SORT_SPEC).orEmpty()
                val audioFormat = intent.getStringExtra(EXTRA_AUDIO_FORMAT).orEmpty()
                val formatLabel = intent.getStringExtra(EXTRA_FORMAT_LABEL).orEmpty()
                    .ifBlank { if (kind == MediaKind.AUDIO) "Audio" else "Video" }
                val batchKeys = entries.mapTo(HashSet()) { makePartialKey(it.url, formatLabel) }
                cleanupPausedFilesIfSameKey(batchKeys)
                val total = entries.size
                val batchId = UUID.randomUUID().toString()
                if (total > 1) {
                    batchStatsMap[batchId] = BatchStats(total = total, kind = kind)
                }
                val batchJobs = entries.mapIndexed { idx, entry ->
                    MediaJob(
                        id = UUID.randomUUID().toString(),
                        partialKey = makePartialKey(entry.url, formatLabel),
                        url = entry.url,
                        titleHint = entry.title.ifBlank { UrlExtractor.hostLabel(entry.url) },
                        kind = kind,
                        formatSelector = "",
                        sortSpec = sortSpec,
                        audioFormat = audioFormat,
                        formatLabel = formatLabel,
                        trimStart = "",
                        trimEnd = "",
                        includeSubtitles = false,
                        downloadPlaylist = false,
                        preThumbPath = null,
                        infoJsonPath = null,
                        batchId = if (total > 1) batchId else "",
                        batchIndex = if (total > 1) idx + 1 else 0,
                        batchTotal = if (total > 1) total else 0
                    )
                }
                enqueueBatchJobs(batchJobs)
            }

            ACTION_ENQUEUE_SLIDES -> {
                val rawSlides = intent.getStringExtra(EXTRA_SLIDES_JSON).orEmpty()
                val slides = parseSlidesJson(rawSlides)
                if (slides.isEmpty()) {
                    enterForegroundMinimalAndStop()
                    return START_NOT_STICKY
                }
                val sourceUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Photo" }
                val label = if (slides.size == 1) {
                    if (slides.first().isVideo) "Video" else "Photo"
                } else {
                    "${slides.size} items"
                }
                val partialKey = makePartialKey(sourceUrl, label)
                cleanupPausedFilesIfSameKey(setOf(partialKey))
                val job = MediaJob(
                    id = UUID.randomUUID().toString(),
                    partialKey = partialKey,
                    url = sourceUrl,
                    titleHint = title,
                    kind = if (slides.all { !it.isVideo }) MediaKind.PHOTO else MediaKind.VIDEO,
                    formatSelector = "",
                    sortSpec = "",
                    audioFormat = "",
                    formatLabel = label,
                    trimStart = "",
                    trimEnd = "",
                    includeSubtitles = false,
                    downloadPlaylist = false,
                    preThumbPath = intent.getStringExtra(EXTRA_THUMB_PATH),
                    directSlides = slides
                )
                enqueueJob(job)
            }

            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun cleanupPausedFilesIfSameKey(partialKeys: Set<String>) {
        val oldPaused = Prefs(this).loadPausedJob() ?: return
        if (oldPaused.partialKey.isBlank() || oldPaused.partialKey !in partialKeys) return
        clearPausedRecordAndFiles(oldPaused)
    }

    private fun cleanupAllPausedFiles() {
        val oldPaused = Prefs(this).loadPausedJob() ?: return
        clearPausedRecordAndFiles(oldPaused)
    }

    private fun clearPausedRecordAndFiles(oldPaused: PausedDownloadRecord) {
        Prefs(this).savePausedJob(null)
        if (oldPaused.batchId.isNotBlank()) {
            batchStatsMap.remove(oldPaused.batchId)
        }
        if (oldPaused.partialKey.isNotBlank()) {
            try {
                File(filesDir, "partial/${oldPaused.partialKey}").deleteRecursively()
            } catch (_: Throwable) {
            }
        }
    }

    private fun clearPausedRecordIfMatches(job: MediaJob) {
        val saved = Prefs(this).loadPausedJob() ?: return
        if (saved.partialKey == job.partialKey || saved.jobId == job.id) {
            Prefs(this).savePausedJob(null)
        }
    }

    private fun toPausedActiveDownload(paused: PausedDownloadRecord): ActiveDownload =
        ActiveDownload(
            jobId = paused.jobId,
            partialKey = paused.partialKey,
            url = paused.url,
            title = paused.title,
            kind = paused.kind,
            formatLabel = paused.formatLabel,
            phase = DownloadPhase.PAUSED,
            progress = paused.progress,
            statusNote = paused.reason,
            thumbnailPath = paused.thumbnailPath,
            queuedTitles = Prefs.parsePendingBatchTitles(paused.pendingBatchJson),
            batchIndex = paused.batchIndex,
            batchTotal = paused.batchTotal
        )

    private fun enqueueJob(job: MediaJob) {
        queue.offer(job)
        activateQueue(job, initialProgress = -1f)
    }

    private fun enqueueBatchJobs(jobs: List<MediaJob>) {
        if (jobs.isEmpty()) return
        jobs.forEach { queue.offer(it) }
        activateQueue(jobs.first(), initialProgress = -1f)
    }

    private fun activateQueue(leadJob: MediaJob, initialProgress: Float) {
        val existing = DownloadRepository.activeDownload
        if (existing == null || existing.phase == DownloadPhase.PAUSED) {
            val initial = ActiveDownload(
                jobId = leadJob.id,
                partialKey = leadJob.partialKey,
                url = leadJob.url,
                title = leadJob.titleHint,
                kind = leadJob.kind,
                formatLabel = formatBadgeForJob(leadJob),
                phase = DownloadPhase.PREPARING,
                progress = initialProgress,
                thumbnailPath = leadJob.preThumbPath,
                queuedTitles = queue.drop(1).map { it.titleHint },
                canPause = leadJob.directSlides.isEmpty(),
                batchIndex = leadJob.batchIndex,
                batchTotal = leadJob.batchTotal
            )
            DownloadRepository.updateActive(initial)
            enterForeground(initial)
        } else {
            val updated = existing.copy(queuedTitles = queue.map { it.titleHint })
            DownloadRepository.updateActive(updated)
            enterForeground(updated)
        }
        drainQueue()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "FGS dataSync timeout reached (startId=$startId, fgsType=$fgsType)")
        val job = activeJobRef.get()
        if (job != null) {
            if (job.directSlides.isEmpty()) {
                stopSignal.compareAndSet(null, "PAUSE")
                val cur = DownloadRepository.activeDownload
                if (cur != null && cur.jobId == job.id) {
                    val pctLabel = if (cur.progress > 0f) {
                        "Paused at ${String.format("%.1f%%", cur.progress)}"
                    } else {
                        "Paused (time limit)"
                    }
                    persistPausedState(job, cur, cur.progress.coerceAtLeast(0f), pctLabel)
                }
            } else {
                stopSignal.compareAndSet(null, "CANCEL")
            }
            DirectMediaEngine.abortActiveConnections()
            activeProcessId.get()?.let { pid ->
                try {
                    YoutubeDL.getInstance().destroyProcessById(pid)
                } catch (_: Throwable) {
                }
            }
        }
        stopForegroundCleanly()
        stopSelf()
    }

    override fun onDestroy() {
        stopSignal.compareAndSet(null, "CANCEL")
        DirectMediaEngine.abortActiveConnections()
        activeProcessId.get()?.let { pid ->
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Throwable) {
            }
        }
        queue.clear()
        worker.shutdownNow()
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun drainQueue() {
        if (!isProcessing.compareAndSet(false, true)) return
        worker.execute {
            try {
                while (true) {
                    val job = queue.poll() ?: break
                    if (job.directSlides.isNotEmpty()) {
                        runDirectSlidesJob(job)
                    } else if (shouldTryDirectNative(job)) {
                        runDirectMediaJob(job)
                    } else {
                        runYtDlpJob(job)
                    }
                    if (DownloadRepository.activeDownload?.phase == DownloadPhase.PAUSED) {
                        break
                    }
                }
            } finally {
                isProcessing.set(false)
                val cur = DownloadRepository.activeDownload
                if (cur?.phase == DownloadPhase.PAUSED) {
                    // Pending batch entries are already persisted in Prefs; drop foreground and stop cleanly
                    queue.clear()
                    stopForegroundCleanly()
                    stopSelf()
                } else if (queue.isEmpty()) {
                    val savedPaused = Prefs(this).loadPausedJob()
                    if (savedPaused != null) {
                        DownloadRepository.updateActive(toPausedActiveDownload(savedPaused))
                    } else {
                        DownloadRepository.updateActive(null)
                    }
                    stopForegroundCleanly()
                    stopSelf()
                } else {
                    drainQueue()
                }
            }
        }
    }

    private fun runDirectSlidesJob(job: MediaJob) {
        stopSignal.set(null)
        activeJobRef.set(job)
        val total = job.directSlides.size
        var savedCount = 0
        var lastRecent: RecentDownload? = null

        val stagingDir = File(cacheDir, "slides_${job.id}").apply { mkdirs() }
        try {
            job.directSlides.forEachIndexed { idx, slide ->
                if (stopSignal.get() == "CANCEL") {
                    DownloadRepository.emitMessage("Download cancelled")
                    return
                }
                val pct = ((idx.toFloat() / total.toFloat()) * 100f)
                val state = ActiveDownload(
                    jobId = job.id,
                    partialKey = job.partialKey,
                    url = job.url,
                    title = job.titleHint,
                    kind = if (slide.isVideo) MediaKind.VIDEO else MediaKind.PHOTO,
                    formatLabel = if (total > 1) "Slide ${idx + 1}/$total" else job.formatLabel,
                    phase = DownloadPhase.DOWNLOADING,
                    progress = pct,
                    statusNote = "Saving ${idx + 1} of $total…",
                    thumbnailPath = job.preThumbPath,
                    queuedTitles = queue.map { it.titleHint },
                    canPause = false
                )
                DownloadRepository.updateActive(state)
                updateForegroundNotification(state, force = true)

                val ext = if (slide.isVideo) "mp4" else "jpg"
                val suffix = if (total > 1) "_${idx + 1}" else ""
                val safeBase = sanitizeFileName(job.titleHint).take(64).trimEnd('.', ' ').ifBlank { "Falcon" }
                val tempFile = File(stagingDir, "$safeBase$suffix.$ext")
                tempFile.parentFile?.mkdirs()
                val isIgSlide = isInstagramSlideUrl(slide.downloadUrl, job.url)
                val slideUa = if (isIgSlide) CookieStore.WEBVIEW_UA else null
                val slideCookies = if (isIgSlide) loadInstagramCookieHeader() else null
                val downloadedFile = downloadDirectFile(
                    urlStr = slide.downloadUrl,
                    dest = tempFile,
                    userAgent = slideUa,
                    cookieHeader = slideCookies,
                    detectImageExt = !slide.isVideo
                ) { filePct, speedText ->
                    val overallPct = ((idx.toFloat() + filePct / 100f) / total.toFloat()) * 100f
                    val live = state.copy(
                        progress = overallPct.coerceIn(0f, 100f),
                        speedText = speedText,
                        statusNote = if (total > 1) "Saving ${idx + 1} of $total…" else ""
                    )
                    DownloadRepository.updateActive(live)
                    updateForegroundNotification(live, force = false)
                }

                if (stopSignal.get() == "CANCEL") {
                    DownloadRepository.emitMessage("Download cancelled")
                    return
                }

                val itemKind = if (slide.isVideo) MediaKind.VIDEO else MediaKind.PHOTO
                val saved = MediaStoreSaver.saveToGallery(
                    context = this,
                    sourceFile = downloadedFile,
                    kind = itemKind,
                    jobId = "${job.id}_$idx",
                    preFetchedThumb = null
                )
                val itemTitle = if (total > 1) "${job.titleHint} (${idx + 1}/$total)" else job.titleHint
                val recent = RecentDownload(
                    id = "${job.id}_$idx",
                    title = itemTitle,
                    sourceUrl = job.url,
                    mediaUri = saved.uri.toString(),
                    filePath = saved.displayPath,
                    mimeType = saved.mimeType,
                    kind = itemKind,
                    fileSizeBytes = saved.sizeBytes,
                    thumbnailPath = saved.thumbnailPath,
                    timestampMs = System.currentTimeMillis()
                )
                DownloadRepository.addRecent(this, recent)
                lastRecent = recent
                savedCount++
            }
            if (savedCount > 0) {
                val destLabel = if (job.directSlides.all { !it.isVideo }) "Pictures/Falcon" else "Gallery/Falcon"
                DownloadRepository.emitMessage(
                    if (savedCount == 1) "Saved to $destLabel" else "Saved $savedCount items to $destLabel"
                )
                lastRecent?.let { postCompletionNotification(it) }
            }
        } catch (t: Throwable) {
            if (stopSignal.get() == "CANCEL" || t is InterruptedException || t is DirectMediaEngine.StoppedException) {
                DownloadRepository.emitMessage("Download cancelled")
            } else {
                Log.e(TAG, "Direct slide download failed: ${t.message}")
                DownloadRepository.emitMessage("Failed to save photo — check connection")
            }
        } finally {
            activeJobRef.set(null)
            stagingDir.deleteRecursively()
        }
    }

    private fun shouldTryDirectNative(job: MediaJob): Boolean {
        if (job.trimStart.isNotBlank() || job.trimEnd.isNotBlank()) return false
        if (job.includeSubtitles || job.downloadPlaylist) return false
        val prefs = Prefs(this)
        if (prefs.skipSponsors && UrlExtractor.isYouTubeUrl(job.url)) return false
        if (!job.directVideoUrl.isNullOrBlank() || !job.directAudioUrl.isNullOrBlank()) return true
        // Quick Download, Share Sheet, and Playlists/Batch resolve direct URLs on the fly!
        if (UrlExtractor.isYouTubeUrl(job.url)) return true
        if (UrlExtractor.isXUrl(job.url)) return true
        if (UrlExtractor.isInstagramUrl(job.url) &&
            !UrlExtractor.isInstagramStoryUrl(job.url) &&
            !UrlExtractor.isInstagramPostPath(job.url)
        ) {
            return true
        }
        return false
    }

    private fun parseMaxHeightFromSortSpec(sortSpec: String): Int {
        val m = Regex("""res:(\d+)""").find(sortSpec) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(96)
            .ifBlank { "Falcon_${System.currentTimeMillis()}" }

    /**
     * Ultra-fast Native Kotlin direct downloader (v1.0.0):
     * Starts downloading YouTube (up to 4K + Audio), X/Twitter MP4, & Instagram Reels in ~1-2s
     * with 2 MB resumable chunks, true Pause/Resume, hardware MediaMuxer / native libffmpeg.so merge,
     * and seamless transparent fallback to `yt-dlp` if any direct HTTP stream fails!
     */
    private fun runDirectMediaJob(initialJob: MediaJob) {
        var job = initialJob
        activeProcessId.set(null)
        activeJobRef.set(job)
        stopSignal.set(null)

        val partialDir = File(filesDir, "partial/${job.partialKey}").apply { mkdirs() }
        var current = ActiveDownload(
            jobId = job.id,
            partialKey = job.partialKey,
            url = job.url,
            title = job.titleHint,
            kind = job.kind,
            formatLabel = formatBadgeForJob(job),
            phase = DownloadPhase.PREPARING,
            progress = -1f,
            statusNote = "Connecting…",
            thumbnailPath = job.preThumbPath,
            queuedTitles = queue.map { it.titleHint },
            canPause = true,
            batchIndex = job.batchIndex,
            batchTotal = job.batchTotal
        )
        DownloadRepository.updateActive(current)
        updateForegroundNotification(current, force = true)

        var lastProgressPct = 0f
        var didInitialResolve = false
        var refreshedOnce = false
        val tStart = SystemClock.elapsedRealtime()

        try {
            // Resolve direct URLs on-the-fly for Quick / Share / Playlist Batch jobs (YouTube, Instagram Reels, X/Twitter)
            if (job.directVideoUrl.isNullOrBlank() && job.directAudioUrl.isNullOrBlank()) {
                didInitialResolve = true
                val resolved = resolveDirectQuickForJob(job)
                if (stopSignal.get() != null) {
                    handleStopSignal(job, current, lastProgressPct, partialDir)
                    return
                }
                if (resolved == null) {
                    Log.i(TAG, "Direct quick resolve returned null, falling back to yt-dlp for ${job.url}")
                    runYtDlpJob(job)
                    return
                }
                job = job.copy(
                    titleHint = resolved.title,
                    uploader = resolved.uploader,
                    preThumbPath = job.preThumbPath ?: resolved.localThumbPath,
                    directVideoUrl = resolved.videoUrl,
                    directAudioUrl = resolved.audioUrl,
                    directVideoMime = resolved.videoMime,
                    directAudioMime = resolved.audioMime,
                    directUserAgent = resolved.userAgent,
                    directVideoBytes = resolved.videoBytes,
                    directAudioBytes = resolved.audioBytes,
                    formatLabel = resolved.formatLabel
                )
                activeJobRef.set(job)
                current = current.copy(
                    title = job.titleHint,
                    formatLabel = formatBadgeForJob(job),
                    thumbnailPath = job.preThumbPath
                )
                DownloadRepository.updateActive(current)
                updateForegroundNotification(current, force = true)
            }

            var videoUrl = job.directVideoUrl?.takeIf { it.startsWith("http") }
            var audioUrl = job.directAudioUrl?.takeIf { it.startsWith("http") }
            if (job.kind == MediaKind.AUDIO && audioUrl == null) {
                runYtDlpJob(job)
                return
            }
            if (job.kind != MediaKind.AUDIO && videoUrl == null) {
                runYtDlpJob(job)
                return
            }

            val videoPart = File(partialDir, "video.part")
            val audioPart = File(partialDir, "audio.part")
            var needVideo = job.kind != MediaKind.AUDIO && videoUrl != null
            var needAudio = (job.kind == MediaKind.AUDIO || audioUrl != null) && audioUrl != null

            var vEst = if (needVideo) job.directVideoBytes.coerceAtLeast(0L) else 0L
            var aEst = if (needAudio) job.directAudioBytes.coerceAtLeast(0L) else 0L

            val vDone = java.util.concurrent.atomic.AtomicLong(0L)
            val vTotal = java.util.concurrent.atomic.AtomicLong(vEst)
            val aDone = java.util.concurrent.atomic.AtomicLong(0L)
            val aTotal = java.util.concurrent.atomic.AtomicLong(aEst)

            val progressLock = Any()
            var lastEmitMs = 0L
            var windowStartMs = SystemClock.elapsedRealtime()
            var windowStartBytes = -1L
            var smoothedBps = 0.0
            var loggedFirstByte = false

            fun emitCombinedProgress(force: Boolean = false) {
                synchronized(progressLock) {
                    val now = SystemClock.elapsedRealtime()
                    val totalDone = vDone.get() + aDone.get()
                    val totalAll = (vTotal.get() + aTotal.get()).coerceAtLeast(totalDone)
                    if (windowStartBytes < 0L) {
                        windowStartBytes = totalDone
                        windowStartMs = now
                    }
                    if (!loggedFirstByte && totalDone > windowStartBytes) {
                        loggedFirstByte = true
                        Log.i(TAG, "Direct turbo first bytes in ${now - tStart}ms (${job.titleHint})")
                    }
                    if (!force && now - lastEmitMs < 180L) return
                    lastEmitMs = now

                    // Keep combined progress strictly monotonic (scale Step 1 to 0..90% when audio size is not yet known)
                    val scaledRawPct = if (totalAll > 0L) {
                        val base = ((totalDone.toDouble() / totalAll.toDouble()) * 100.0).toFloat()
                        if (needAudio && aTotal.get() == 0L) {
                            (base * 0.90f).coerceIn(0f, 90f)
                        } else {
                            base.coerceIn(0f, 99.9f)
                        }
                    } else -1f
                    val pct = if (scaledRawPct >= 0f) maxOf(lastProgressPct, scaledRawPct) else -1f
                    if (pct >= 0f) lastProgressPct = pct

                    // Responsive 1.5s rolling EMA speed calculation (reacts immediately to full Wi-Fi speed!)
                    val dtMs = now - windowStartMs
                    if (dtMs >= 450L) {
                        val deltaBytes = (totalDone - windowStartBytes).coerceAtLeast(0L)
                        val instantBps = deltaBytes / (dtMs / 1000.0)
                        smoothedBps = if (smoothedBps <= 1.0) instantBps else (smoothedBps * 0.45 + instantBps * 0.55)
                        if (dtMs >= 1600L) {
                            windowStartMs = now
                            windowStartBytes = totalDone
                        }
                    }

                    val bps = smoothedBps
                    val speedText = when {
                        bps >= 1024.0 * 1024.0 -> String.format("%.1f MiB/s", bps / (1024.0 * 1024.0))
                        bps >= 1024.0 -> String.format("%.0f KiB/s", bps / 1024.0)
                        else -> ""
                    }
                    val remaining = (totalAll - totalDone).coerceAtLeast(0L)
                    val etaSec = if (bps > 1024.0 && remaining > 0L) (remaining / bps).toLong() else 0L
                    val etaText = formatEta(etaSec)

                    current = current.copy(
                        phase = DownloadPhase.DOWNLOADING,
                        progress = pct,
                        speedText = speedText,
                        etaText = etaText,
                        statusNote = "",
                        queuedTitles = queue.map { it.titleHint }
                    )
                    DownloadRepository.updateActive(current)
                    updateForegroundNotification(current, force = force)
                }
            }

            // Steps 1 & 2: Download streams; on 403/410 expired signed URL, re-resolve ONCE while preserving matching partial chunks!
            while (true) {
                try {
                    if (needVideo) {
                        DirectMediaEngine.downloadChunked(
                            urlStr = videoUrl!!,
                            destFile = videoPart,
                            userAgent = job.directUserAgent,
                            expectedBytes = vEst,
                            stopCheck = { stopSignal.get() }
                        ) { done, tot ->
                            vDone.set(done)
                            if (tot > 0L) vTotal.set(tot)
                            emitCombinedProgress(false)
                        }
                    }

                    if (needAudio) {
                        DirectMediaEngine.downloadChunked(
                            urlStr = audioUrl!!,
                            destFile = audioPart,
                            userAgent = job.directUserAgent,
                            expectedBytes = aEst,
                            stopCheck = { stopSignal.get() }
                        ) { done, tot ->
                            aDone.set(done)
                            if (tot > 0L) aTotal.set(tot)
                            emitCombinedProgress(false)
                        }
                    }
                    break
                } catch (he: DirectMediaEngine.HttpStatusException) {
                    val canRefresh = (he.code == 403 || he.code == 410) &&
                        !refreshedOnce &&
                        (!didInitialResolve || SystemClock.elapsedRealtime() - tStart > 15_000L)
                    if (!canRefresh) throw he

                    refreshedOnce = true
                    stopSignal.get()?.let {
                        handleStopSignal(job, current, lastProgressPct, partialDir)
                        return
                    }
                    current = current.copy(
                        statusNote = "Refreshing link…",
                        speedText = "",
                        etaText = ""
                    )
                    DownloadRepository.updateActive(current)
                    updateForegroundNotification(current, force = true)

                    val refreshed = try {
                        resolveDirectQuickForJob(job)
                    } catch (t: Throwable) {
                        if (stopSignal.get() != null) {
                            handleStopSignal(job, current, lastProgressPct, partialDir)
                            return
                        }
                        Log.w(TAG, "Direct URL refresh failed (${t.message})")
                        null
                    }
                    stopSignal.get()?.let {
                        handleStopSignal(job, current, lastProgressPct, partialDir)
                        return
                    }
                    val nextVideoUrl = refreshed?.videoUrl?.takeIf { it.startsWith("http") }
                    val nextAudioUrl = refreshed?.audioUrl?.takeIf { it.startsWith("http") }
                    val usable = refreshed != null && (
                        (job.kind == MediaKind.AUDIO && nextAudioUrl != null) ||
                            (job.kind != MediaKind.AUDIO && nextVideoUrl != null)
                        )
                    if (!usable) throw he

                    // Keep existing `.chunks` / `.part` intact whenever expected byte lengths still match!
                    if (refreshed!!.videoBytes > 0L && job.directVideoBytes > 0L && refreshed.videoBytes != job.directVideoBytes) {
                        deletePartSidecars(videoPart)
                        vDone.set(0L)
                    }
                    if (refreshed.audioBytes > 0L && job.directAudioBytes > 0L && refreshed.audioBytes != job.directAudioBytes) {
                        deletePartSidecars(audioPart)
                        aDone.set(0L)
                    }

                    job = job.copy(
                        titleHint = refreshed.title.ifBlank { job.titleHint },
                        uploader = refreshed.uploader.ifBlank { job.uploader },
                        preThumbPath = job.preThumbPath ?: refreshed.localThumbPath,
                        directVideoUrl = refreshed.videoUrl,
                        directAudioUrl = refreshed.audioUrl,
                        directVideoMime = refreshed.videoMime,
                        directAudioMime = refreshed.audioMime,
                        directUserAgent = refreshed.userAgent,
                        directVideoBytes = refreshed.videoBytes,
                        directAudioBytes = refreshed.audioBytes,
                        formatLabel = refreshed.formatLabel.ifBlank { job.formatLabel }
                    )
                    activeJobRef.set(job)
                    videoUrl = nextVideoUrl
                    audioUrl = nextAudioUrl
                    needVideo = job.kind != MediaKind.AUDIO && videoUrl != null
                    needAudio = (job.kind == MediaKind.AUDIO || audioUrl != null) && audioUrl != null
                    vEst = if (needVideo) job.directVideoBytes.coerceAtLeast(0L) else 0L
                    aEst = if (needAudio) job.directAudioBytes.coerceAtLeast(0L) else 0L
                    if (vEst > 0L) vTotal.set(vEst)
                    if (aEst > 0L) aTotal.set(aEst)
                    current = current.copy(
                        title = job.titleHint,
                        formatLabel = formatBadgeForJob(job),
                        thumbnailPath = job.preThumbPath,
                        statusNote = ""
                    )
                    DownloadRepository.updateActive(current)
                    updateForegroundNotification(current, force = true)
                    Log.i(TAG, "Re-resolved expired direct URL (HTTP ${he.code}) for ${job.url}, resuming partial files")
                }
            }

            stopSignal.get()?.let {
                handleStopSignal(job, current, lastProgressPct, partialDir)
                return
            }

            // Step 3: Hardware MediaMuxer / Native FFmpeg merge or audio finalization (ZERO Python!)
            val safeTitle = sanitizeFileName(job.titleHint)
            val prefs = Prefs(this)
            val savedThumbCandidate = job.preThumbPath?.let { File(it).takeIf { f -> f.exists() && f.length() > 0L } }

            val finalFile: File = if (job.kind == MediaKind.AUDIO) {
                current = current.copy(
                    phase = DownloadPhase.PROCESSING,
                    progress = -1f,
                    speedText = "",
                    etaText = "",
                    statusNote = if (job.audioFormat.equals("mp3", true)) "Converting to MP3…" else "Finalizing audio…"
                )
                DownloadRepository.updateActive(current)
                updateForegroundNotification(current, force = true)

                DirectMediaEngine.finalizeAudio(
                    context = this,
                    inputFile = audioPart,
                    inputMime = job.directAudioMime,
                    outDir = partialDir,
                    safeTitle = safeTitle,
                    audioFormat = job.audioFormat,
                    title = job.titleHint,
                    uploader = job.uploader,
                    thumbFile = savedThumbCandidate,
                    embedCover = prefs.embedAudioCover
                )
            } else if (needAudio) {
                current = current.copy(
                    phase = DownloadPhase.PROCESSING,
                    progress = -1f,
                    speedText = "",
                    etaText = "",
                    statusNote = "Merging streams…"
                )
                DownloadRepository.updateActive(current)
                updateForegroundNotification(current, force = true)

                val mergedOut = File(partialDir, "$safeTitle.mp4")
                DirectMediaEngine.muxVideoAndAudio(
                    context = this,
                    videoFile = videoPart,
                    audioFile = audioPart,
                    outFile = mergedOut,
                    videoMime = job.directVideoMime,
                    audioMime = job.directAudioMime
                )
                mergedOut
            } else {
                // Single muxed progressive MP4 (Instagram Reel, X video, or YouTube 360p) -> instant!
                val singleOut = File(partialDir, "$safeTitle.mp4")
                if (!videoPart.renameTo(singleOut)) {
                    videoPart.copyTo(singleOut, overwrite = true)
                }
                singleOut
            }

            // Step 4: Save to Android Gallery / Music via MediaStore
            current = current.copy(
                phase = DownloadPhase.SAVING,
                progress = 100f,
                speedText = "",
                etaText = "",
                statusNote = "Saving to gallery…"
            )
            DownloadRepository.updateActive(current)
            updateForegroundNotification(current, force = true)

            val saved = MediaStoreSaver.saveToGallery(
                context = this,
                sourceFile = finalFile,
                kind = job.kind,
                jobId = job.id,
                preFetchedThumb = savedThumbCandidate
            )
            val recent = RecentDownload(
                id = job.id,
                title = job.titleHint,
                sourceUrl = job.url,
                mediaUri = saved.uri.toString(),
                filePath = saved.displayPath,
                mimeType = saved.mimeType,
                kind = job.kind,
                fileSizeBytes = saved.sizeBytes,
                thumbnailPath = saved.thumbnailPath,
                timestampMs = System.currentTimeMillis()
            )
            DownloadRepository.addRecent(this, recent)

            clearPausedRecordIfMatches(job)
            partialDir.deleteRecursively()
            Log.i(TAG, "Direct native download COMPLETE in ${SystemClock.elapsedRealtime() - tStart}ms (${saved.sizeBytes} bytes)")

            if (job.batchTotal > 1 && job.batchId.isNotBlank()) {
                recordBatchItemResult(job, succeeded = true, recent = recent)
            } else {
                val folderLabel = when (job.kind) {
                    MediaKind.AUDIO -> "Music/Falcon"
                    MediaKind.PHOTO -> "Pictures/Falcon"
                    MediaKind.VIDEO -> "Movies/Falcon"
                }
                DownloadRepository.emitMessage("Saved to $folderLabel")
                postCompletionNotification(recent)
            }
        } catch (_: DirectMediaEngine.StoppedException) {
            handleStopSignal(job, current, lastProgressPct, partialDir)
        } catch (he: DirectMediaEngine.HttpStatusException) {
            // Direct URL expired or returned 403/410 -> transparently fall back to backup yt-dlp engine!
            Log.w(TAG, "Direct HTTP ${he.code} for ${job.url}, falling back seamlessly to yt-dlp")
            partialDir.deleteRecursively()
            runYtDlpJob(job.copy(directVideoUrl = null, directAudioUrl = null))
        } catch (t: Throwable) {
            val sig = stopSignal.get()
            if (sig != null) {
                handleStopSignal(job, current, lastProgressPct, partialDir)
            } else if (isRecoverableNetworkError(t.message) && (lastProgressPct > 0f || hasPartFiles(partialDir))) {
                persistPausedState(job, current, lastProgressPct, "Connection lost · Tap Resume")
                DownloadRepository.emitMessage("Paused (network dropped) — tap Resume")
            } else {
                // Any unexpected direct-path failure -> silently fall back to backup yt-dlp engine!
                Log.w(TAG, "Direct path failed (${t.message}), falling back seamlessly to yt-dlp")
                partialDir.deleteRecursively()
                runYtDlpJob(job.copy(directVideoUrl = null, directAudioUrl = null))
            }
        } finally {
            activeJobRef.compareAndSet(job, null)
        }
    }

    private fun runYtDlpJob(job: MediaJob) {
        val processId = "fl_${job.id}"
        activeProcessId.set(processId)
        activeJobRef.set(job)
        stopSignal.set(null)

        val partialDir = File(filesDir, "partial/${job.partialKey}").apply { mkdirs() }
        val thumbFile = File(partialDir, "preview_thumb.jpg")

        var current = ActiveDownload(
            jobId = job.id,
            partialKey = job.partialKey,
            url = job.url,
            title = job.titleHint,
            kind = job.kind,
            formatLabel = formatBadgeForJob(job),
            phase = DownloadPhase.PREPARING,
            progress = -1f,
            thumbnailPath = job.preThumbPath,
            queuedTitles = queue.map { it.titleHint },
            canPause = true,
            batchIndex = job.batchIndex,
            batchTotal = job.batchTotal
        )
        DownloadRepository.updateActive(current)
        updateForegroundNotification(current, force = true)

        var lastProgressPct = 0f

        try {
            if (!FalconApp.awaitEngineReady(this)) {
                if (job.batchTotal > 1 && job.batchId.isNotBlank()) {
                    recordBatchItemResult(job, succeeded = false, failureDetail = "Download engine failed to initialize")
                } else {
                    DownloadRepository.emitMessage("Download engine failed to initialize")
                }
                return
            }
            if (stopSignal.get() != null) {
                handleStopSignal(job, current, lastProgressPct, partialDir)
                return
            }

            val prefs = Prefs(this)
            val usableInfoJson = job.infoJsonPath?.let { p ->
                val f = File(p)
                val fresh = System.currentTimeMillis() - f.lastModified() < 15L * 60L * 1000L
                if (f.exists() && f.length() > 100L && fresh && !job.downloadPlaylist) f else null
            }

            var extractedTitle: String? = null
            var thumbRequested = false

            val runExecute: (File?) -> Unit = { infoFile ->
                val request = buildRequest(job, partialDir, prefs, infoFile)
                Log.i(TAG, "Starting yt-dlp (cachedJson=${infoFile != null}): ${request.buildCommand().joinToString(" ")}")

                YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                    if (stopSignal.get() != null) return@execute
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("[download]")) {
                        Log.d(TAG, "yt-dlp: $trimmed")
                    }

                    if (trimmed.startsWith(PREFIX_META)) {
                        val payload = trimmed.removePrefix(PREFIX_META)
                        val parts = payload.split(META_SEP, limit = 2)
                        val rawTitle = parts.getOrNull(0)?.trim().orEmpty()
                        val thumbUrl = parts.getOrNull(1)?.trim().orEmpty()
                        if (rawTitle.isNotBlank() && rawTitle != "NA") {
                            extractedTitle = rawTitle
                            current = current.copy(title = rawTitle, queuedTitles = queue.map { it.titleHint })
                            DownloadRepository.updateActive(current)
                            updateForegroundNotification(current, force = true)
                        }
                        if (!thumbRequested && thumbUrl.startsWith("http")) {
                            thumbRequested = true
                            fetchThumbnailAsync(thumbUrl, thumbFile) { localPath ->
                                if (activeProcessId.get() == processId) {
                                    current = current.copy(thumbnailPath = localPath)
                                    DownloadRepository.updateActive(current)
                                }
                            }
                        }
                        return@execute
                    }

                    val isPost = trimmed.startsWith("[Merger]") ||
                        trimmed.startsWith("[ExtractAudio]") ||
                        trimmed.startsWith("[Fixup") ||
                        trimmed.startsWith("[EmbedThumbnail]") ||
                        trimmed.startsWith("[Metadata]") ||
                        trimmed.startsWith("[ModifyChapters]") ||
                        trimmed.startsWith("[ffmpeg]")

                    if (isPost) {
                        current = current.copy(
                            phase = DownloadPhase.PROCESSING,
                            progress = -1f,
                            speedText = "",
                            etaText = "",
                            statusNote = when {
                                trimmed.startsWith("[EmbedThumbnail]") -> "Embedding cover art…"
                                trimmed.startsWith("[ExtractAudio]") -> "Extracting audio…"
                                trimmed.startsWith("[ModifyChapters]") -> "Removing sponsors…"
                                else -> "Merging streams…"
                            },
                            queuedTitles = queue.map { it.titleHint }
                        )
                        DownloadRepository.updateActive(current)
                        updateForegroundNotification(current, force = true)
                        return@execute
                    }

                    // Live human-friendly stage hints during preparation (instead of frozen "Preparing...")
                    if (current.phase == DownloadPhase.PREPARING) {
                        val stageHint = when {
                            "[jsc:" in trimmed || "Solving JS" in trimmed -> "Unlocking stream…"
                            trimmed.startsWith("[info] Downloading") -> "Starting transfer…"
                            trimmed.startsWith("[youtube]") -> "Connecting to YouTube…"
                            trimmed.startsWith("[Instagram]") -> "Connecting to Instagram…"
                            else -> null
                        }
                        if (stageHint != null && stageHint != current.statusNote) {
                            current = current.copy(statusNote = stageHint)
                            DownloadRepository.updateActive(current)
                            updateForegroundNotification(current, force = false)
                        }
                    }

                    val speed = parseSpeed(trimmed)
                    val etaStr = formatEta(etaInSeconds)
                    // Fallback regex catches `[download] ~ 12.4%` or fragmented DASH lines when youtubedl-android passes -1f!
                    val validProgress = progress.takeIf { it >= 0f && it <= 100f }
                        ?: if (trimmed.startsWith("[download]")) parsePercentFallback(trimmed) else null

                    if (validProgress != null) {
                        lastProgressPct = validProgress
                        current = current.copy(
                            phase = DownloadPhase.DOWNLOADING,
                            progress = validProgress,
                            speedText = speed.ifEmpty { current.speedText },
                            etaText = etaStr.ifEmpty { current.etaText },
                            statusNote = "",
                            queuedTitles = queue.map { it.titleHint }
                        )
                        DownloadRepository.updateActive(current)
                        updateForegroundNotification(current, force = false)
                    } else if (trimmed.startsWith("[download]") && speed.isNotEmpty()) {
                        current = current.copy(
                            phase = DownloadPhase.DOWNLOADING,
                            speedText = speed,
                            etaText = etaStr.ifEmpty { current.etaText },
                            statusNote = ""
                        )
                        DownloadRepository.updateActive(current)
                        updateForegroundNotification(current, force = false)
                    }
                }
            }

            // Try instant `--load-info-json` first; if URL signature expired, transparently retry live URL!
            if (usableInfoJson != null) {
                try {
                    runExecute(usableInfoJson)
                } catch (e: Throwable) {
                    if (stopSignal.get() != null || e is YoutubeDL.CanceledException) throw e
                    Log.w(TAG, "Cached info-json failed (${e.message}), retrying live URL…")
                    runExecute(null)
                }
            } else {
                runExecute(null)
            }

            if (stopSignal.get() != null) {
                handleStopSignal(job, current, lastProgressPct, partialDir)
                return
            }

            val outputFiles = findOutputFiles(partialDir, job.kind)
            if (outputFiles.isEmpty()) {
                throw IllegalStateException("No output media file produced")
            }

            current = current.copy(
                title = extractedTitle ?: outputFiles.first().nameWithoutExtension,
                phase = DownloadPhase.SAVING,
                progress = 100f,
                speedText = "",
                etaText = "",
                statusNote = "Saving to gallery…"
            )
            DownloadRepository.updateActive(current)
            updateForegroundNotification(current, force = true)

            val savedThumbCandidate = thumbFile.takeIf { it.exists() && it.length() > 0 }
                ?: job.preThumbPath?.let { File(it).takeIf { f -> f.exists() && f.length() > 0 } }

            var lastRecent: RecentDownload? = null
            outputFiles.forEachIndexed { idx, file ->
                val itemId = if (outputFiles.size == 1) job.id else "${job.id}_$idx"
                val saved = MediaStoreSaver.saveToGallery(
                    context = this,
                    sourceFile = file,
                    kind = job.kind,
                    jobId = itemId,
                    preFetchedThumb = savedThumbCandidate
                )
                val title = if (outputFiles.size == 1) {
                    extractedTitle ?: file.nameWithoutExtension
                } else {
                    file.nameWithoutExtension
                }
                val recent = RecentDownload(
                    id = itemId,
                    title = title,
                    sourceUrl = job.url,
                    mediaUri = saved.uri.toString(),
                    filePath = saved.displayPath,
                    mimeType = saved.mimeType,
                    kind = job.kind,
                    fileSizeBytes = saved.sizeBytes,
                    thumbnailPath = saved.thumbnailPath,
                    timestampMs = System.currentTimeMillis()
                )
                DownloadRepository.addRecent(this, recent)
                lastRecent = recent
            }

            clearPausedRecordIfMatches(job)
            partialDir.deleteRecursively()
            Log.i(TAG, "Saved job ${job.id}: ${outputFiles.size} file(s)")

            if (job.batchTotal > 1 && job.batchId.isNotBlank()) {
                recordBatchItemResult(job, succeeded = true, recent = lastRecent)
            } else {
                val folderLabel = when (job.kind) {
                    MediaKind.AUDIO -> "Music/Falcon"
                    MediaKind.PHOTO -> "Pictures/Falcon"
                    MediaKind.VIDEO -> "Movies/Falcon"
                }
                val msg = if (outputFiles.size == 1) {
                    "Saved to $folderLabel"
                } else {
                    "Saved ${outputFiles.size} files to $folderLabel"
                }
                DownloadRepository.emitMessage(msg)
                lastRecent?.let { postCompletionNotification(it) }
            }
        } catch (_: YoutubeDL.CanceledException) {
            handleStopSignal(job, current, lastProgressPct, partialDir)
        } catch (t: Throwable) {
            val sig = stopSignal.get()
            if (sig != null) {
                handleStopSignal(job, current, lastProgressPct, partialDir)
            } else if (isRecoverableNetworkError(t.message) && (lastProgressPct > 0f || hasPartFiles(partialDir))) {
                persistPausedState(job, current, lastProgressPct, "Connection lost · Tap Resume")
                DownloadRepository.emitMessage("Paused (network dropped) — tap Resume")
            } else {
                Log.e(TAG, "Download failed for ${job.url}: ${t.message}")
                partialDir.deleteRecursively()
                val err = friendlyError(t.message)
                if (job.batchTotal > 1 && job.batchId.isNotBlank()) {
                    recordBatchItemResult(job, succeeded = false, failureDetail = err)
                } else if (job.batchTotal > 1) {
                    DownloadRepository.emitMessage("Skipped ${job.batchIndex}/${job.batchTotal}: $err")
                } else {
                    DownloadRepository.emitMessage(err)
                }
            }
        } finally {
            activeProcessId.compareAndSet(processId, null)
            activeJobRef.compareAndSet(job, null)
        }
    }

    private fun handleStopSignal(
        job: MediaJob,
        current: ActiveDownload,
        lastPct: Float,
        partialDir: File
    ) {
        when (stopSignal.get()) {
            "PAUSE" -> {
                val pctLabel = if (lastPct > 0f) "Paused at ${String.format("%.1f%%", lastPct)}" else "Paused"
                persistPausedState(job, current, lastPct, pctLabel)
                DownloadRepository.emitMessage("Download paused")
            }
            else -> {
                clearPausedRecordIfMatches(job)
                if (job.batchId.isNotBlank()) batchStatsMap.remove(job.batchId)
                partialDir.deleteRecursively()
                DownloadRepository.emitMessage("Download cancelled")
            }
        }
    }

    private fun resolveDirectQuickForJob(job: MediaJob): ResolvedDirectMedia? {
        val maxH = parseMaxHeightFromSortSpec(job.sortSpec)
        return when {
            UrlExtractor.isYouTubeUrl(job.url) -> MediaInspector.resolveYouTubeDirectQuick(
                ctx = this,
                url = job.url,
                kind = job.kind,
                maxHeight = maxH,
                audioFormat = job.audioFormat
            )
            UrlExtractor.isInstagramUrl(job.url) &&
                !UrlExtractor.isInstagramStoryUrl(job.url) &&
                !UrlExtractor.isInstagramPostPath(job.url) -> MediaInspector.resolveInstagramDirectQuick(
                ctx = this,
                url = job.url,
                kind = job.kind,
                audioFormat = job.audioFormat
            )
            UrlExtractor.isXUrl(job.url) -> MediaInspector.resolveXDirectQuick(
                ctx = this,
                url = job.url,
                kind = job.kind,
                maxHeight = maxH,
                audioFormat = job.audioFormat
            )
            else -> null
        }
    }

    private fun deletePartSidecars(partFile: File) {
        try { partFile.delete() } catch (_: Throwable) {}
        try { File(partFile.parentFile, "${partFile.name}.chunks").delete() } catch (_: Throwable) {}
        try { File(partFile.parentFile, "${partFile.name}.done").delete() } catch (_: Throwable) {}
    }

    private fun recordBatchItemResult(
        job: MediaJob,
        succeeded: Boolean,
        recent: RecentDownload? = null,
        failureDetail: String? = null
    ) {
        val stats = batchStatsMap[job.batchId] ?: return
        var doneSummary: Triple<String, String, RecentDownload?>? = null
        synchronized(stats) {
            if (succeeded) {
                stats.succeeded++
                if (recent != null) stats.lastRecent = recent
            } else {
                stats.failed++
            }
            val finished = (stats.succeeded + stats.failed >= stats.total) ||
                queue.none { it.batchId == job.batchId }
            if (finished) {
                batchStatsMap.remove(job.batchId)
                val folderLabel = when (stats.kind) {
                    MediaKind.AUDIO -> "Music/Falcon"
                    MediaKind.PHOTO -> "Pictures/Falcon"
                    MediaKind.VIDEO -> "Movies/Falcon"
                }
                val summary = when {
                    stats.failed == 0 -> "Batch complete (${stats.succeeded} saved) → $folderLabel"
                    stats.succeeded == 0 -> "Batch failed (${stats.failed} failed)"
                    else -> "Batch complete (${stats.succeeded} saved, ${stats.failed} failed) → $folderLabel"
                }
                val title = if (stats.failed > 0) "Batch finished" else "Batch complete"
                doneSummary = Triple(title, summary, stats.lastRecent)
            }
        }
        val finalSummary = doneSummary
        if (finalSummary != null) {
            val (title, msg, lastSaved) = finalSummary
            DownloadRepository.emitMessage(msg)
            lastSaved?.let {
                postCompletionNotification(
                    item = it,
                    titleOverride = title,
                    contentTextOverride = msg
                )
            }
        } else if (!succeeded && !failureDetail.isNullOrBlank()) {
            DownloadRepository.emitMessage("Skipped ${job.batchIndex}/${job.batchTotal}: $failureDetail")
        }
    }

    private fun serializePendingBatchJson(remaining: List<MediaJob>): String {
        if (remaining.isEmpty()) return ""
        val arr = JSONArray()
        remaining.forEach { m ->
            arr.put(JSONObject().apply {
                put("u", m.url)
                put("t", m.titleHint)
                put("k", m.kind.id)
                put("s", m.sortSpec)
                put("a", m.audioFormat)
                put("l", m.formatLabel)
                put("fs", m.formatSelector)
                put("ts", m.trimStart)
                put("te", m.trimEnd)
                put("sub", m.includeSubtitles)
                put("pl", m.downloadPlaylist)
                put("bid", m.batchId)
                put("bi", m.batchIndex)
                put("bt", m.batchTotal)
                if (!m.preThumbPath.isNullOrBlank()) put("tp", m.preThumbPath)
                if (!m.infoJsonPath.isNullOrBlank()) put("ij", m.infoJsonPath)
            })
        }
        return arr.toString()
    }

    private fun parsePendingBatchJobs(paused: PausedDownloadRecord): List<MediaJob> {
        val raw = paused.pendingBatchJson
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<MediaJob>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("u")
                if (!u.startsWith("http")) continue
                val label = o.optString("l", "").ifBlank { paused.formatLabel }
                list.add(
                    MediaJob(
                        id = UUID.randomUUID().toString(),
                        partialKey = makePartialKey(u, label),
                        url = u,
                        titleHint = o.optString("t", "").ifBlank { UrlExtractor.hostLabel(u) },
                        kind = MediaKind.fromId(o.optInt("k", paused.kind.id)),
                        formatSelector = o.optString("fs", ""),
                        sortSpec = o.optString("s", paused.sortSpec),
                        audioFormat = o.optString("a", paused.audioFormat),
                        formatLabel = label,
                        trimStart = o.optString("ts", ""),
                        trimEnd = o.optString("te", ""),
                        includeSubtitles = o.optBoolean("sub", false),
                        downloadPlaylist = o.optBoolean("pl", false),
                        preThumbPath = o.optString("tp", "").takeIf { it.isNotBlank() },
                        infoJsonPath = o.optString("ij", "").takeIf { it.isNotBlank() },
                        batchId = o.optString("bid", paused.batchId),
                        batchIndex = o.optInt("bi", 0),
                        batchTotal = o.optInt("bt", paused.batchTotal)
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun persistPausedState(
        job: MediaJob,
        current: ActiveDownload,
        pct: Float,
        reason: String
    ) {
        val pendingJobs = queue.toList()
        val pendingJson = serializePendingBatchJson(pendingJobs)
        val stats = if (job.batchId.isNotBlank()) batchStatsMap[job.batchId] else null
        val rec = PausedDownloadRecord(
            jobId = job.id,
            partialKey = job.partialKey,
            url = job.url,
            title = current.title,
            kind = job.kind,
            formatSelector = job.formatSelector,
            sortSpec = job.sortSpec,
            audioFormat = job.audioFormat,
            formatLabel = job.formatLabel,
            trimStart = job.trimStart,
            trimEnd = job.trimEnd,
            includeSubtitles = job.includeSubtitles,
            downloadPlaylist = job.downloadPlaylist,
            progress = pct,
            reason = reason,
            thumbnailPath = current.thumbnailPath,
            infoJsonPath = job.infoJsonPath,
            directVideoUrl = job.directVideoUrl,
            directAudioUrl = job.directAudioUrl,
            directVideoMime = job.directVideoMime,
            directAudioMime = job.directAudioMime,
            directUserAgent = job.directUserAgent,
            directVideoBytes = job.directVideoBytes,
            directAudioBytes = job.directAudioBytes,
            uploader = job.uploader,
            batchId = job.batchId,
            batchIndex = job.batchIndex,
            batchTotal = job.batchTotal,
            batchSucceeded = stats?.succeeded ?: 0,
            batchFailed = stats?.failed ?: 0,
            pendingBatchJson = pendingJson
        )
        Prefs(this).savePausedJob(rec)
        DownloadRepository.updateActive(
            current.copy(
                phase = DownloadPhase.PAUSED,
                progress = pct,
                speedText = "",
                etaText = "",
                statusNote = reason,
                queuedTitles = pendingJobs.map { it.titleHint }
            )
        )
    }

    private fun buildRequest(
        job: MediaJob,
        partialDir: File,
        prefs: Prefs,
        cachedInfoJson: File?
    ): YoutubeDLRequest {
        val outputTemplate = File(partialDir, "%(title).110B.%(ext)s").absolutePath
        // When using --load-info-json, pass empty URL list so yt-dlp reads directly from the cached JSON!
        val req = if (cachedInfoJson != null) {
            YoutubeDLRequest(emptyList()).apply {
                addOption("--load-info-json", cachedInfoJson.absolutePath)
            }
        } else {
            YoutubeDLRequest(job.url).apply {
                if (!job.downloadPlaylist) {
                    addOption("--no-playlist")
                } else {
                    addOption("--ignore-errors")
                }
                if (UrlExtractor.isYouTubeUrl(job.url)) {
                    addOption("--extractor-args", "youtube:skip=hls,translated_subs")
                }
            }
        }

        return req.apply {
            addOption("--cache-dir", FalconApp.ytDlpCacheDir(this@DownloadService).absolutePath)
            CookieStore.cookieFileForUrl(this@DownloadService, job.url)?.let {
                addOption("--cookies", it.absolutePath)
            }
            addOption("--continue")
            addOption("--no-mtime")
            addOption("--no-update")
            addOption("--newline")
            addOption("--no-quiet")
            addOption("--progress")
            addOption("--no-simulate")
            addOption("--concurrent-fragments", "6")
            if (UrlExtractor.isYouTubeUrl(job.url)) {
                // 10 MB chunked range requests avoid YouTube single-stream throttling for full Wi-Fi/5G speed!
                addOption("--http-chunk-size", "10M")
            }
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            addOption("--retry-sleep", "3")
            addOption("--socket-timeout", "20")
            addOption("--print", "before_dl:${PREFIX_META}%(title)s${META_SEP}%(thumbnail)s")
            addOption("-o", outputTemplate)

            if (job.trimStart.isNotBlank() || job.trimEnd.isNotBlank()) {
                val s = job.trimStart.ifBlank { "0" }
                val e = job.trimEnd.ifBlank { "inf" }
                addOption("--download-sections", "*$s-$e")
                addOption("--force-keyframes-at-cuts")
            }

            if (job.kind == MediaKind.AUDIO) {
                addOption("-x")
                val fmt = job.audioFormat.lowercase()
                when (fmt) {
                    "mp3" -> {
                        addOption("--audio-format", "mp3")
                        addOption("--audio-quality", "0")
                    }
                    "m4a" -> {
                        addOption("--audio-format", "m4a")
                        addOption("--audio-quality", "0")
                    }
                    else -> {
                        addOption("--audio-quality", "0")
                    }
                }
                if (prefs.embedAudioCover) {
                    addOption("--embed-metadata")
                    // Only embed cover art on formats FFmpeg cleanly supports (avoids WebM/Opus crash!)
                    if (fmt == "mp3" || fmt == "m4a") {
                        addOption("--embed-thumbnail")
                        addOption("--convert-thumbnails", "jpg")
                    }
                }
            } else {
                if (job.formatSelector.isNotBlank()) {
                    addOption("-f", job.formatSelector)
                } else if (job.sortSpec.isNotBlank()) {
                    addOption("-S", job.sortSpec)
                } else {
                    addOption("-S", "res,ext:mp4:m4a")
                }
                addOption("--merge-output-format", "mp4")

                if (prefs.skipSponsors && UrlExtractor.isYouTubeUrl(job.url)) {
                    addOption("--sponsorblock-remove", "sponsor,selfpromo,intro")
                }
                if (job.includeSubtitles) {
                    addOption("--write-subs")
                    addOption("--write-auto-subs")
                    addOption("--sub-langs", "en.*,hi.*")
                    addOption("--embed-subs")
                }
            }
        }
    }

    private fun formatBadgeForJob(job: MediaJob): String =
        if (job.batchTotal > 1) "${job.batchIndex}/${job.batchTotal} · ${job.formatLabel}" else job.formatLabel

    private fun pauseActiveJob() {
        if (activeJobRef.get() == null && activeProcessId.get() == null) return
        stopSignal.set("PAUSE")
        DirectMediaEngine.abortActiveConnections()
        activeProcessId.get()?.let { pid ->
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Throwable) {
            }
        }
    }

    private fun cancelActiveOrPausedJob() {
        stopSignal.set("CANCEL")
        DirectMediaEngine.abortActiveConnections()
        val pid = activeProcessId.get()
        if (pid != null) {
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Throwable) {
            }
        } else if (activeJobRef.get() == null) {
            cleanupAllPausedFiles()
            queue.clear()
            batchStatsMap.clear()
            DownloadRepository.updateActive(null)
            DownloadRepository.emitMessage("Download cancelled")
            stopIfIdle()
        }
    }

    private fun findOutputFiles(dir: File, kind: MediaKind): List<File> {
        val files = dir.listFiles() ?: return emptyList()
        val ignoredExt = if (kind == MediaKind.PHOTO) {
            setOf("part", "ytdl", "tmp", "json", "vtt", "srt", "ass")
        } else {
            setOf("part", "ytdl", "tmp", "jpg", "jpeg", "png", "webp", "gif", "json", "vtt", "srt", "ass")
        }
        return files
            .filter { f ->
                f.isFile &&
                    f.name != "preview_thumb.jpg" &&
                    f.length() > 0L &&
                    f.extension.lowercase() !in ignoredExt
            }
            .sortedBy { it.lastModified() }
    }

    private fun hasPartFiles(dir: File): Boolean =
        dir.listFiles()?.any { it.name.endsWith(".part") && it.length() > 0L } == true

    private fun isRecoverableNetworkError(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val l = raw.lowercase()
        return "timed out" in l ||
            "connection reset" in l ||
            "unable to resolve" in l ||
            "network is unreachable" in l ||
            "temporary failure" in l ||
            "unexpected eof" in l ||
            "incompleteread" in l ||
            "connection aborted" in l
    }

    private fun isInstagramSlideUrl(slideUrl: String, sourceUrl: String): Boolean {
        val host = try {
            Uri.parse(slideUrl).host.orEmpty().lowercase()
        } catch (_: Throwable) {
            ""
        }
        if (host == "instagram.com" || host.endsWith(".instagram.com") ||
            host == "instagr.am" || host.endsWith(".cdninstagram.com") ||
            host == "cdninstagram.com" || host.endsWith(".fbcdn.net") || host == "fbcdn.net"
        ) {
            return true
        }
        return UrlExtractor.isInstagramUrl(sourceUrl)
    }

    private fun loadInstagramCookieHeader(): String? {
        val file = CookieStore.cookieFileIfPresent(this, CookieStore.Site.INSTAGRAM) ?: return null
        return try {
            val map = LinkedHashMap<String, String>()
            file.readLines().forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val parts = line.split('\t')
                if (parts.size >= 7) {
                    val name = parts[5].trim()
                    val value = parts[6].trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) map[name] = value
                }
            }
            if (map.isEmpty()) null else map.entries.joinToString("; ") { "${it.key}=${it.value}" }
        } catch (_: Throwable) {
            null
        }
    }

    private fun detectImageExtension(contentType: String?, urlStr: String, fallbackExt: String): String {
        val ct = contentType.orEmpty().substringBefore(';').trim().lowercase()
        when (ct) {
            "image/png" -> return "png"
            "image/webp" -> return "webp"
            "image/gif" -> return "gif"
            "image/jpeg", "image/jpg" -> return "jpg"
        }
        val path = try {
            Uri.parse(urlStr).path.orEmpty()
        } catch (_: Throwable) {
            urlStr.substringBefore('?').substringBefore('#')
        }
        val urlExt = path.substringAfterLast('.', "").lowercase()
        return when (urlExt) {
            "png", "webp", "gif", "jpg" -> urlExt
            "jpeg" -> "jpg"
            else -> fallbackExt.ifBlank { "jpg" }
        }
    }

    private fun downloadDirectFile(
        urlStr: String,
        dest: File,
        userAgent: String? = null,
        cookieHeader: String? = null,
        detectImageExt: Boolean = false,
        onProgress: ((Float, String) -> Unit)? = null
    ): File {
        val ua = userAgent?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", ua)
            if (!cookieHeader.isNullOrBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
        }
        DirectMediaEngine.trackConnection(conn)
        try {
            if (stopSignal.get() == "CANCEL") throw InterruptedException("Cancelled")
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            val actualDest = if (detectImageExt) {
                val detectedExt = detectImageExtension(conn.contentType, urlStr, dest.extension.lowercase())
                if (detectedExt != dest.extension.lowercase()) {
                    File(dest.parentFile, "${dest.nameWithoutExtension}.$detectedExt")
                } else {
                    dest
                }
            } else {
                dest
            }
            val totalLen = conn.contentLengthLong
            var downloaded = 0L
            val startNs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L
            conn.inputStream.use { input ->
                FileOutputStream(actualDest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (stopSignal.get() == "CANCEL") throw InterruptedException("Cancelled")
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        downloaded += read
                        if (onProgress != null && totalLen > 0L) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastEmitMs >= 160L || downloaded >= totalLen) {
                                lastEmitMs = now
                                val pct = (downloaded.toFloat() * 100f / totalLen.toFloat()).coerceIn(0f, 100f)
                                val elapsedSec = ((now - startNs) / 1000.0).coerceAtLeast(0.1)
                                val bps = downloaded / elapsedSec
                                val speed = when {
                                    bps >= 1024.0 * 1024.0 -> String.format("%.1f MiB/s", bps / (1024.0 * 1024.0))
                                    bps >= 1024.0 -> String.format("%.0f KiB/s", bps / 1024.0)
                                    else -> ""
                                }
                                onProgress(pct, speed)
                            }
                        }
                    }
                    out.flush()
                }
            }
            if (stopSignal.get() == "CANCEL") throw InterruptedException("Cancelled")
            return actualDest
        } finally {
            DirectMediaEngine.untrackConnection(conn)
            conn.disconnect()
        }
    }

    private fun fetchThumbnailAsync(url: String, dest: File, onReady: (String) -> Unit) {
        thumbExecutor.execute {
            try {
                downloadDirectFile(url, dest)
                if (dest.exists() && dest.length() > 0L) onReady(dest.absolutePath)
            } catch (_: Throwable) {
            }
        }
    }

    private fun stopIfIdle() {
        if (!isProcessing.get() && queue.isEmpty()) {
            stopForegroundCleanly()
            stopSelf()
        }
    }

    private fun stopForegroundCleanly() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    private fun enterForegroundMinimalAndStop() {
        val existing = DownloadRepository.activeDownload
        if (existing != null && (isProcessing.get() || queue.isNotEmpty())) {
            enterForeground(existing)
            return
        }
        val builder = Notification.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(R.drawable.ic_qs_falcon)
            .setContentTitle("Falcon")
            .setContentText("Preparing…")
            .setOngoing(false)
            .setOnlyAlertOnce(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ACTIVE_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ACTIVE_ID, builder.build())
            }
        } catch (_: Throwable) {
        }
        stopForegroundCleanly()
        stopSelf()
    }

    private fun enterForeground(state: ActiveDownload) {
        val notif = buildProgressNotification(state)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ACTIVE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ACTIVE_ID, notif)
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateForegroundNotification(state: ActiveDownload, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotifUpdateMs < 450L) return
        lastNotifUpdateMs = now
        if (!canPostNotifications()) return
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ACTIVE_ID, buildProgressNotification(state))
        } catch (_: Throwable) {
        }
    }

    private fun buildProgressNotification(state: ActiveDownload): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            this, 10, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pausePi = PendingIntent.getService(
            this, 11, Intent(this, DownloadService::class.java).apply { action = ACTION_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 12, Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = when (state.phase) {
            DownloadPhase.PREPARING -> "Preparing stream…"
            DownloadPhase.PROCESSING -> state.statusNote.ifBlank { "Processing…" }
            DownloadPhase.SAVING -> "Saving to device…"
            DownloadPhase.PAUSED -> state.statusNote.ifBlank { "Paused" }
            DownloadPhase.DOWNLOADING -> {
                val pct = state.progress.coerceIn(0f, 100f).roundToInt()
                buildString {
                    if (state.batchTotal > 1) append("${state.batchIndex}/${state.batchTotal} · ")
                    append("$pct%")
                    if (state.speedText.isNotEmpty()) append(" · ${state.speedText}")
                    if (state.etaText.isNotEmpty()) append(" · ${state.etaText}")
                }
            }
            DownloadPhase.IDLE -> ""
        }

        val indeterminate = state.phase != DownloadPhase.DOWNLOADING || state.progress < 0f
        val progressInt = state.progress.coerceIn(0f, 100f).roundToInt()

        val builder = Notification.Builder(this, CHANNEL_ACTIVE)
            .setSmallIcon(R.drawable.ic_qs_falcon)
            .setContentTitle(state.title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .setProgress(100, progressInt, indeterminate)

        if (state.canPause) {
            builder.addAction(Notification.Action.Builder(null, "Pause", pausePi).build())
        }
        builder.addAction(Notification.Action.Builder(null, "Cancel", cancelPi).build())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun postCompletionNotification(
        item: RecentDownload,
        titleOverride: String? = null,
        contentTextOverride: String? = null
    ) {
        if (!canPostNotifications()) return
        try {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(item.mediaUri), item.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                this,
                item.id.hashCode(),
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val folder = when (item.kind) {
                MediaKind.AUDIO -> "Music/Falcon"
                MediaKind.PHOTO -> "Pictures/Falcon"
                MediaKind.VIDEO -> "Movies/Falcon"
            }
            val notif = Notification.Builder(this, CHANNEL_COMPLETE)
                .setSmallIcon(R.drawable.ic_qs_falcon)
                .setContentTitle(titleOverride ?: item.title)
                .setContentText(contentTextOverride ?: "Saved to $folder")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify((item.id.hashCode() and 0x7FFFFFFF).coerceAtLeast(200), notif)
        } catch (_: Throwable) {
        }
    }

    private fun canPostNotifications(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

    private fun ensureNotificationChannels() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ACTIVE, "Active Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Live progress while Falcon downloads media"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_COMPLETE, "Completed Downloads", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Notifications when downloads finish saving"
            }
        )
    }

    private fun parseSpeed(line: String): String = SPEED_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()

    private fun parsePercentFallback(line: String): Float? =
        PERCENT_REGEX.find(line)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.takeIf { it in 0f..100f }

    private fun formatEta(seconds: Long): String {
        if (seconds <= 0L || seconds > 86_400L) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun makePartialKey(url: String, label: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest("$url|$label".toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun parseSlidesJson(raw: String): List<DirectSlideItem> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<DirectSlideItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("u")
                if (u.startsWith("http")) list.add(DirectSlideItem(u, o.optBoolean("v", false)))
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun parseBatchJson(raw: String): List<BatchEntry> {
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<BatchEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("u")
                if (u.startsWith("http")) list.add(BatchEntry(u, o.optString("t", "")))
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun friendlyError(raw: String?): String {
        if (raw.isNullOrBlank()) return "Download failed"
        val lower = raw.lowercase()
        return when {
            "unsupported url" in lower -> "Unsupported link"
            "not a bot" in lower -> "YouTube check — tap Ready to update yt-dlp"
            "rate-limit" in lower || "rate limit" in lower -> "Rate-limited — connect account in Drawer or retry"
            "login required" in lower || "cookies" in lower -> "Sign-in required — connect account in Drawer"
            "private video" in lower || "this video is private" in lower -> "Private video"
            "drm" in lower -> "DRM-protected media is not supported"
            "unable to resolve" in lower || "timed out" in lower -> "Network error — check connection"
            "http error 404" in lower -> "Media not found (404)"
            "http error 403" in lower -> "Access denied — tap Ready to update yt-dlp"
            else -> raw.lines()
                .lastOrNull { it.contains("ERROR:", ignoreCase = true) }
                ?.substringAfter("ERROR:", "")
                ?.trim()
                ?.take(95)
                ?.ifBlank { "Download failed" }
                ?: "Download failed"
        }
    }

    companion object {
        private const val TAG = "Falcon"
        private const val ACTION_ENQUEUE = "dev.falcon.app.action.ENQUEUE"
        private const val ACTION_ENQUEUE_BATCH = "dev.falcon.app.action.ENQUEUE_BATCH"
        private const val ACTION_ENQUEUE_SLIDES = "dev.falcon.app.action.ENQUEUE_SLIDES"
        private const val ACTION_PAUSE = "dev.falcon.app.action.PAUSE"
        private const val ACTION_RESUME = "dev.falcon.app.action.RESUME"
        private const val ACTION_CANCEL = "dev.falcon.app.action.CANCEL"
        private const val ACTION_CLEAR_QUEUE = "dev.falcon.app.action.CLEAR_QUEUE"

        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_FORMAT_SELECTOR = "fmt_sel"
        private const val EXTRA_SORT_SPEC = "sort_spec"
        private const val EXTRA_AUDIO_FORMAT = "audio_fmt"
        private const val EXTRA_FORMAT_LABEL = "fmt_label"
        private const val EXTRA_TRIM_START = "trim_start"
        private const val EXTRA_TRIM_END = "trim_end"
        private const val EXTRA_SUBTITLES = "subs"
        private const val EXTRA_PLAYLIST = "playlist"
        private const val EXTRA_THUMB_PATH = "thumb_path"
        private const val EXTRA_INFO_JSON_PATH = "info_json_path"
        private const val EXTRA_SLIDES_JSON = "slides_json"
        private const val EXTRA_BATCH_JSON = "batch_json"
        private const val EXTRA_DIRECT_VIDEO_URL = "direct_video_url"
        private const val EXTRA_DIRECT_AUDIO_URL = "direct_audio_url"
        private const val EXTRA_DIRECT_VIDEO_MIME = "direct_video_mime"
        private const val EXTRA_DIRECT_AUDIO_MIME = "direct_audio_mime"
        private const val EXTRA_DIRECT_UA = "direct_ua"
        private const val EXTRA_DIRECT_VIDEO_BYTES = "direct_video_bytes"
        private const val EXTRA_DIRECT_AUDIO_BYTES = "direct_audio_bytes"
        private const val EXTRA_UPLOADER = "uploader"

        private const val CHANNEL_ACTIVE = "fl_active_download"
        private const val CHANNEL_COMPLETE = "fl_complete"
        private const val NOTIF_ACTIVE_ID = 101

        private const val PREFIX_META = "FL_META:"
        private const val META_SEP = "\t"
        private val SPEED_REGEX = Regex("""at\s+([0-9.]+[KMGTP]?i?B/s)""", RegexOption.IGNORE_CASE)
        private val PERCENT_REGEX = Regex("""(\d+(?:\.\d+)?)%""")

        fun enqueue(
            context: Context,
            url: String,
            title: String = "",
            kind: MediaKind = MediaKind.VIDEO,
            formatSelector: String = "",
            sortSpec: String = "res,ext:mp4:m4a",
            audioFormat: String = "mp3",
            formatLabel: String = if (kind == MediaKind.AUDIO) "Audio · MP3" else "Video · Best",
            trimStart: String = "",
            trimEnd: String = "",
            includeSubtitles: Boolean = false,
            downloadPlaylist: Boolean = false,
            thumbPath: String? = null,
            infoJsonPath: String? = null,
            directVideoUrl: String? = null,
            directAudioUrl: String? = null,
            directVideoMime: String = "",
            directAudioMime: String = "",
            directUserAgent: String = "",
            directVideoBytes: Long = 0L,
            directAudioBytes: Long = 0L,
            uploader: String = ""
        ) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_KIND, kind.id)
                putExtra(EXTRA_FORMAT_SELECTOR, formatSelector)
                putExtra(EXTRA_SORT_SPEC, sortSpec)
                putExtra(EXTRA_AUDIO_FORMAT, audioFormat)
                putExtra(EXTRA_FORMAT_LABEL, formatLabel)
                putExtra(EXTRA_TRIM_START, trimStart)
                putExtra(EXTRA_TRIM_END, trimEnd)
                putExtra(EXTRA_SUBTITLES, includeSubtitles)
                putExtra(EXTRA_PLAYLIST, downloadPlaylist)
                if (!thumbPath.isNullOrBlank()) putExtra(EXTRA_THUMB_PATH, thumbPath)
                if (!infoJsonPath.isNullOrBlank()) putExtra(EXTRA_INFO_JSON_PATH, infoJsonPath)
                if (!directVideoUrl.isNullOrBlank()) putExtra(EXTRA_DIRECT_VIDEO_URL, directVideoUrl)
                if (!directAudioUrl.isNullOrBlank()) putExtra(EXTRA_DIRECT_AUDIO_URL, directAudioUrl)
                if (directVideoMime.isNotBlank()) putExtra(EXTRA_DIRECT_VIDEO_MIME, directVideoMime)
                if (directAudioMime.isNotBlank()) putExtra(EXTRA_DIRECT_AUDIO_MIME, directAudioMime)
                if (directUserAgent.isNotBlank()) putExtra(EXTRA_DIRECT_UA, directUserAgent)
                if (directVideoBytes > 0L) putExtra(EXTRA_DIRECT_VIDEO_BYTES, directVideoBytes)
                if (directAudioBytes > 0L) putExtra(EXTRA_DIRECT_AUDIO_BYTES, directAudioBytes)
                if (uploader.isNotBlank()) putExtra(EXTRA_UPLOADER, uploader)
            }
            startForegroundSafe(context, intent)
        }

        fun enqueueBatch(
            context: Context,
            entries: List<BatchEntry>,
            kind: MediaKind,
            sortSpec: String,
            audioFormat: String,
            formatLabel: String
        ) {
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(JSONObject().apply {
                    put("u", e.url)
                    put("t", e.title)
                })
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE_BATCH
                putExtra(EXTRA_BATCH_JSON, arr.toString())
                putExtra(EXTRA_KIND, kind.id)
                putExtra(EXTRA_SORT_SPEC, sortSpec)
                putExtra(EXTRA_AUDIO_FORMAT, audioFormat)
                putExtra(EXTRA_FORMAT_LABEL, formatLabel)
            }
            startForegroundSafe(context, intent)
        }

        fun enqueueDirectSlides(
            context: Context,
            sourceUrl: String,
            title: String,
            slides: List<DirectSlideItem>,
            thumbPath: String? = null
        ) {
            val arr = JSONArray()
            slides.forEach { s ->
                arr.put(JSONObject().apply {
                    put("u", s.downloadUrl)
                    put("v", s.isVideo)
                })
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE_SLIDES
                putExtra(EXTRA_URL, sourceUrl)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_SLIDES_JSON, arr.toString())
                if (!thumbPath.isNullOrBlank()) putExtra(EXTRA_THUMB_PATH, thumbPath)
            }
            startForegroundSafe(context, intent)
        }

        fun pause(context: Context) = startServiceSafe(context, ACTION_PAUSE)
        fun resume(context: Context) {
            val intent = Intent(context, DownloadService::class.java).apply { action = ACTION_RESUME }
            startForegroundSafe(context, intent)
        }
        fun cancel(context: Context) = startServiceSafe(context, ACTION_CANCEL)
        fun clearQueue(context: Context) = startServiceSafe(context, ACTION_CLEAR_QUEUE)

        private fun startForegroundSafe(context: Context, intent: Intent) {
            try {
                context.startForegroundService(intent)
            } catch (_: Throwable) {
                try {
                    context.startService(intent)
                } catch (_: Throwable) {
                    DownloadRepository.emitMessage("Could not start download service")
                }
            }
        }

        private fun startServiceSafe(context: Context, action: String) {
            try {
                context.startService(Intent(context, DownloadService::class.java).apply { this.action = action })
            } catch (_: Throwable) {
            }
        }
    }
}
