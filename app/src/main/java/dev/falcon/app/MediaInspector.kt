package dev.falcon.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

data class VideoQualityOption(
    val height: Int,
    val label: String,
    val subLabel: String,
    val sizeBytes: Long,
    val formatSelector: String,
    val sortSpec: String,
    val directDownloadUrl: String? = null,
    val directAudioUrl: String? = null,
    val directVideoMime: String = "",
    val directAudioMime: String = "",
    val directUserAgent: String = "",
    val directVideoBytes: Long = 0L,
    val directAudioBytes: Long = 0L
)

data class AudioQualityOption(
    val id: String,
    val label: String,
    val audioFormat: String,
    val sizeBytes: Long,
    val directAudioUrl: String? = null,
    val directAudioMime: String = "",
    val directUserAgent: String = "",
    val directAudioBytes: Long = 0L
)

data class ResolvedDirectMedia(
    val title: String,
    val uploader: String,
    val thumbnailUrl: String?,
    val localThumbPath: String?,
    val videoUrl: String?,
    val audioUrl: String?,
    val videoMime: String,
    val audioMime: String,
    val userAgent: String,
    val videoBytes: Long,
    val audioBytes: Long,
    val formatLabel: String
)

data class CarouselSlide(
    val index: Int,
    val isVideo: Boolean,
    val previewUrl: String,
    val downloadUrl: String,
    var localPreviewPath: String? = null,
    var selected: Boolean = true
)

data class PlaylistEntry(
    val index: Int,
    val title: String,
    val url: String,
    val durationSec: Long,
    val thumbnailUrl: String?,
    var selected: Boolean = true
)

data class InspectedMedia(
    val url: String,
    val title: String,
    val uploader: String,
    val hostLabel: String,
    val durationSec: Long,
    val thumbnailUrl: String?,
    val localThumbPath: String?,
    val hasSubtitles: Boolean,
    val isPlaylist: Boolean,
    val videoOptions: List<VideoQualityOption>,
    val audioOptions: List<AudioQualityOption>,
    val carouselSlides: List<CarouselSlide> = emptyList(),
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    val infoJsonPath: String? = null,
    val requiresLoginSite: CookieStore.Site? = null,
    val loginReason: String? = null
)

/**
 * High-speed hybrid Dual-Engine link inspector (v1.0.0):
 * - YouTube single videos: Native Kotlin Innertube VISIONOS + cached visitorData API (~0.4s)
 *   returning direct video (up to 4K 2160p) + direct audio URLs for instant <2s native download
 *   (ZERO Python / ZERO QuickJS!).
 * - X / Twitter posts: Fast FxTwitter API (~0.5-1.5s) returning direct HD MP4 resolutions,
 *   GIFs, original-res photos, and multi-media carousels.
 * - Instagram posts/carousels/reels: Official `get_ruling_for_content` + `/api/graphql`
 *   (<1s full-res photos, multi-slide carousels, direct Reel MP4s, and immediate friendly Sign-In
 *   prompt for audience-restricted posts).
 * - Reddit galleries & Pinterest pins: Fast direct photo extraction.
 * - YouTube playlists/channels: Fast `--flat-playlist` checklist (~2s).
 * - Automatic seamless `yt-dlp` fallback for Trim, Subtitles, SponsorBlock, Stories & 1,000+ sites.
 */
object MediaInspector {

    private const val TAG = "Falcon"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val REDDIT_UA =
        "android:dev.falcon.app:v1.0.0 (by /u/falcon_dl)"
    private const val VISIONOS_YT_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
    private const val IG_APP_ID = "936619743392459"
    private const val IG_POST_DOC_ID = "27130156389949648"
    private const val VISITOR_CACHE_TTL_MS = 25L * 60L * 1000L
    private const val PREVIEW_CLEANUP_INTERVAL_MS = 10L * 60L * 1000L
    private const val PREVIEW_TTL_MS = 3L * 24L * 60L * 60L * 1000L
    private const val PREVIEW_MAX_FILES = 150

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastPreviewCleanupMs = AtomicLong(0L)
    private val inspectExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-inspector").apply { isDaemon = true }
    }
    private val thumbPool = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "fl-slide-thumb").apply { isDaemon = true }
    }
    private val activeInspectPid = AtomicReference<String?>(null)
    private val activeInspectToken = AtomicReference<String?>(null)

    @Volatile
    private var cachedVisitorData: String? = null

    @Volatile
    private var cachedVisitorTimeMs: Long = 0L

    fun cancelActive() {
        activeInspectToken.set(null)
        activeInspectPid.getAndSet(null)?.let { pid ->
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Throwable) {
            }
        }
    }

    fun inspectAsync(
        context: Context,
        rawUrl: String,
        forcePlaylistFlat: Boolean = false,
        onSuccess: (InspectedMedia) -> Unit,
        onSlideThumbReady: (slideIndex: Int, localPath: String) -> Unit,
        onError: (String) -> Unit
    ) {
        cancelActive()
        val token = UUID.randomUUID().toString()
        activeInspectToken.set(token)
        val appCtx = context.applicationContext

        inspectExecutor.execute {
            var resolvedUrl = rawUrl
            try {
                // 0) Resolve short/share redirect links (instagram.com/share/..., facebook.com/share/..., fb.watch/..., pin.it/..., redd.it/...)
                resolvedUrl = if (UrlExtractor.isInstagramShareUrl(rawUrl) ||
                    UrlExtractor.isFacebookShareUrl(rawUrl) ||
                    rawUrl.contains("pin.it/", ignoreCase = true) ||
                    rawUrl.contains("redd.it/", ignoreCase = true)
                ) {
                    val ua = if (rawUrl.contains("redd.it/", ignoreCase = true)) REDDIT_UA else DESKTOP_UA
                    resolveRedirectUrl(rawUrl, ua) ?: rawUrl
                } else {
                    rawUrl
                }
                val url = resolvedUrl
                if (activeInspectToken.get() != token) return@execute

                // 1) Pure YouTube Playlist / Channel OR user switched to "Full playlist" -> FAST `--flat-playlist`!
                if (forcePlaylistFlat || UrlExtractor.isPurePlaylistUrl(url)) {
                    val playlistMedia = inspectFlatPlaylist(appCtx, token, url)
                    if (playlistMedia != null) {
                        postSuccess(token, playlistMedia, onSuccess)
                        return@execute
                    }
                }

                // 2) FAST PATH: YouTube single video -> Native Kotlin VISIONOS + visitorData (~0.4s!)
                if (UrlExtractor.isYouTubeUrl(url) && !forcePlaylistFlat) {
                    val ytFast = tryFetchYouTubeFast(appCtx, url)
                    if (ytFast != null) {
                        if (activeInspectToken.get() != token) return@execute
                        postSuccess(token, ytFast, onSuccess)
                        return@execute
                    }
                }

                // 3) Instagram Stories & Highlights -> Native <1s Web API (Photo + Video Stories!) with local cookies
                if (UrlExtractor.isInstagramStoryUrl(url)) {
                    if (!CookieStore.hasCookies(appCtx, CookieStore.Site.INSTAGRAM)) {
                        postSuccess(
                            token,
                            makeLoginPrompt(
                                url = url,
                                title = "Instagram Story / Highlight",
                                host = "instagram.com",
                                site = CookieStore.Site.INSTAGRAM,
                                reason = "Instagram requires an active session for Stories & Highlights. Connect your Instagram account locally (stored only on your phone)."
                            ),
                            onSuccess
                        )
                        return@execute
                    }
                    val nativeStory = tryFetchInstagramStoryNative(appCtx, url)
                    if (nativeStory != null) {
                        if (activeInspectToken.get() != token) return@execute
                        postSuccess(token, nativeStory, onSuccess)
                        if (nativeStory.carouselSlides.isNotEmpty()) {
                            prefetchCarouselThumbs(appCtx, token, nativeStory.carouselSlides, onSlideThumbReady)
                        }
                        return@execute
                    }
                    val storyMedia = inspectWithYtDlp(appCtx, token, url, flatPlaylist = false, allowPlaylist = true)
                    if (storyMedia != null) {
                        postSuccess(token, storyMedia, onSuccess)
                        return@execute
                    }
                }

                // 4) FAST PATH: Instagram Posts, Multi-Slide Carousels & Public Reels (<1s via /api/graphql!)
                if (UrlExtractor.isInstagramUrl(url) && !UrlExtractor.isInstagramStoryUrl(url)) {
                    val igRes = tryFetchInstagramGraphQl(appCtx, url)
                    if (igRes != null) {
                        if (activeInspectToken.get() != token) return@execute
                        postSuccess(token, igRes, onSuccess)
                        if (igRes.carouselSlides.isNotEmpty()) {
                            prefetchCarouselThumbs(appCtx, token, igRes.carouselSlides, onSlideThumbReady)
                        }
                        return@execute
                    }
                    // Fallback to Desktop iframe embed if GraphQL didn't return data
                    val igEmbed = tryFetchInstagramEmbed(appCtx, url)
                    if (igEmbed != null) {
                        val hasDirectVideo = igEmbed.videoOptions.isNotEmpty()
                        val hasOnlyPhotos = igEmbed.carouselSlides.isNotEmpty() && igEmbed.carouselSlides.all { !it.isVideo }
                        val isMultiSlide = igEmbed.carouselSlides.size > 1
                        if (hasDirectVideo || hasOnlyPhotos || isMultiSlide) {
                            if (activeInspectToken.get() != token) return@execute
                            postSuccess(token, igEmbed, onSuccess)
                            if (igEmbed.carouselSlides.isNotEmpty()) {
                                prefetchCarouselThumbs(appCtx, token, igEmbed.carouselSlides, onSlideThumbReady)
                            }
                            return@execute
                        }
                    }
                }

                // 5) FAST PATH: X / Twitter (Videos, GIFs & Original Photos — ~0.5-1.5s!)
                if (UrlExtractor.isXUrl(url)) {
                    val xFast = tryFetchXFast(appCtx, url)
                    if (xFast != null) {
                        if (activeInspectToken.get() != token) return@execute
                        postSuccess(token, xFast, onSuccess)
                        if (xFast.carouselSlides.isNotEmpty()) {
                            prefetchCarouselThumbs(appCtx, token, xFast.carouselSlides, onSlideThumbReady)
                        }
                        return@execute
                    }
                }

                // 6) Reddit image posts & multi-image galleries (fast public .json API)
                if (UrlExtractor.isRedditUrl(url)) {
                    val redditPhotos = tryFetchRedditPhotos(appCtx, url)
                    if (redditPhotos != null && redditPhotos.carouselSlides.isNotEmpty()) {
                        if (activeInspectToken.get() != token) return@execute
                        postSuccess(token, redditPhotos, onSuccess)
                        prefetchCarouselThumbs(appCtx, token, redditPhotos.carouselSlides, onSlideThumbReady)
                        return@execute
                    }
                }

                // 7) Standard yt-dlp JSON inspection for 1,000+ other sites (or signed-in restricted posts)
                val inspected = inspectWithYtDlp(appCtx, token, url, flatPlaylist = false, allowPlaylist = false)
                if (inspected != null) {
                    postSuccess(token, inspected, onSuccess)
                    return@execute
                }
            } catch (t: Throwable) {
                activeInspectPid.set(null)
                if (activeInspectToken.get() != token) return@execute
                Log.w(TAG, "Inspect failed for $rawUrl: ${t.message}")

                val resolved = resolvedUrl

                // If Instagram failed because content is login/audience-restricted and user isn't connected
                val low = t.message.orEmpty().lowercase()
                if (UrlExtractor.isInstagramUrl(resolved) &&
                    !CookieStore.hasCookies(appCtx, CookieStore.Site.INSTAGRAM) &&
                    ("not available to everyone" in low || "isn't available to everyone" in low ||
                        "login required" in low || "restricted" in low || "certain audiences" in low)
                ) {
                    postSuccess(
                        token,
                        makeLoginPrompt(
                            url = resolved,
                            title = "Restricted Instagram Post",
                            host = "instagram.com",
                            site = CookieStore.Site.INSTAGRAM,
                            reason = "Instagram restricted this post to logged-in audiences. Connect Instagram locally in Falcon to view and save it."
                        ),
                        onSuccess
                    )
                    return@execute
                }

                // Instagram photo/video fallback via /embed/ or /media/?size=l
                if (UrlExtractor.isInstagramUrl(resolved)) {
                    val igFallback = tryFetchInstagramEmbed(appCtx, resolved)
                        ?: tryFetchInstagramMediaRedirect(appCtx, resolved)
                    if (igFallback != null && (igFallback.carouselSlides.isNotEmpty() || igFallback.videoOptions.isNotEmpty())) {
                        postSuccess(token, igFallback, onSuccess)
                        if (igFallback.carouselSlides.isNotEmpty()) {
                            prefetchCarouselThumbs(appCtx, token, igFallback.carouselSlides, onSlideThumbReady)
                        }
                        return@execute
                    }
                }
                if (UrlExtractor.isPinterestUrl(resolved)) {
                    val pinPhoto = tryFetchPinterestPhoto(appCtx, resolved)
                    if (pinPhoto != null && pinPhoto.carouselSlides.isNotEmpty()) {
                        postSuccess(token, pinPhoto, onSuccess)
                        prefetchCarouselThumbs(appCtx, token, pinPhoto.carouselSlides, onSlideThumbReady)
                        return@execute
                    }
                }
                if (UrlExtractor.isRedditUrl(resolved)) {
                    val rdPhoto = tryFetchRedditPhotos(appCtx, resolved)
                    if (rdPhoto != null && rdPhoto.carouselSlides.isNotEmpty()) {
                        postSuccess(token, rdPhoto, onSuccess)
                        prefetchCarouselThumbs(appCtx, token, rdPhoto.carouselSlides, onSlideThumbReady)
                        return@execute
                    }
                }

                val msg = friendlyInspectError(t.message)
                postError(token, msg, onError)
            }
        }
    }

    // =========================================================================
    // 1. ULTRA-FAST YOUTUBE VISIONOS + VISITORDATA DIRECT ENGINE (~0.4s, UP TO 4K!)
    // =========================================================================

    private fun visionOsClientJson(visitorData: String? = null): JSONObject = JSONObject().apply {
        put("clientName", "VISIONOS")
        put("clientVersion", "0.1")
        put("deviceMake", "Apple")
        put("deviceModel", "RealityDevice14,1")
        put("osName", "visionOS")
        put("osVersion", "1.3.21O771")
        put("hl", "en")
        put("gl", "US")
        if (!visitorData.isNullOrBlank()) put("visitorData", visitorData)
    }

    private fun getYouTubeVisitorData(ctx: Context, forceRefresh: Boolean = false): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val mem = cachedVisitorData
            if (!mem.isNullOrBlank() && now - cachedVisitorTimeMs < VISITOR_CACHE_TTL_MS) {
                return mem
            }
            val sp = ctx.applicationContext.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)
            val saved = sp.getString("yt_visitor_data", null)
            val savedTs = sp.getLong("yt_visitor_ts", 0L)
            if (!saved.isNullOrBlank() && now - savedTs < VISITOR_CACHE_TTL_MS) {
                cachedVisitorData = saved
                cachedVisitorTimeMs = savedTs
                return saved
            }
        }
        return try {
            val payload = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", visionOsClientJson())
                })
            }.toString()
            val conn = (URL("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", VISIONOS_YT_UA)
            }
            val body = try {
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val vdata = JSONObject(body)
                .optJSONObject("responseContext")
                ?.optString("visitorData")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: return null
            cachedVisitorData = vdata
            cachedVisitorTimeMs = now
            ctx.applicationContext.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("yt_visitor_data", vdata)
                .putLong("yt_visitor_ts", now)
                .apply()
            vdata
        } catch (t: Throwable) {
            Log.d(TAG, "visitor_id fetch failed: ${t.message}")
            null
        }
    }

    private fun queryYouTubeVisionOsPlayer(ctx: Context, videoId: String, forceFreshVisitor: Boolean = false): JSONObject? {
        val vdata = getYouTubeVisitorData(ctx, forceRefresh = forceFreshVisitor) ?: return null
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().apply {
                put("client", visionOsClientJson(vdata))
            })
        }.toString()

        val conn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 6000
            readTimeout = 7000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", VISIONOS_YT_UA)
            setRequestProperty("X-Goog-Visitor-Id", vdata)
        }
        val body = try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        return JSONObject(body)
    }

    /**
     * Quick synchronous direct-URL resolver for Quick Download, Share Sheet, and YouTube Batch/Playlists.
     * Resolves video + audio direct URLs in ~0.35s so they bypass Python/QuickJS too!
     */
    fun resolveYouTubeDirectQuick(
        ctx: Context,
        url: String,
        kind: MediaKind,
        maxHeight: Int,
        audioFormat: String
    ): ResolvedDirectMedia? {
        val inspected = tryFetchYouTubeFast(ctx, url, fetchThumb = true) ?: return null
        return if (kind == MediaKind.AUDIO) {
            val picked = inspected.audioOptions.firstOrNull {
                it.audioFormat.equals(audioFormat, ignoreCase = true)
            } ?: inspected.audioOptions.firstOrNull() ?: return null
            val aUrl = picked.directAudioUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = null,
                audioUrl = aUrl,
                videoMime = "",
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = 0L,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Audio · ${picked.label.substringBefore(' ')}"
            )
        } else {
            val picked = if (maxHeight > 0) {
                inspected.videoOptions.firstOrNull { it.height <= maxHeight }
                    ?: inspected.videoOptions.lastOrNull()
            } else {
                inspected.videoOptions.firstOrNull()
            } ?: return null
            val vUrl = picked.directDownloadUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = vUrl,
                audioUrl = picked.directAudioUrl,
                videoMime = picked.directVideoMime,
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = picked.directVideoBytes,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Video · ${picked.label}"
            )
        }
    }

    /**
     * Quick synchronous direct-URL resolver for Instagram Reels/videos (Quick Download & Share Sheet).
     * Returns null cleanly for carousels, photo posts, stories, or login-gated content so yt-dlp fallback runs.
     */
    fun resolveInstagramDirectQuick(
        ctx: Context,
        url: String,
        kind: MediaKind,
        audioFormat: String
    ): ResolvedDirectMedia? {
        if (kind == MediaKind.PHOTO) return null
        val resolvedUrl = if (UrlExtractor.isInstagramShareUrl(url)) {
            resolveRedirectUrl(url) ?: url
        } else {
            url
        }
        if (UrlExtractor.isInstagramStoryUrl(resolvedUrl) || UrlExtractor.isInstagramPostPath(resolvedUrl)) {
            return null
        }
        val inspected = tryFetchInstagramGraphQl(ctx, resolvedUrl) ?: return null
        if (inspected.requiresLoginSite != null || inspected.carouselSlides.isNotEmpty()) return null
        return if (kind == MediaKind.AUDIO) {
            val picked = inspected.audioOptions.firstOrNull {
                it.audioFormat.equals(audioFormat, ignoreCase = true)
            } ?: inspected.audioOptions.firstOrNull() ?: return null
            val aUrl = picked.directAudioUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = null,
                audioUrl = aUrl,
                videoMime = "",
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = 0L,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Audio · ${picked.label.substringBefore(' ')}"
            )
        } else {
            val picked = inspected.videoOptions.firstOrNull() ?: return null
            val vUrl = picked.directDownloadUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = vUrl,
                audioUrl = picked.directAudioUrl,
                videoMime = picked.directVideoMime,
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = picked.directVideoBytes,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Video · ${picked.label}"
            )
        }
    }

    /**
     * Quick synchronous direct-URL resolver for X / Twitter videos & GIFs (Quick Download & Share Sheet).
     * Returns null cleanly for photo posts or multi-media carousels so yt-dlp fallback or picker runs.
     */
    fun resolveXDirectQuick(
        ctx: Context,
        url: String,
        kind: MediaKind,
        maxHeight: Int,
        audioFormat: String
    ): ResolvedDirectMedia? {
        if (kind == MediaKind.PHOTO) return null
        val inspected = tryFetchXFast(ctx, url) ?: return null
        if (inspected.carouselSlides.isNotEmpty()) return null
        return if (kind == MediaKind.AUDIO) {
            val picked = inspected.audioOptions.firstOrNull {
                it.audioFormat.equals(audioFormat, ignoreCase = true)
            } ?: inspected.audioOptions.firstOrNull() ?: return null
            val aUrl = picked.directAudioUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = null,
                audioUrl = aUrl,
                videoMime = "",
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = 0L,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Audio · ${picked.label.substringBefore(' ')}"
            )
        } else {
            val picked = if (maxHeight > 0) {
                inspected.videoOptions.firstOrNull { it.height <= maxHeight }
                    ?: inspected.videoOptions.lastOrNull()
            } else {
                inspected.videoOptions.firstOrNull()
            } ?: return null
            val vUrl = picked.directDownloadUrl ?: return null
            ResolvedDirectMedia(
                title = inspected.title,
                uploader = inspected.uploader,
                thumbnailUrl = inspected.thumbnailUrl,
                localThumbPath = inspected.localThumbPath,
                videoUrl = vUrl,
                audioUrl = picked.directAudioUrl,
                videoMime = picked.directVideoMime,
                audioMime = picked.directAudioMime,
                userAgent = picked.directUserAgent,
                videoBytes = picked.directVideoBytes,
                audioBytes = picked.directAudioBytes,
                formatLabel = "Video · ${picked.label}"
            )
        }
    }

    private fun tryFetchYouTubeFast(ctx: Context, url: String, fetchThumb: Boolean = true): InspectedMedia? {
        val videoId = UrlExtractor.extractYouTubeVideoId(url) ?: return null
        val t0 = System.currentTimeMillis()
        return try {
            var root = queryYouTubeVisionOsPlayer(ctx, videoId, forceFreshVisitor = false) ?: return null
            var status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (status != "OK") {
                // Retry once with a brand-new visitorData token in case the cached token expired
                root = queryYouTubeVisionOsPlayer(ctx, videoId, forceFreshVisitor = true) ?: return null
                status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            }
            if (status != "OK") {
                Log.d(TAG, "YouTube VISIONOS status=$status, falling back to yt-dlp")
                return null
            }

            val details = root.optJSONObject("videoDetails") ?: return null
            val durationSec = details.optString("lengthSeconds").toLongOrNull() ?: 0L
            val sd = root.optJSONObject("streamingData") ?: return null
            if (details.optBoolean("isLive", false) ||
                details.optBoolean("isLiveNow", false) ||
                details.optBoolean("isUpcoming", false) ||
                (durationSec <= 0L && sd.has("hlsManifestUrl"))
            ) {
                Log.d(TAG, "YouTube VISIONOS live/upcoming stream detected, falling back to yt-dlp")
                return null
            }

            val title = details.optString("title").trim().ifBlank { "YouTube Video" }
            val author = details.optString("author").trim()

            val thumbs = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                thumbs.optJSONObject(thumbs.length() - 1)?.optString("url")
            } else {
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            }
            val localThumb = if (fetchThumb) {
                thumbUrl?.let { downloadPreviewFile(ctx, it, "yt_$videoId.jpg") }
            } else null

            val hasSubs = (root.optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks")?.length() ?: 0) > 0

            val allFormats = ArrayList<JSONObject>()
            sd.optJSONArray("formats")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { allFormats.add(it) }
            }
            sd.optJSONArray("adaptiveFormats")?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { allFormats.add(it) }
            }
            if (allFormats.isEmpty()) return null

            data class YtAudio(
                val itag: String,
                val url: String,
                val mime: String,
                val bitrate: Long,
                val bytes: Long,
                val isM4a: Boolean,
                val isDefaultTrack: Boolean
            )

            data class YtVideo(
                val tier: Int,
                val fps: Int,
                val isMp4: Boolean,
                val isAvc: Boolean,
                val isVp9: Boolean,
                val bytes: Long,
                val hasAudio: Boolean,
                val itag: String,
                val url: String,
                val mime: String
            )

            val audios = ArrayList<YtAudio>()
            val videos = ArrayList<YtVideo>()

            for (f in allFormats) {
                val streamUrl = f.optString("url").trim()
                if (!streamUrl.startsWith("http")) continue
                val mime = f.optString("mimeType", "")
                val itag = f.optInt("itag", 0).takeIf { it > 0 }?.toString().orEmpty()
                val bitrate = f.optLong("bitrate", 0L)
                var bytes = f.optString("contentLength").toLongOrNull() ?: 0L
                if (bytes <= 0L && bitrate > 0L && durationSec > 0L) {
                    bytes = ((bitrate / 8.0) * durationSec).roundToLong()
                }

                if (mime.startsWith("audio/")) {
                    val audioTrack = f.optJSONObject("audioTrack")
                    val isDefault = audioTrack == null || audioTrack.optBoolean("audioIsDefault", false)
                    audios.add(
                        YtAudio(
                            itag = itag,
                            url = streamUrl,
                            mime = mime,
                            bitrate = bitrate,
                            bytes = bytes,
                            isM4a = mime.contains("audio/mp4", ignoreCase = true),
                            isDefaultTrack = isDefault
                        )
                    )
                    continue
                }

                if (!mime.startsWith("video/")) continue
                val w = f.optInt("width", 0)
                val h = f.optInt("height", 0)
                val eff = when {
                    w > 0 && h > 0 -> minOf(w, h)
                    h > 0 -> h
                    else -> 0
                }
                if (eff < 144) continue
                val tier = bucketResolution(eff)
                val fps = f.optInt("fps", 30)
                val isMp4 = mime.contains("video/mp4", ignoreCase = true)
                val isAvc = mime.contains("avc1", ignoreCase = true)
                val isVp9 = mime.contains("vp9", ignoreCase = true) || mime.contains("vp09", ignoreCase = true)
                val hasAudio = f.has("audioQuality") || f.has("audioChannels")
                videos.add(YtVideo(tier, fps, isMp4, isAvc, isVp9, bytes, hasAudio, itag, streamUrl, mime))
            }

            if (videos.isEmpty()) return null

            // Prefer original/default language audio track (avoids picking random dubbed tracks!)
            val defaultAudios = audios.filter { it.isDefaultTrack }.ifEmpty { audios }
            val bestM4a = defaultAudios.filter { it.isM4a }.maxByOrNull { it.bitrate }
            val bestAnyAudio = defaultAudios.maxByOrNull { it.bitrate }
            // Pair videos with AAC M4A (100% Android Gallery/WhatsApp compatible + instant MediaMuxer!)
            val chosenAudio = bestM4a ?: bestAnyAudio

            val grouped = videos.groupBy { it.tier }
            val videoOptions = ArrayList<VideoQualityOption>()
            for (tier in grouped.keys.sortedDescending()) {
                val picked = grouped[tier]?.maxWithOrNull(
                    compareBy<YtVideo>(
                        {
                            when {
                                tier <= 1080 && it.isAvc -> 4
                                tier > 1080 && it.isVp9 && it.isMp4 -> 4
                                tier > 1080 && it.isVp9 -> 3
                                it.isMp4 -> 2
                                else -> 1
                            }
                        },
                        { if (it.hasAudio && tier <= 360) 1 else 0 },
                        { it.fps },
                        { it.bytes }
                    )
                ) ?: continue

                val needSeparateAudio = !picked.hasAudio
                val pairAudio = if (needSeparateAudio) chosenAudio else null
                if (needSeparateAudio && pairAudio == null) continue

                val totalBytes = if (picked.hasAudio) picked.bytes
                else if (picked.bytes > 0L) picked.bytes + (pairAudio?.bytes ?: 0L)
                else 0L

                val label = when {
                    tier >= 2160 -> "4K"
                    tier >= 1440 -> "2K"
                    else -> "${tier}p"
                }
                val sub = buildString {
                    if (tier >= 2160) append("2160p")
                    else if (tier >= 1440) append("1440p")
                    if (picked.fps >= 50) {
                        if (isNotEmpty()) append(" ")
                        append("${picked.fps}fps")
                    }
                }
                val sortSpec = if (tier <= 1080) {
                    "res:$tier,vcodec:h264,ext:mp4:m4a"
                } else {
                    "res:$tier,ext:mp4:m4a"
                }
                val exactFmt = when {
                    picked.itag.isBlank() -> ""
                    picked.hasAudio -> "${picked.itag}/best[height<=$tier]/best"
                    pairAudio != null && pairAudio.itag.isNotBlank() ->
                        "${picked.itag}+${pairAudio.itag}/bestvideo[height<=$tier]+bestaudio/best[height<=$tier]/best"
                    else -> "${picked.itag}+bestaudio/${picked.itag}/best"
                }
                videoOptions.add(
                    VideoQualityOption(
                        height = tier,
                        label = label,
                        subLabel = sub,
                        sizeBytes = totalBytes,
                        formatSelector = exactFmt,
                        sortSpec = sortSpec,
                        directDownloadUrl = picked.url,
                        directAudioUrl = pairAudio?.url,
                        directVideoMime = picked.mime,
                        directAudioMime = pairAudio?.mime.orEmpty(),
                        directUserAgent = VISIONOS_YT_UA,
                        directVideoBytes = picked.bytes,
                        directAudioBytes = pairAudio?.bytes ?: 0L
                    )
                )
            }

            if (videoOptions.isEmpty()) return null

            val mp3Est = if (durationSec > 0L) (durationSec * 32_000L) else (bestAnyAudio?.bytes ?: 0L)
            val m4aEst = bestM4a?.bytes?.takeIf { it > 0L }
                ?: if (durationSec > 0L) (durationSec * 20_000L) else (bestAnyAudio?.bytes ?: 0L)
            val mp3Source = bestM4a ?: bestAnyAudio
            val audioOptions = listOf(
                AudioQualityOption(
                    id = "mp3",
                    label = "MP3 · HQ",
                    audioFormat = "mp3",
                    sizeBytes = mp3Est,
                    directAudioUrl = mp3Source?.url,
                    directAudioMime = mp3Source?.mime.orEmpty(),
                    directUserAgent = VISIONOS_YT_UA,
                    directAudioBytes = mp3Source?.bytes ?: 0L
                ),
                AudioQualityOption(
                    id = "m4a",
                    label = "M4A · AAC",
                    audioFormat = "m4a",
                    sizeBytes = m4aEst,
                    directAudioUrl = (bestM4a ?: bestAnyAudio)?.url,
                    directAudioMime = (bestM4a ?: bestAnyAudio)?.mime.orEmpty(),
                    directUserAgent = VISIONOS_YT_UA,
                    directAudioBytes = (bestM4a ?: bestAnyAudio)?.bytes ?: 0L
                ),
                AudioQualityOption(
                    id = "best",
                    label = "Original",
                    audioFormat = "best",
                    sizeBytes = bestAnyAudio?.bytes ?: 0L,
                    directAudioUrl = bestAnyAudio?.url,
                    directAudioMime = bestAnyAudio?.mime.orEmpty(),
                    directUserAgent = VISIONOS_YT_UA,
                    directAudioBytes = bestAnyAudio?.bytes ?: 0L
                )
            )

            Log.i(TAG, "YouTube VISIONOS direct fetch done in ${System.currentTimeMillis() - t0}ms (${videoOptions.size} tiers)")
            InspectedMedia(
                url = url,
                title = title,
                uploader = author,
                hostLabel = "youtube.com",
                durationSec = durationSec,
                thumbnailUrl = thumbUrl,
                localThumbPath = localThumb,
                hasSubtitles = hasSubs,
                isPlaylist = UrlExtractor.isPlaylistUrl(url),
                videoOptions = videoOptions.take(6),
                audioOptions = audioOptions
            )
        } catch (t: Throwable) {
            Log.d(TAG, "YouTube VISIONOS fallback: ${t.message}")
            null
        }
    }

    // =========================================================================
    // 1B. FAST X / TWITTER DIRECT INSPECTOR (VIDEOS, GIFS & ORIGINAL PHOTOS!)
    // =========================================================================

    private fun tryFetchXFast(ctx: Context, url: String): InspectedMedia? {
        val (user, tweetId) = UrlExtractor.extractXTweet(url) ?: return null
        val t0 = System.currentTimeMillis()
        return try {
            val apiUrl = "https://api.fxtwitter.com/$user/status/$tweetId"
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 7000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Falcon/1.0 (+https://github.com/RahulKartikey/Falcon)")
                setRequestProperty("Accept", "application/json")
            }
            val body = try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }

            val root = JSONObject(body)
            val tweet = root.optJSONObject("tweet") ?: return null
            val media = tweet.optJSONObject("media") ?: return null

            val authorObj = tweet.optJSONObject("author")
            val authorName = authorObj?.optString("screen_name")?.trim().orEmpty()
                .ifBlank { authorObj?.optString("name")?.trim().orEmpty() }
            val rawText = tweet.optString("text").trim()
                .replace(Regex("""https?://t\.co/\S+"""), "")
                .trim()
            val title = when {
                rawText.isNotBlank() -> rawText.lines().first().trim().take(72)
                authorName.isNotBlank() -> "Post by @$authorName"
                else -> "X Post"
            }

            val videosArr = media.optJSONArray("videos")
            val photosArr = media.optJSONArray("photos")
            val allArr = media.optJSONArray("all")

            val videoCount = videosArr?.length() ?: 0
            val photoCount = photosArr?.length() ?: 0
            if (videoCount == 0 && photoCount == 0) return null

            // Case 1: Single Video / GIF -> Direct resolution pills + instant MP3/M4A audio!
            if (videoCount == 1 && photoCount == 0) {
                val vid = videosArr!!.optJSONObject(0) ?: return null
                val dur = vid.optDouble("duration", 0.0).roundToLong().coerceAtLeast(0L)
                val thumbUrl = vid.optString("thumbnail_url").trim().takeIf { it.startsWith("http") }
                val localThumb = thumbUrl?.let { downloadPreviewFile(ctx, it, "x_${tweetId}_v.jpg") }
                val mainUrl = vid.optString("url").trim().takeIf { it.startsWith("http") }

                data class XVar(val tier: Int, val bitrate: Long, val url: String)
                val parsedVars = ArrayList<XVar>()
                val vars = vid.optJSONArray("variants")
                val dimRegex = Regex("""/(\d{2,4})x(\d{2,4})/""")

                if (vars != null) {
                    for (i in 0 until vars.length()) {
                        val v = vars.optJSONObject(i) ?: continue
                        if (!v.optString("content_type").equals("video/mp4", ignoreCase = true)) continue
                        val vu = v.optString("url").trim()
                        if (!vu.startsWith("http")) continue
                        val br = v.optLong("bitrate", 0L)
                        val dm = dimRegex.find(vu)
                        val vw = dm?.groupValues?.getOrNull(1)?.toIntOrNull() ?: vid.optInt("width", 0)
                        val vh = dm?.groupValues?.getOrNull(2)?.toIntOrNull() ?: vid.optInt("height", 0)
                        val eff = if (vw > 0 && vh > 0) minOf(vw, vh) else maxOf(vw, vh)
                        val tier = if (eff >= 144) bucketResolution(eff) else 720
                        parsedVars.add(XVar(tier, br, vu))
                    }
                }
                if (parsedVars.isEmpty() && mainUrl != null) {
                    val vw = vid.optInt("width", 0)
                    val vh = vid.optInt("height", 0)
                    val eff = if (vw > 0 && vh > 0) minOf(vw, vh) else 720
                    parsedVars.add(XVar(bucketResolution(eff.coerceAtLeast(240)), 0L, mainUrl))
                }
                if (parsedVars.isEmpty()) return null

                val videoOptions = parsedVars.groupBy { it.tier }
                    .toSortedMap(compareByDescending { it })
                    .mapNotNull { (tier, list) ->
                        val best = list.maxByOrNull { it.bitrate } ?: return@mapNotNull null
                        val estBytes = if (best.bitrate > 0L && dur > 0L) {
                            ((best.bitrate / 8.0) * dur).roundToLong()
                        } else 0L
                        val label = when {
                            tier >= 2160 -> "4K"
                            tier >= 1440 -> "2K"
                            else -> "${tier}p"
                        }
                        VideoQualityOption(
                            height = tier,
                            label = label,
                            subLabel = "MP4",
                            sizeBytes = estBytes,
                            formatSelector = "",
                            sortSpec = "res:$tier,ext:mp4:m4a",
                            directDownloadUrl = best.url,
                            directAudioUrl = null,
                            directVideoMime = "video/mp4",
                            directUserAgent = DESKTOP_UA,
                            directVideoBytes = estBytes
                        )
                    }

                val bestMp4Url = videoOptions.firstOrNull()?.directDownloadUrl ?: mainUrl
                val audioOptions = listOf(
                    AudioQualityOption(
                        id = "mp3",
                        label = "MP3 · HQ",
                        audioFormat = "mp3",
                        sizeBytes = if (dur > 0L) dur * 24_000L else 0L,
                        directAudioUrl = bestMp4Url,
                        directAudioMime = "video/mp4",
                        directUserAgent = DESKTOP_UA
                    ),
                    AudioQualityOption(
                        id = "m4a",
                        label = "M4A · AAC",
                        audioFormat = "m4a",
                        sizeBytes = if (dur > 0L) dur * 16_000L else 0L,
                        directAudioUrl = bestMp4Url,
                        directAudioMime = "video/mp4",
                        directUserAgent = DESKTOP_UA
                    )
                )

                Log.i(TAG, "X fast video ($tweetId) fetched in ${System.currentTimeMillis() - t0}ms (${videoOptions.size} tiers)")
                return InspectedMedia(
                    url = url,
                    title = title,
                    uploader = if (authorName.isNotBlank()) "@$authorName" else "",
                    hostLabel = "x.com",
                    durationSec = dur,
                    thumbnailUrl = thumbUrl,
                    localThumbPath = localThumb,
                    hasSubtitles = false,
                    isPlaylist = false,
                    videoOptions = videoOptions.take(6),
                    audioOptions = audioOptions
                )
            }

            // Case 2: Photos or Multi-Media Carousel -> Swipeable Full-Screen Gallery!
            val slides = ArrayList<CarouselSlide>()
            if (allArr != null && allArr.length() > 0) {
                for (i in 0 until allArr.length()) {
                    val item = allArr.optJSONObject(i) ?: continue
                    val type = item.optString("type").lowercase()
                    val isVid = type == "video" || type == "gif"
                    val dl = item.optString("url").trim()
                    if (!dl.startsWith("http")) continue
                    val finalDl = if (!isVid && dl.contains("pbs.twimg.com/media/")) {
                        if ("name=" in dl) dl.replace(Regex("name=[^&]+"), "name=orig")
                        else if ("?" in dl) "$dl&name=orig" else "$dl?name=orig"
                    } else dl
                    val prev = if (isVid) {
                        item.optString("thumbnail_url").trim().takeIf { it.startsWith("http") } ?: finalDl
                    } else dl
                    slides.add(CarouselSlide(slides.size, isVid, prev, finalDl))
                }
            } else if (photosArr != null) {
                for (i in 0 until photosArr.length()) {
                    val p = photosArr.optJSONObject(i) ?: continue
                    val pu = p.optString("url").trim()
                    if (!pu.startsWith("http")) continue
                    val orig = if (pu.contains("pbs.twimg.com/media/")) {
                        if ("name=" in pu) pu.replace(Regex("name=[^&]+"), "name=orig")
                        else if ("?" in pu) "$pu&name=orig" else "$pu?name=orig"
                    } else pu
                    slides.add(CarouselSlide(slides.size, false, pu, orig))
                }
            }
            if (slides.isEmpty()) return null

            val firstThumb = downloadPreviewFile(ctx, slides.first().previewUrl, "x_${tweetId}_0.jpg")
            slides.first().localPreviewPath = firstThumb
            Log.i(TAG, "X fast gallery ($tweetId) fetched in ${System.currentTimeMillis() - t0}ms (${slides.size} slides)")
            InspectedMedia(
                url = url,
                title = title,
                uploader = if (authorName.isNotBlank()) "@$authorName" else "",
                hostLabel = "x.com",
                durationSec = 0L,
                thumbnailUrl = slides.first().previewUrl,
                localThumbPath = firstThumb,
                hasSubtitles = false,
                isPlaylist = false,
                videoOptions = emptyList(),
                audioOptions = emptyList(),
                carouselSlides = slides
            )
        } catch (t: Throwable) {
            Log.d(TAG, "X fast fallback for $tweetId: ${t.message}")
            null
        }
    }

    // =========================================================================
    // 2. FAST INSTAGRAM GRAPHQL INSPECTOR (PHOTOS, CAROUSELS, REELS & RULING!)
    // =========================================================================

    private fun tryFetchInstagramGraphQl(ctx: Context, url: String): InspectedMedia? {
        val code = UrlExtractor.extractInstagramShortcode(url) ?: return null
        val mediaId = UrlExtractor.instagramShortcodeToMediaId(code) ?: return null
        val t0 = System.currentTimeMillis()
        val cookieJar = LinkedHashMap<String, String>()

        // Attach local user Instagram cookies if signed in (unlocks restricted Reels!)
        loadNetscapeCookiesIntoMap(CookieStore.cookieFileIfPresent(ctx, CookieStore.Site.INSTAGRAM), cookieJar)
        val isSignedIn = cookieJar.containsKey("sessionid")
        val hadCsrfInitially = !cookieJar["csrftoken"].isNullOrBlank()

        try {
            // Signed-in fast path: hit authenticated Web API first (<0.5s, zero wasted logged-out calls!)
            if (isSignedIn) {
                tryFetchInstagramAuthenticatedMedia(ctx, url, code, mediaId, cookieJar)?.let {
                    Log.i(TAG, "IG authenticated fast fetch ($code) done in ${System.currentTimeMillis() - t0}ms")
                    return it
                }
            }

            // Step A: Fetch post page to obtain fresh LSD token, fallback csrf_token & initial cookies
            val postPageUrl = "https://www.instagram.com/p/$code/"
            val pageResp = httpRequest(
                urlStr = postPageUrl,
                method = "GET",
                cookies = cookieJar,
                headers = mapOf(
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9"
                )
            )
            val lsd = pageResp?.let {
                Regex(""""LSD",\[\],\{"token":"([^"]+)"""").find(it)?.groupValues?.getOrNull(1)
            } ?: "AVqbxe3J_YA"
            if (cookieJar["csrftoken"].isNullOrBlank() && pageResp != null) {
                Regex(""""csrf_token"\s*:\s*"([^"]+)"""").find(pageResp)?.groupValues?.getOrNull(1)
                    ?.trim()?.takeIf { it.isNotEmpty() && !it.equals("deleted", ignoreCase = true) }
                    ?.let { cookieJar["csrftoken"] = it }
            }

            // Step B: Official `get_ruling_for_content` check (sets csrftoken + detects audience restrictions!)
            val rulingResp = httpRequest(
                urlStr = "https://www.instagram.com/api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=$mediaId",
                method = "GET",
                cookies = cookieJar,
                headers = mapOf(
                    "X-IG-App-ID" to IG_APP_ID,
                    "X-ASBD-ID" to "129477",
                    "Referer" to postPageUrl,
                    "Accept" to "*/*"
                )
            )
            if (rulingResp != null && rulingResp.trimStart().startsWith("{")) {
                val rObj = JSONObject(rulingResp)
                val rTitle = rObj.optString("title").trim()
                val rDesc = rObj.optString("description").trim()
                if (rTitle.isNotBlank()) {
                    Log.i(TAG, "IG ruling for $code: $rTitle — $rDesc (signedIn=$isSignedIn)")
                    if (!isSignedIn) {
                        val combined = listOf(rTitle, rDesc).filter { it.isNotBlank() }.joinToString(": ")
                        return makeLoginPrompt(
                            url = url,
                            title = "Restricted Instagram Post",
                            host = "instagram.com",
                            site = CookieStore.Site.INSTAGRAM,
                            reason = "$combined\nSign in locally to your Instagram account in Falcon to access it."
                        )
                    }
                    // Retry authenticated fetch only if page/ruling populated a missing csrftoken
                    if (!hadCsrfInitially && !cookieJar["csrftoken"].isNullOrBlank()) {
                        tryFetchInstagramAuthenticatedMedia(ctx, url, code, mediaId, cookieJar)?.let { return it }
                    }
                    return null
                }
            }

            // If signed in and GraphQL logged-out path returns null, retry authenticated fetch only if csrftoken was newly obtained
            val gqlTry = fetchIgGraphQlInfo(postPageUrl, mediaId, lsd, cookieJar)
            val info = gqlTry ?: if (isSignedIn && !hadCsrfInitially && !cookieJar["csrftoken"].isNullOrBlank()) {
                tryFetchInstagramAuthenticatedMedia(ctx, url, code, mediaId, cookieJar)?.let { return it }
                null
            } else null
            if (info == null) return null

            val author = info.optJSONObject("user")?.optString("username").orEmpty()
            val caption = info.optJSONObject("caption")?.optString("text").orEmpty()
            val title = when {
                caption.isNotBlank() -> caption.lines().first().trim().take(72)
                author.isNotBlank() -> "Post by $author"
                else -> "Instagram"
            }

            // Case 1: Multi-slide Carousel (`carousel_media`)
            val carouselArr = info.optJSONArray("carousel_media")
            if (carouselArr != null && carouselArr.length() > 0) {
                val slides = ArrayList<CarouselSlide>(carouselArr.length())
                for (i in 0 until carouselArr.length()) {
                    val item = carouselArr.optJSONObject(i) ?: continue
                    val vidUrl = extractBestIgVideoUrl(item)
                    val imgUrl = extractBestIgImageUrl(item)
                    val previewUrl = item.optString("display_uri").trim()
                        .takeIf { it.startsWith("http") } ?: imgUrl.orEmpty()
                    val isVid = vidUrl != null
                    val dlUrl = vidUrl ?: imgUrl ?: continue
                    slides.add(
                        CarouselSlide(
                            index = slides.size,
                            isVideo = isVid,
                            previewUrl = previewUrl.ifBlank { dlUrl },
                            downloadUrl = dlUrl
                        )
                    )
                }
                if (slides.isNotEmpty()) {
                    val firstThumb = downloadPreviewFile(ctx, slides.first().previewUrl, "ig_${code}_0.jpg")
                    slides.first().localPreviewPath = firstThumb
                    Log.i(TAG, "IG GraphQL carousel ($code) fetched in ${System.currentTimeMillis() - t0}ms (${slides.size} slides)")
                    return InspectedMedia(
                        url = url,
                        title = title,
                        uploader = author,
                        hostLabel = "instagram.com",
                        durationSec = 0L,
                        thumbnailUrl = slides.first().previewUrl,
                        localThumbPath = firstThumb,
                        hasSubtitles = false,
                        isPlaylist = false,
                        videoOptions = emptyList(),
                        audioOptions = emptyList(),
                        carouselSlides = slides
                    )
                }
            }

            // Case 2: Single Video / Reel (`video_versions`) -> Direct instant MP4 + Audio options!
            val directVidUrl = extractBestIgVideoUrl(info)
            if (directVidUrl != null) {
                val thumbUrl = info.optString("display_uri").trim().takeIf { it.startsWith("http") }
                    ?: extractBestIgImageUrl(info)
                val localThumb = thumbUrl?.let { downloadPreviewFile(ctx, it, "ig_${code}_v.jpg") }
                val ow = info.optInt("original_width", 0)
                val oh = info.optInt("original_height", 0)
                val eff = if (ow > 0 && oh > 0) minOf(ow, oh) else oh
                val tier = if (eff >= 144) bucketResolution(eff) else 1080
                val label = if (eff >= 144) "${tier}p" else "Best"
                val dur = info.optDouble("video_duration", 0.0).roundToLong().coerceAtLeast(0L)

                Log.i(TAG, "IG GraphQL video ($code) fetched in ${System.currentTimeMillis() - t0}ms (${ow}x${oh})")
                return InspectedMedia(
                    url = url,
                    title = title,
                    uploader = author,
                    hostLabel = "instagram.com",
                    durationSec = dur,
                    thumbnailUrl = thumbUrl,
                    localThumbPath = localThumb,
                    hasSubtitles = false,
                    isPlaylist = false,
                    videoOptions = listOf(
                        VideoQualityOption(
                            height = tier,
                            label = label,
                            subLabel = "Original",
                            sizeBytes = 0L,
                            formatSelector = "",
                            sortSpec = "res,ext:mp4:m4a",
                            directDownloadUrl = directVidUrl,
                            directVideoMime = "video/mp4",
                            directUserAgent = DESKTOP_UA
                        )
                    ),
                    audioOptions = listOf(
                        AudioQualityOption(
                            id = "mp3",
                            label = "MP3 · HQ",
                            audioFormat = "mp3",
                            sizeBytes = 0L,
                            directAudioUrl = directVidUrl,
                            directAudioMime = "video/mp4",
                            directUserAgent = DESKTOP_UA
                        ),
                        AudioQualityOption(
                            id = "m4a",
                            label = "M4A · AAC",
                            audioFormat = "m4a",
                            sizeBytes = 0L,
                            directAudioUrl = directVidUrl,
                            directAudioMime = "video/mp4",
                            directUserAgent = DESKTOP_UA
                        )
                    )
                )
            }

            // Case 3: Single Photo Post (`image_versions2.candidates[0].url` — full 1440px original!)
            val fullPhotoUrl = extractBestIgImageUrl(info)
            if (fullPhotoUrl != null) {
                val previewUrl = info.optString("display_uri").trim().takeIf { it.startsWith("http") } ?: fullPhotoUrl
                val firstThumb = downloadPreviewFile(ctx, previewUrl, "ig_${code}_p.jpg")
                val slide = CarouselSlide(
                    index = 0,
                    isVideo = false,
                    previewUrl = previewUrl,
                    downloadUrl = fullPhotoUrl,
                    localPreviewPath = firstThumb
                )
                Log.i(TAG, "IG GraphQL photo ($code) fetched in ${System.currentTimeMillis() - t0}ms")
                return InspectedMedia(
                    url = url,
                    title = title,
                    uploader = author,
                    hostLabel = "instagram.com",
                    durationSec = 0L,
                    thumbnailUrl = fullPhotoUrl,
                    localThumbPath = firstThumb,
                    hasSubtitles = false,
                    isPlaylist = false,
                    videoOptions = emptyList(),
                    audioOptions = emptyList(),
                    carouselSlides = listOf(slide)
                )
            }
            return null
        } catch (t: Throwable) {
            Log.d(TAG, "IG GraphQL fallback for $code: ${t.message}")
            return null
        }
    }

    private fun fetchIgGraphQlInfo(
        postPageUrl: String,
        mediaId: String,
        lsd: String,
        cookieJar: MutableMap<String, String>
    ): JSONObject? {
        val csrf = cookieJar["csrftoken"].orEmpty()
        val varsJson = """{"media_id":"$mediaId"}"""
        val formBody = buildString {
            append("lsd=").append(URLEncoder.encode(lsd, "UTF-8"))
            append("&fb_api_caller_class=RelayModern")
            append("&fb_api_req_friendly_name=PolarisLoggedOutDesktopWWWPostRootContentQuery")
            append("&server_timestamps=true")
            append("&variables=").append(URLEncoder.encode(varsJson, "UTF-8"))
            append("&doc_id=").append(IG_POST_DOC_ID)
        }
        val gqlText = httpRequest(
            urlStr = "https://www.instagram.com/api/graphql",
            method = "POST",
            body = formBody,
            cookies = cookieJar,
            headers = mapOf(
                "Content-Type" to "application/x-www-form-urlencoded",
                "X-IG-App-ID" to IG_APP_ID,
                "X-ASBD-ID" to "129477",
                "X-FB-Friendly-Name" to "PolarisLoggedOutDesktopWWWPostRootContentQuery",
                "X-CSRFToken" to csrf,
                "X-FB-LSD" to lsd,
                "X-Requested-With" to "XMLHttpRequest",
                "Origin" to "https://www.instagram.com",
                "Referer" to postPageUrl,
                "Sec-Fetch-Dest" to "empty",
                "Sec-Fetch-Mode" to "cors",
                "Sec-Fetch-Site" to "same-origin"
            )
        ) ?: return null
        if (!gqlText.trimStart().startsWith("{")) return null
        val root = JSONObject(gqlText)
        return root.optJSONObject("data")
            ?.optJSONObject("xig_polaris_media")
            ?.optJSONObject("if_not_gated_logged_out")
    }

    private fun igWebAuthHeaders(
        cookieJar: Map<String, String>,
        referer: String = "https://www.instagram.com/"
    ): Map<String, String> = mapOf(
        "User-Agent" to CookieStore.WEBVIEW_UA,
        "X-IG-App-ID" to IG_APP_ID,
        "X-ASBD-ID" to "129477",
        "X-CSRFToken" to cookieJar["csrftoken"].orEmpty(),
        "X-Requested-With" to "XMLHttpRequest",
        "Referer" to referer,
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
        "Sec-Fetch-Dest" to "empty",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin"
    )

    /**
     * Native <1s Instagram Stories & Highlights inspector using the user's OWN saved local WebView
     * session cookies + matching Mobile Chrome User-Agent. Supports BOTH Photo Stories AND Video
     * Stories + multi-slide Highlights cleanly!
     */
    private fun tryFetchInstagramStoryNative(ctx: Context, url: String): InspectedMedia? {
        val target = UrlExtractor.extractInstagramStoryTarget(url) ?: return null
        val cookieJar = LinkedHashMap<String, String>()
        loadNetscapeCookiesIntoMap(CookieStore.cookieFileIfPresent(ctx, CookieStore.Site.INSTAGRAM), cookieJar)
        if (!cookieJar.containsKey("sessionid")) {
            return makeLoginPrompt(
                url = url,
                title = "Instagram Session Needed",
                host = "instagram.com",
                site = CookieStore.Site.INSTAGRAM,
                reason = "Your Instagram session cookie wasn't captured yet. Tap Connect Instagram, ensure your feed loads, then tap Save."
            )
        }

        val t0 = System.currentTimeMillis()
        return try {
            // Ensure csrftoken is fresh if missing
            if (cookieJar["csrftoken"].isNullOrBlank()) {
                httpRequest(
                    urlStr = "https://www.instagram.com/",
                    method = "GET",
                    cookies = cookieJar,
                    headers = mapOf("User-Agent" to CookieStore.WEBVIEW_UA)
                )
            }

            val reelId: String
            var ownerUsername = target.username.orEmpty()

            if (target.highlightId != null) {
                reelId = "highlight:${target.highlightId}"
            } else {
                val uname = target.username ?: return null
                var userId: String? = null

                // Method 1: Official web_profile_info API with matching WebView UA + session cookies
                val profResp = httpRequest(
                    urlStr = "https://www.instagram.com/api/v1/users/web_profile_info/?username=${URLEncoder.encode(uname, "UTF-8")}",
                    method = "GET",
                    cookies = cookieJar,
                    headers = igWebAuthHeaders(cookieJar, "https://www.instagram.com/$uname/")
                )
                if (profResp != null && profResp.trimStart().startsWith("{")) {
                    val pObj = JSONObject(profResp)
                    userId = pObj.optJSONObject("data")?.optJSONObject("user")?.optString("id")
                        ?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                }

                // Method 2: Fallback profile HTML user_id regex if web_profile_info was rate-limited
                if (userId == null) {
                    val html = httpRequest(
                        urlStr = "https://www.instagram.com/$uname/",
                        method = "GET",
                        cookies = cookieJar,
                        headers = mapOf(
                            "User-Agent" to CookieStore.WEBVIEW_UA,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                        )
                    )
                    if (html != null) {
                        userId = Regex(""""profilePage_(\d+)"""").find(html)?.groupValues?.getOrNull(1)
                            ?: Regex(""""user_id"\s*:\s*"(\d+)"""").find(html)?.groupValues?.getOrNull(1)
                    }
                }
                if (userId == null) {
                    Log.w(TAG, "IG story: could not resolve userId for @$uname")
                    return null
                }
                reelId = userId
            }

            // Fetch reel items via official Web reels_media endpoint (with i.instagram.com fallback)
            val encodedReelId = URLEncoder.encode(reelId, "UTF-8")
            var reelResp = httpRequest(
                urlStr = "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$encodedReelId",
                method = "GET",
                cookies = cookieJar,
                headers = igWebAuthHeaders(cookieJar, url)
            )
            if (reelResp == null || !reelResp.trimStart().startsWith("{")) {
                reelResp = httpRequest(
                    urlStr = "https://i.instagram.com/api/v1/feed/reels_media/?reel_ids=$encodedReelId",
                    method = "GET",
                    cookies = cookieJar,
                    headers = igWebAuthHeaders(cookieJar, url)
                )
            }
            if (reelResp == null || !reelResp.trimStart().startsWith("{")) {
                Log.w(TAG, "IG story: empty/non-JSON reels_media response for $reelId")
                return null
            }

            val root = JSONObject(reelResp)
            if (root.optBoolean("require_login", false) ||
                root.optString("message").contains("login_required", ignoreCase = true)
            ) {
                return makeLoginPrompt(
                    url = url,
                    title = "Instagram Session Expired",
                    host = "instagram.com",
                    site = CookieStore.Site.INSTAGRAM,
                    reason = "Your Instagram session expired. Tap Connect Instagram to refresh your local sign-in."
                )
            }

            val reelObj = root.optJSONObject("reels")?.optJSONObject(reelId)
                ?: root.optJSONArray("reels_media")?.optJSONObject(0)
                ?: return null
            val itemsArr = reelObj.optJSONArray("items") ?: return null
            if (itemsArr.length() == 0) return null

            if (ownerUsername.isBlank()) {
                ownerUsername = reelObj.optJSONObject("user")?.optString("username").orEmpty()
            }
            val reelTitle = reelObj.optString("title").trim()

            // If URL points to a specific story PK, check if it exists in the active reel!
            val targetPk = target.storyPk
            var matchedItem: JSONObject? = null
            if (!targetPk.isNullOrBlank()) {
                for (i in 0 until itemsArr.length()) {
                    val it = itemsArr.optJSONObject(i) ?: continue
                    val pk = it.optString("pk").trim()
                    val id = it.optString("id").trim()
                    if (pk == targetPk || id.startsWith("${targetPk}_") || id == targetPk) {
                        matchedItem = it
                        break
                    }
                }
            }

            val baseTitle = when {
                reelTitle.isNotBlank() && ownerUsername.isNotBlank() -> "$reelTitle · @$ownerUsername"
                ownerUsername.isNotBlank() -> "Story by @$ownerUsername"
                else -> "Instagram Story"
            }

            // Single matched Video story -> direct 1-tap Video + Audio download!
            if (matchedItem != null) {
                val vidUrl = extractBestIgVideoUrl(matchedItem)
                val imgUrl = extractBestIgImageUrl(matchedItem)
                if (vidUrl != null) {
                    val localThumb = imgUrl?.let { downloadPreviewFile(ctx, it, "ig_st_${targetPk}.jpg") }
                    val dur = matchedItem.optDouble("video_duration", 0.0).roundToLong().coerceAtLeast(0L)
                    val ow = matchedItem.optInt("original_width", 0)
                    val oh = matchedItem.optInt("original_height", 0)
                    val eff = if (ow > 0 && oh > 0) minOf(ow, oh) else oh
                    val tier = if (eff >= 144) bucketResolution(eff) else 1080
                    Log.i(TAG, "IG native video story ($targetPk) fetched in ${System.currentTimeMillis() - t0}ms")
                    return InspectedMedia(
                        url = url,
                        title = baseTitle,
                        uploader = ownerUsername,
                        hostLabel = "instagram.com",
                        durationSec = dur,
                        thumbnailUrl = imgUrl,
                        localThumbPath = localThumb,
                        hasSubtitles = false,
                        isPlaylist = false,
                        videoOptions = listOf(
                            VideoQualityOption(
                                height = tier,
                                label = "${tier}p",
                                subLabel = "Original",
                                sizeBytes = 0L,
                                formatSelector = "",
                                sortSpec = "res,ext:mp4:m4a",
                                directDownloadUrl = vidUrl,
                                directVideoMime = "video/mp4",
                                directUserAgent = CookieStore.WEBVIEW_UA
                            )
                        ),
                        audioOptions = listOf(
                            AudioQualityOption("mp3", "MP3 · HQ", "mp3", 0L, vidUrl, "video/mp4", CookieStore.WEBVIEW_UA),
                            AudioQualityOption("m4a", "M4A · AAC", "m4a", 0L, vidUrl, "video/mp4", CookieStore.WEBVIEW_UA)
                        )
                    )
                } else if (imgUrl != null) {
                    val localThumb = downloadPreviewFile(ctx, imgUrl, "ig_st_${targetPk}.jpg")
                    Log.i(TAG, "IG native photo story ($targetPk) fetched in ${System.currentTimeMillis() - t0}ms")
                    return InspectedMedia(
                        url = url,
                        title = baseTitle,
                        uploader = ownerUsername,
                        hostLabel = "instagram.com",
                        durationSec = 0L,
                        thumbnailUrl = imgUrl,
                        localThumbPath = localThumb,
                        hasSubtitles = false,
                        isPlaylist = false,
                        videoOptions = emptyList(),
                        audioOptions = emptyList(),
                        carouselSlides = listOf(CarouselSlide(0, false, imgUrl, imgUrl, localThumb, selected = true))
                    )
                }
            }

            // Full user Story tray or Highlight -> multi-slide swipeable Gallery (both photos & videos!)
            val slides = ArrayList<CarouselSlide>(itemsArr.length())
            for (i in 0 until itemsArr.length()) {
                val item = itemsArr.optJSONObject(i) ?: continue
                val vidUrl = extractBestIgVideoUrl(item)
                val imgUrl = extractBestIgImageUrl(item)
                val isVid = vidUrl != null
                val dlUrl = vidUrl ?: imgUrl ?: continue
                val prev = imgUrl ?: dlUrl
                slides.add(CarouselSlide(slides.size, isVid, prev, dlUrl, selected = true))
            }
            if (slides.isEmpty()) return null

            val firstDlUrl = slides.first().downloadUrl
            val firstThumb = downloadPreviewFile(
                ctx,
                slides.first().previewUrl,
                "ig_st_${(reelId + "_" + firstDlUrl).hashCode()}.jpg"
            )
            slides.first().localPreviewPath = firstThumb
            Log.i(TAG, "IG native story/highlight ($reelId) fetched in ${System.currentTimeMillis() - t0}ms (${slides.size} slides)")
            InspectedMedia(
                url = url,
                title = baseTitle,
                uploader = ownerUsername,
                hostLabel = "instagram.com",
                durationSec = 0L,
                thumbnailUrl = slides.first().previewUrl,
                localThumbPath = firstThumb,
                hasSubtitles = false,
                isPlaylist = false,
                videoOptions = emptyList(),
                audioOptions = emptyList(),
                carouselSlides = slides
            )
        } catch (t: Throwable) {
            Log.w(TAG, "IG native story fallback: ${t.message}")
            null
        }
    }

    /**
     * Native <0.5s authenticated Instagram post/reel/carousel inspector for signed-in users
     * (handles audience-restricted Reels and follower-only posts without slow yt-dlp!).
     */
    private fun tryFetchInstagramAuthenticatedMedia(
        ctx: Context,
        url: String,
        code: String,
        mediaId: String,
        cookieJar: MutableMap<String, String>
    ): InspectedMedia? {
        return try {
            val resp = httpRequest(
                urlStr = "https://www.instagram.com/api/v1/media/$mediaId/info/",
                method = "GET",
                cookies = cookieJar,
                headers = igWebAuthHeaders(cookieJar, "https://www.instagram.com/p/$code/")
            ) ?: return null
            if (!resp.trimStart().startsWith("{")) return null
            val root = JSONObject(resp)
            val item = root.optJSONArray("items")?.optJSONObject(0) ?: return null

            val author = item.optJSONObject("user")?.optString("username").orEmpty()
            val caption = item.optJSONObject("caption")?.optString("text").orEmpty()
            val title = when {
                caption.isNotBlank() -> caption.lines().first().trim().take(72)
                author.isNotBlank() -> "Post by $author"
                else -> "Instagram"
            }

            val carousel = item.optJSONArray("carousel_media")
            if (carousel != null && carousel.length() > 0) {
                val slides = ArrayList<CarouselSlide>(carousel.length())
                for (i in 0 until carousel.length()) {
                    val c = carousel.optJSONObject(i) ?: continue
                    val v = extractBestIgVideoUrl(c)
                    val img = extractBestIgImageUrl(c)
                    val dl = v ?: img ?: continue
                    slides.add(CarouselSlide(slides.size, v != null, img ?: dl, dl))
                }
                if (slides.isNotEmpty()) {
                    val firstThumb = downloadPreviewFile(ctx, slides.first().previewUrl, "ig_auth_${code}_0.jpg")
                    slides.first().localPreviewPath = firstThumb
                    return InspectedMedia(
                        url = url, title = title, uploader = author, hostLabel = "instagram.com",
                        durationSec = 0L, thumbnailUrl = slides.first().previewUrl, localThumbPath = firstThumb,
                        hasSubtitles = false, isPlaylist = false, videoOptions = emptyList(),
                        audioOptions = emptyList(), carouselSlides = slides
                    )
                }
            }

            val vidUrl = extractBestIgVideoUrl(item)
            val imgUrl = extractBestIgImageUrl(item)
            if (vidUrl != null) {
                val localThumb = imgUrl?.let { downloadPreviewFile(ctx, it, "ig_auth_${code}_v.jpg") }
                val dur = item.optDouble("video_duration", 0.0).roundToLong().coerceAtLeast(0L)
                val ow = item.optInt("original_width", 0)
                val oh = item.optInt("original_height", 0)
                val eff = if (ow > 0 && oh > 0) minOf(ow, oh) else oh
                val tier = if (eff >= 144) bucketResolution(eff) else 1080
                return InspectedMedia(
                    url = url, title = title, uploader = author, hostLabel = "instagram.com",
                    durationSec = dur, thumbnailUrl = imgUrl, localThumbPath = localThumb,
                    hasSubtitles = false, isPlaylist = false,
                    videoOptions = listOf(
                        VideoQualityOption(
                            height = tier, label = "${tier}p", subLabel = "Original", sizeBytes = 0L,
                            formatSelector = "", sortSpec = "res,ext:mp4:m4a",
                            directDownloadUrl = vidUrl, directVideoMime = "video/mp4",
                            directUserAgent = CookieStore.WEBVIEW_UA
                        )
                    ),
                    audioOptions = listOf(
                        AudioQualityOption("mp3", "MP3 · HQ", "mp3", 0L, vidUrl, "video/mp4", CookieStore.WEBVIEW_UA),
                        AudioQualityOption("m4a", "M4A · AAC", "m4a", 0L, vidUrl, "video/mp4", CookieStore.WEBVIEW_UA)
                    )
                )
            }
            if (imgUrl != null) {
                val localThumb = downloadPreviewFile(ctx, imgUrl, "ig_auth_${code}_p.jpg")
                return InspectedMedia(
                    url = url, title = title, uploader = author, hostLabel = "instagram.com",
                    durationSec = 0L, thumbnailUrl = imgUrl, localThumbPath = localThumb,
                    hasSubtitles = false, isPlaylist = false, videoOptions = emptyList(), audioOptions = emptyList(),
                    carouselSlides = listOf(CarouselSlide(0, false, imgUrl, imgUrl, localThumb))
                )
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractBestIgImageUrl(node: JSONObject): String? {
        val iv2 = node.optJSONObject("image_versions2")
        val cands = iv2?.optJSONArray("candidates")
        if (cands != null && cands.length() > 0) {
            // Candidates[0] is Instagram's highest-resolution original image (e.g. 1440x1440)
            val best = cands.optJSONObject(0)?.optString("url")?.trim()
            if (!best.isNullOrBlank() && best.startsWith("http")) return best
        }
        val firstFrame = iv2?.optJSONObject("additional_candidates")
            ?.optJSONObject("first_frame")?.optString("url")?.trim()
        if (!firstFrame.isNullOrBlank() && firstFrame.startsWith("http")) return firstFrame
        return node.optString("display_uri").trim().takeIf { it.startsWith("http") }
            ?: node.optString("display_url").trim().takeIf { it.startsWith("http") }
    }

    private fun extractBestIgVideoUrl(node: JSONObject): String? {
        val vids = node.optJSONArray("video_versions")
        if (vids != null && vids.length() > 0) {
            val first = vids.optJSONObject(0)?.optString("url")?.trim()
            if (!first.isNullOrBlank() && first.startsWith("http")) return first
        }
        return node.optString("video_url").trim().takeIf { it.startsWith("http") }
    }

    /**
     * Ultra-reliable fallback for single public Instagram photo posts via `/p/<code>/media/?size=l`.
     */
    private fun tryFetchInstagramMediaRedirect(ctx: Context, url: String): InspectedMedia? {
        val code = UrlExtractor.extractInstagramShortcode(url) ?: return null
        val mediaEndpoint = "https://www.instagram.com/p/$code/media/?size=l"
        return try {
            val conn = (URL(mediaEndpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_UA)
            }
            try {
                val ct = conn.contentType.orEmpty().lowercase()
                val finalUrl = conn.url.toString()
                if (conn.responseCode in 200..299 && ct.startsWith("image/")) {
                    val dir = File(ctx.cacheDir, "previews").apply { mkdirs() }
                    val dest = File(dir, "ig_media_$code.jpg")
                    conn.inputStream.use { input ->
                        FileOutputStream(dest).use { out -> input.copyTo(out) }
                    }
                    if (!dest.exists() || dest.length() < 1024L) return null
                    val slide = CarouselSlide(
                        index = 0,
                        isVideo = false,
                        previewUrl = finalUrl,
                        downloadUrl = finalUrl,
                        localPreviewPath = dest.absolutePath
                    )
                    InspectedMedia(
                        url = url,
                        title = "Instagram Photo",
                        uploader = "",
                        hostLabel = "instagram.com",
                        durationSec = 0L,
                        thumbnailUrl = finalUrl,
                        localThumbPath = dest.absolutePath,
                        hasSubtitles = false,
                        isPlaylist = false,
                        videoOptions = emptyList(),
                        audioOptions = emptyList(),
                        carouselSlides = listOf(slide)
                    )
                } else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    // =========================================================================
    // 3. FAST PLAYLIST & YT-DLP FALLBACK ENGINE
    // =========================================================================

    private fun inspectFlatPlaylist(ctx: Context, token: String, url: String): InspectedMedia? {
        if (!FalconApp.awaitEngineReady(ctx)) {
            throw IllegalStateException("Download engine initializing — try again")
        }
        val pid = "pl_$token"
        activeInspectPid.set(pid)
        val req = YoutubeDLRequest(url).apply {
            addOption("--flat-playlist")
            addOption("--dump-single-json")
            addOption("--playlist-end", "100")
            addOption("--no-warnings")
            addOption("--no-update")
            addOption("--socket-timeout", "15")
            addOption("--cache-dir", FalconApp.ytDlpCacheDir(ctx).absolutePath)
            CookieStore.cookieFileForUrl(ctx, url)?.let { addOption("--cookies", it.absolutePath) }
        }
        val resp = YoutubeDL.getInstance().execute(req, pid)
        activeInspectPid.compareAndSet(pid, null)
        if (activeInspectToken.get() != token) return null

        val jsonText = resp.out.lines().lastOrNull { it.trimStart().startsWith("{") }
            ?: throw IllegalStateException("No playlist metadata returned")
        val root = JSONObject(jsonText)
        val entriesArr = root.optJSONArray("entries")
        if (entriesArr == null || entriesArr.length() == 0) return null

        val entries = ArrayList<PlaylistEntry>(entriesArr.length())
        for (i in 0 until entriesArr.length()) {
            val e = entriesArr.optJSONObject(i) ?: continue
            val eTitle = e.optString("title").trim()
            if (eTitle.equals("[Deleted video]", true) || eTitle.equals("[Private video]", true)) continue
            val eUrl = e.optString("webpage_url").trim()
                .ifBlank { e.optString("url").trim() }
                .let { raw ->
                    when {
                        raw.startsWith("http") -> raw
                        raw.isNotBlank() && UrlExtractor.isYouTubeUrl(url) -> "https://www.youtube.com/watch?v=$raw"
                        else -> ""
                    }
                }
            if (eUrl.isBlank()) continue
            val dur = e.optDouble("duration", 0.0).roundToLong().coerceAtLeast(0L)
            val thumb = e.optString("thumbnail").trim().takeIf { it.startsWith("http") }
                ?: e.optJSONArray("thumbnails")?.let { arr ->
                    if (arr.length() > 0) arr.optJSONObject(arr.length() - 1)?.optString("url") else null
                }
            entries.add(
                PlaylistEntry(
                    index = entries.size + 1,
                    title = eTitle.ifBlank { "Video ${entries.size + 1}" },
                    url = eUrl,
                    durationSec = dur,
                    thumbnailUrl = thumb
                )
            )
        }
        if (entries.isEmpty()) return null

        val plTitle = root.optString("title").trim().ifBlank { "Playlist (${entries.size} videos)" }
        val uploader = root.optString("uploader").trim().ifBlank { root.optString("channel").trim() }
        val firstThumbUrl = root.optString("thumbnail").trim().takeIf { it.startsWith("http") }
            ?: entries.firstNotNullOfOrNull { it.thumbnailUrl }
        val localThumb = firstThumbUrl?.let { downloadPreviewFile(ctx, it, "pl_${url.hashCode()}.jpg") }

        return InspectedMedia(
            url = url,
            title = plTitle,
            uploader = uploader,
            hostLabel = UrlExtractor.hostLabel(url),
            durationSec = entries.sumOf { it.durationSec },
            thumbnailUrl = firstThumbUrl,
            localThumbPath = localThumb,
            hasSubtitles = false,
            isPlaylist = true,
            videoOptions = emptyList(),
            audioOptions = emptyList(),
            playlistEntries = entries
        )
    }

    private fun inspectWithYtDlp(
        ctx: Context,
        token: String,
        url: String,
        flatPlaylist: Boolean,
        allowPlaylist: Boolean
    ): InspectedMedia? {
        if (!FalconApp.awaitEngineReady(ctx)) {
            throw IllegalStateException("Download engine initializing — try again")
        }

        val pid = "inspect_$token"
        activeInspectPid.set(pid)
        val req = YoutubeDLRequest(url).apply {
            addOption("--dump-single-json")
            if (flatPlaylist) addOption("--flat-playlist")
            if (!allowPlaylist) addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-update")
            addOption("--socket-timeout", "15")
            addOption("--cache-dir", FalconApp.ytDlpCacheDir(ctx).absolutePath)
            if (UrlExtractor.isYouTubeUrl(url)) {
                addOption("--extractor-args", "youtube:skip=hls,translated_subs")
            }
            CookieStore.cookieFileForUrl(ctx, url)?.let { addOption("--cookies", it.absolutePath) }
        }

        val resp = YoutubeDL.getInstance().execute(req, pid)
        activeInspectPid.compareAndSet(pid, null)
        if (activeInspectToken.get() != token) return null

        val jsonText = resp.out.lines()
            .lastOrNull { it.trimStart().startsWith("{") }
            ?: throw IllegalStateException("No metadata returned")

        val root = JSONObject(jsonText)

        val entriesArr = root.optJSONArray("entries")
        if (entriesArr != null && entriesArr.length() > 1 && root.optJSONArray("formats") == null) {
            val entries = ArrayList<PlaylistEntry>()
            for (i in 0 until entriesArr.length()) {
                val e = entriesArr.optJSONObject(i) ?: continue
                val eUrl = e.optString("webpage_url").trim().ifBlank { e.optString("url").trim() }
                if (!eUrl.startsWith("http")) continue
                entries.add(
                    PlaylistEntry(
                        index = entries.size + 1,
                        title = e.optString("title").trim().ifBlank { "Item ${entries.size + 1}" },
                        url = eUrl,
                        durationSec = e.optDouble("duration", 0.0).roundToLong().coerceAtLeast(0L),
                        thumbnailUrl = e.optString("thumbnail").trim().takeIf { it.startsWith("http") }
                    )
                )
            }
            if (entries.isNotEmpty()) {
                val firstThumb = entries.firstNotNullOfOrNull { it.thumbnailUrl }
                return InspectedMedia(
                    url = url,
                    title = root.optString("title").trim().ifBlank { "Collection (${entries.size} items)" },
                    uploader = root.optString("uploader").trim(),
                    hostLabel = UrlExtractor.hostLabel(url),
                    durationSec = entries.sumOf { it.durationSec },
                    thumbnailUrl = firstThumb,
                    localThumbPath = firstThumb?.let { downloadPreviewFile(ctx, it, "pl_${url.hashCode()}.jpg") },
                    hasSubtitles = false,
                    isPlaylist = true,
                    videoOptions = emptyList(),
                    audioOptions = emptyList(),
                    playlistEntries = entries
                )
            }
        }

        val cachedInfoPath = saveInfoJsonCache(ctx, url, jsonText)
        return parseYtDlpJson(ctx, url, root, cachedInfoPath)
    }

    private fun saveInfoJsonCache(ctx: Context, url: String, jsonText: String): String? {
        return try {
            val dir = File(ctx.cacheDir, "info_cache").apply { mkdirs() }
            val cutoff = System.currentTimeMillis() - 20L * 60L * 1000L
            dir.listFiles()?.forEach { f -> if (f.lastModified() < cutoff) f.delete() }
            val out = File(dir, "info_${url.hashCode()}_${System.currentTimeMillis()}.json")
            out.writeText(jsonText, Charsets.UTF_8)
            out.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseYtDlpJson(
        ctx: Context,
        url: String,
        root: JSONObject,
        infoJsonPath: String?
    ): InspectedMedia {
        val title = root.optString("title").trim().ifBlank { UrlExtractor.hostLabel(url) }
        val uploader = root.optString("uploader").trim()
            .ifBlank { root.optString("channel").trim() }
        val durationSec = root.optDouble("duration", 0.0).roundToLong().coerceAtLeast(0L)
        val thumbUrl = root.optString("thumbnail").trim().takeIf { it.startsWith("http") }
        val localThumb = thumbUrl?.let { downloadPreviewFile(ctx, it, "thumb_${url.hashCode()}.jpg") }

        val hasSubs = (root.optJSONObject("subtitles")?.length() ?: 0) > 0 ||
            (root.optJSONObject("automatic_captions")?.length() ?: 0) > 0

        val formats = root.optJSONArray("formats") ?: JSONArray()
        var bestAudioBytes = 0L
        var bestAudioTbr = 0.0
        var bestAudioId = ""
        var bestM4aAudioId = ""
        var bestM4aAudioTbr = 0.0
        var bestM4aAudioBytes = 0L

        data class RawVideo(
            val height: Int,
            val fps: Int,
            val ext: String,
            val vcodec: String,
            val bytes: Long,
            val hasAudio: Boolean,
            val formatId: String
        )

        val videos = ArrayList<RawVideo>()

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val vcodec = f.optString("vcodec", "none")
            val acodec = f.optString("acodec", "none")
            val ext = f.optString("ext", "")
            val formatId = f.optString("format_id", "")
            val protocol = f.optString("protocol", "")
            if (ext == "mhtml" || protocol == "mhtml") continue

            val height = f.optInt("height", 0)
            val width = f.optInt("width", 0)
            val fps = f.optDouble("fps", 0.0).roundToIntSafe()
            val tbr = f.optDouble("tbr", f.optDouble("vbr", f.optDouble("abr", 0.0)))
            var bytes = f.optLong("filesize", 0L)
            if (bytes <= 0L) bytes = f.optLong("filesize_approx", 0L)
            if (bytes <= 0L && tbr > 0.0 && durationSec > 0L) {
                bytes = ((tbr * 1000.0 / 8.0) * durationSec).roundToLong()
            }

            val isAudioOnly = (vcodec == "none" || vcodec.isBlank()) && acodec != "none" && acodec.isNotBlank()
            if (isAudioOnly) {
                if (tbr > bestAudioTbr || (bytes > bestAudioBytes && bestAudioTbr == 0.0)) {
                    bestAudioTbr = tbr
                    bestAudioBytes = bytes
                    bestAudioId = formatId
                }
                if (ext == "m4a" && tbr > bestM4aAudioTbr) {
                    bestM4aAudioTbr = tbr
                    bestM4aAudioBytes = bytes
                    bestM4aAudioId = formatId
                }
                continue
            }

            val hasVideo = vcodec != "none" && vcodec.isNotBlank()
            if (!hasVideo && height <= 0) continue

            val effectiveRes = when {
                width > 0 && height > 0 -> minOf(width, height)
                height > 0 -> height
                else -> 0
            }
            if (effectiveRes < 144) continue

            val bucket = bucketResolution(effectiveRes)
            val hasAudio = acodec != "none" && acodec.isNotBlank()
            videos.add(RawVideo(bucket, fps, ext, vcodec, bytes, hasAudio, formatId))
        }

        val chosenAudioId = bestM4aAudioId.ifBlank { bestAudioId }
        val chosenAudioBytes = if (bestM4aAudioId.isNotBlank()) bestM4aAudioBytes else bestAudioBytes

        val grouped = videos.groupBy { it.height }
        val videoOptions = ArrayList<VideoQualityOption>()

        for (tier in grouped.keys.sortedDescending()) {
            val picked = grouped[tier]?.maxWithOrNull(
                compareBy<RawVideo>(
                    { if (tier <= 1080 && it.vcodec.startsWith("avc")) 2 else if (it.ext == "mp4") 1 else 0 },
                    { it.fps },
                    { it.bytes }
                )
            ) ?: continue

            val totalBytes = if (picked.hasAudio) picked.bytes
            else if (picked.bytes > 0L) picked.bytes + chosenAudioBytes
            else 0L

            val tierLabel = when {
                tier >= 2160 -> "4K"
                tier >= 1440 -> "2K"
                else -> "${tier}p"
            }
            val sub = buildString {
                if (tier >= 2160) append("2160p")
                else if (tier >= 1440) append("1440p")
                if (picked.fps >= 50) {
                    if (isNotEmpty()) append(" ")
                    append("${picked.fps}fps")
                }
            }
            val sortSpec = if (tier <= 1080) {
                "res:$tier,vcodec:h264,ext:mp4:m4a"
            } else {
                "res:$tier,ext:mp4:m4a"
            }
            val exactFmt = when {
                picked.formatId.isBlank() -> ""
                picked.hasAudio -> "${picked.formatId}/best[height<=$tier]/best"
                chosenAudioId.isNotBlank() ->
                    "${picked.formatId}+$chosenAudioId/bestvideo[height<=$tier]+bestaudio/best[height<=$tier]/best"
                else -> "${picked.formatId}+bestaudio/${picked.formatId}/best"
            }
            videoOptions.add(VideoQualityOption(tier, tierLabel, sub, totalBytes, exactFmt, sortSpec))
        }

        if (videoOptions.isEmpty()) {
            val approx = root.optLong("filesize", root.optLong("filesize_approx", 0L))
            videoOptions.add(VideoQualityOption(0, "Best", "Original", approx, "", "res,ext:mp4:m4a"))
        }

        val mp3Est = if (durationSec > 0L) (durationSec * 32_000L) else bestAudioBytes
        val m4aEst = if (chosenAudioBytes > 0L) chosenAudioBytes else if (durationSec > 0L) (durationSec * 20_000L) else 0L
        val audioOptions = listOf(
            AudioQualityOption("mp3", "MP3 · HQ", "mp3", mp3Est),
            AudioQualityOption("m4a", "M4A · AAC", "m4a", m4aEst),
            AudioQualityOption("best", "Original", "best", bestAudioBytes)
        )

        return InspectedMedia(
            url = url,
            title = title,
            uploader = uploader,
            hostLabel = UrlExtractor.hostLabel(url),
            durationSec = durationSec,
            thumbnailUrl = thumbUrl,
            localThumbPath = localThumb,
            hasSubtitles = hasSubs,
            isPlaylist = UrlExtractor.isPlaylistUrl(url),
            videoOptions = videoOptions.take(6),
            audioOptions = audioOptions,
            infoJsonPath = infoJsonPath
        )
    }

    // =========================================================================
    // 4. SECONDARY PHOTO EXTRACTORS (IG EMBED, REDDIT, PINTEREST)
    // =========================================================================

    private fun tryFetchInstagramEmbed(ctx: Context, url: String): InspectedMedia? {
        val code = UrlExtractor.extractInstagramShortcode(url) ?: return null
        val embedUrls = listOf(
            "https://www.instagram.com/p/$code/embed/captioned/",
            "https://www.instagram.com/p/$code/embed/"
        )

        var html: String? = null
        for (eu in embedUrls) {
            val fetched = fetchUrlText(
                eu,
                extraHeaders = mapOf(
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "cross-site",
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
            )
            if (fetched != null && (fetched.contains("gql_data") || fetched.contains("EmbeddedMediaImage"))) {
                html = fetched
                break
            }
        }
        val page = html ?: return null

        val slides = ArrayList<CarouselSlide>()
        var author = ""
        var caption = ""

        val gqlJsonStr = extractEmbeddedJsonObject(page, "gql_data")
        if (gqlJsonStr != null) {
            try {
                val obj = JSONObject(gqlJsonStr)
                val media = obj.optJSONObject("shortcode_media")
                    ?: obj.optJSONObject("graphql")?.optJSONObject("shortcode_media")
                    ?: obj
                author = media.optJSONObject("owner")?.optString("username").orEmpty()
                val capEdges = media.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")
                if (capEdges != null && capEdges.length() > 0) {
                    caption = capEdges.optJSONObject(0)?.optJSONObject("node")?.optString("text").orEmpty()
                }
                val sidecar = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
                if (sidecar != null && sidecar.length() > 0) {
                    for (i in 0 until sidecar.length()) {
                        val node = sidecar.optJSONObject(i)?.optJSONObject("node") ?: continue
                        val isVid = node.optBoolean("is_video", false)
                        val imgUrl = node.optString("display_url").trim()
                        val vidUrl = node.optString("video_url").trim()
                        val dl = if (isVid && vidUrl.startsWith("http")) vidUrl else imgUrl
                        if (dl.startsWith("http")) {
                            slides.add(CarouselSlide(slides.size, isVid && vidUrl.startsWith("http"), imgUrl.ifBlank { dl }, dl))
                        }
                    }
                } else {
                    val isVid = media.optBoolean("is_video", false)
                    val imgUrl = media.optString("display_url").trim()
                    val vidUrl = media.optString("video_url").trim()
                    val dl = if (isVid && vidUrl.startsWith("http")) vidUrl else imgUrl
                    if (dl.startsWith("http")) {
                        slides.add(CarouselSlide(0, isVid && vidUrl.startsWith("http"), imgUrl.ifBlank { dl }, dl))
                    }
                }
            } catch (_: Throwable) {
            }
        }

        if (slides.isEmpty()) {
            val imgTag = Regex("""class="EmbeddedMediaImage"[^>]*src="([^"]+)"""")
                .find(page)?.groupValues?.getOrNull(1)?.replace("&amp;", "&")
            if (!imgTag.isNullOrBlank() && imgTag.startsWith("http")) {
                slides.add(CarouselSlide(0, isVideo = false, previewUrl = imgTag, downloadUrl = imgTag))
            }
        }
        if (slides.isEmpty()) return null

        val title = when {
            caption.isNotBlank() -> caption.lines().first().trim().take(72)
            author.isNotBlank() -> "Post by $author"
            else -> "Instagram Post"
        }
        val firstSlide = slides.first()
        val firstThumb = if (!firstSlide.isVideo || firstSlide.previewUrl != firstSlide.downloadUrl) {
            downloadPreviewFile(ctx, firstSlide.previewUrl, "ig_${code}_0.jpg")
        } else null
        firstSlide.localPreviewPath = firstThumb

        if (slides.size == 1 && firstSlide.isVideo && firstSlide.downloadUrl.startsWith("http")) {
            val vidUrl = firstSlide.downloadUrl
            return InspectedMedia(
                url = url,
                title = title,
                uploader = author,
                hostLabel = "instagram.com",
                durationSec = 0L,
                thumbnailUrl = firstSlide.previewUrl,
                localThumbPath = firstThumb,
                hasSubtitles = false,
                isPlaylist = false,
                videoOptions = listOf(
                    VideoQualityOption(
                        height = 1080,
                        label = "Best",
                        subLabel = "Original",
                        sizeBytes = 0L,
                        formatSelector = "",
                        sortSpec = "res,ext:mp4:m4a",
                        directDownloadUrl = vidUrl,
                        directVideoMime = "video/mp4",
                        directUserAgent = DESKTOP_UA
                    )
                ),
                audioOptions = listOf(
                    AudioQualityOption(
                        id = "mp3",
                        label = "MP3 · HQ",
                        audioFormat = "mp3",
                        sizeBytes = 0L,
                        directAudioUrl = vidUrl,
                        directAudioMime = "video/mp4",
                        directUserAgent = DESKTOP_UA
                    ),
                    AudioQualityOption(
                        id = "m4a",
                        label = "M4A · AAC",
                        audioFormat = "m4a",
                        sizeBytes = 0L,
                        directAudioUrl = vidUrl,
                        directAudioMime = "video/mp4",
                        directUserAgent = DESKTOP_UA
                    )
                )
            )
        }

        return InspectedMedia(
            url = url,
            title = title,
            uploader = author,
            hostLabel = "instagram.com",
            durationSec = 0L,
            thumbnailUrl = firstSlide.previewUrl,
            localThumbPath = firstThumb,
            hasSubtitles = false,
            isPlaylist = false,
            videoOptions = emptyList(),
            audioOptions = emptyList(),
            carouselSlides = slides
        )
    }

    private fun extractEmbeddedJsonObject(html: String, key: String): String? {
        val escapedMarker = "\\\"$key\\\":"
        val plainMarker = "\"$key\":"
        val escapedIdx = html.indexOf(escapedMarker)
        if (escapedIdx >= 0) {
            val start = html.indexOf('{', escapedIdx + escapedMarker.length)
            if (start < 0) return null
            val raw = scanBalancedObject(html, start, isJsEscaped = true) ?: return null
            return unescapeJsEmbeddedJson(raw)
        }
        val plainIdx = html.indexOf(plainMarker)
        if (plainIdx >= 0) {
            val start = html.indexOf('{', plainIdx + plainMarker.length)
            if (start < 0) return null
            return scanBalancedObject(html, start, isJsEscaped = false)
        }
        return null
    }

    private fun scanBalancedObject(text: String, startIndex: Int, isJsEscaped: Boolean): String? {
        var depth = 0
        var inString = false
        var i = startIndex
        val len = text.length
        while (i < len) {
            val ch = text[i]
            if (isJsEscaped) {
                if (ch == '\\' && i + 1 < len && text[i + 1] == '"') {
                    var bs = 0
                    var k = i - 1
                    while (k >= startIndex && text[k] == '\\') {
                        bs++
                        k--
                    }
                    if (bs % 2 == 0) inString = !inString
                    i += 2
                    continue
                }
            } else {
                if (ch == '\\' && inString) {
                    i += 2
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    i++
                    continue
                }
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) return text.substring(startIndex, i + 1)
                }
            }
            i++
        }
        return null
    }

    private fun unescapeJsEmbeddedJson(raw: String): String {
        return try {
            JSONObject("{\"v\":\"$raw\"}").getString("v")
        } catch (_: Throwable) {
            raw.replace("\\\"", "\"")
                .replace("\\\\/", "/")
                .replace("\\/", "/")
                .replace("\\\\", "\\")
        }
    }

    private fun tryFetchRedditPhotos(ctx: Context, url: String): InspectedMedia? {
        val resolved = if (url.contains("redd.it/", ignoreCase = true)) {
            resolveRedirectUrl(url, REDDIT_UA) ?: url
        } else url
        val base = resolved.substringBefore('?').trimEnd('/')
            .replace("://www.reddit.com", "://old.reddit.com", ignoreCase = true)
            .replace("://m.reddit.com", "://old.reddit.com", ignoreCase = true)
            .replace("://reddit.com", "://old.reddit.com", ignoreCase = true)
        if (!base.contains("/comments/")) return null
        val jsonStr = fetchUrlText("$base.json?raw_json=1", userAgent = REDDIT_UA) ?: return null
        return try {
            val arr = JSONArray(jsonStr)
            val post = arr.optJSONObject(0)?.optJSONObject("data")
                ?.optJSONArray("children")?.optJSONObject(0)?.optJSONObject("data") ?: return null
            if (post.optBoolean("is_video", false)) return null

            val slides = ArrayList<CarouselSlide>()
            val mediaMeta = post.optJSONObject("media_metadata")
            val galleryItems = post.optJSONObject("gallery_data")?.optJSONArray("items")
            if (mediaMeta != null && galleryItems != null && galleryItems.length() > 0) {
                for (i in 0 until galleryItems.length()) {
                    val mediaId = galleryItems.optJSONObject(i)?.optString("media_id").orEmpty()
                    val m = mediaMeta.optJSONObject(mediaId) ?: continue
                    val imgUrl = unescapeHtmlEntities(m.optJSONObject("s")?.optString("u").orEmpty().trim())
                    if (imgUrl.startsWith("http")) {
                        val previewUrl = pickRedditPreviewUrl(m, imgUrl)
                        slides.add(CarouselSlide(slides.size, isVideo = false, previewUrl = previewUrl, downloadUrl = imgUrl))
                    }
                }
            } else {
                val direct = post.optString("url_overridden_by_dest").trim()
                val lower = direct.lowercase()
                if (direct.startsWith("http") &&
                    (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") || lower.contains("i.redd.it"))
                ) {
                    slides.add(CarouselSlide(0, isVideo = false, previewUrl = direct, downloadUrl = direct))
                }
            }
            if (slides.isEmpty()) return null

            val title = post.optString("title").trim().ifBlank { "Reddit Photo" }.take(80)
            val author = post.optString("subreddit_name_prefixed").trim().ifBlank { post.optString("author").trim() }
            val firstThumb = downloadPreviewFile(ctx, slides.first().previewUrl, "rd_${url.hashCode()}_0.jpg")
            slides.first().localPreviewPath = firstThumb

            InspectedMedia(
                url = url,
                title = title,
                uploader = author,
                hostLabel = "reddit.com",
                durationSec = 0L,
                thumbnailUrl = slides.first().previewUrl,
                localThumbPath = firstThumb,
                hasSubtitles = false,
                isPlaylist = false,
                videoOptions = emptyList(),
                audioOptions = emptyList(),
                carouselSlides = slides
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun pickRedditPreviewUrl(mediaNode: JSONObject, fallbackUrl: String): String {
        val previews = mediaNode.optJSONArray("p") ?: return fallbackUrl
        var bestMidUrl: String? = null
        var bestMidWidth = -1
        var bestLargeUrl: String? = null
        var bestLargeWidth = Int.MAX_VALUE
        var bestSmallUrl: String? = null
        var bestSmallWidth = -1
        for (i in 0 until previews.length()) {
            val p = previews.optJSONObject(i) ?: continue
            val u = unescapeHtmlEntities(p.optString("u").trim())
            if (!u.startsWith("http")) continue
            val w = p.optInt("x", 0)
            when {
                w in 640..1080 -> if (w > bestMidWidth) {
                    bestMidWidth = w
                    bestMidUrl = u
                }
                w > 1080 -> if (w < bestLargeWidth) {
                    bestLargeWidth = w
                    bestLargeUrl = u
                }
                w >= 320 -> if (w > bestSmallWidth) {
                    bestSmallWidth = w
                    bestSmallUrl = u
                }
            }
        }
        return bestMidUrl ?: bestLargeUrl ?: bestSmallUrl ?: fallbackUrl
    }

    private fun tryFetchPinterestPhoto(ctx: Context, url: String): InspectedMedia? {
        val html = fetchUrlText(url) ?: return null
        val ogImg = extractMetaProperty(html, "og:image")?.trim()
            ?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return null
        val highRes = ogImg.replace(Regex("""/\d+x/"""), "/originals/")
        val ogTitle = extractMetaProperty(html, "og:title")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(72)
            ?: "Pinterest Pin"
        val thumb = downloadPreviewFile(ctx, ogImg, "pin_${url.hashCode()}.jpg")
        val slide = CarouselSlide(0, isVideo = false, previewUrl = ogImg, downloadUrl = highRes, localPreviewPath = thumb)
        return InspectedMedia(
            url = url,
            title = ogTitle,
            uploader = "",
            hostLabel = "pinterest.com",
            durationSec = 0L,
            thumbnailUrl = ogImg,
            localThumbPath = thumb,
            hasSubtitles = false,
            isPlaylist = false,
            videoOptions = emptyList(),
            audioOptions = emptyList(),
            carouselSlides = listOf(slide)
        )
    }

    private val META_TAG_REGEX = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val META_PROP_REGEX = Regex("""(?:^|\s)property\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val META_CONTENT_REGEX = Regex("""(?:^|\s)content\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val HTML_ENTITY_REGEX = Regex("""&(#(?:[xX][0-9a-fA-F]+|[0-9]+)|amp|quot|apos|lt|gt);""")

    private fun extractMetaProperty(html: String, propertyName: String): String? {
        for (match in META_TAG_REGEX.findAll(html)) {
            val tag = match.value
            val propMatch = META_PROP_REGEX.find(tag) ?: continue
            val propVal = (propMatch.groups[1]?.value ?: propMatch.groups[2]?.value).orEmpty().trim()
            if (!propVal.equals(propertyName, ignoreCase = true)) continue
            val contentMatch = META_CONTENT_REGEX.find(tag) ?: continue
            val raw = contentMatch.groups[1]?.value ?: contentMatch.groups[2]?.value ?: continue
            if (raw.isNotEmpty()) return unescapeHtmlEntities(raw)
        }
        return null
    }

    private fun unescapeHtmlEntities(input: String): String {
        if ('&' !in input) return input
        return HTML_ENTITY_REGEX.replace(input) { m ->
            val entity = m.groupValues[1]
            when {
                entity.equals("amp", ignoreCase = true) -> "&"
                entity.equals("quot", ignoreCase = true) -> "\""
                entity.equals("apos", ignoreCase = true) -> "'"
                entity.equals("lt", ignoreCase = true) -> "<"
                entity.equals("gt", ignoreCase = true) -> ">"
                entity.startsWith("#x", ignoreCase = true) -> {
                    val cp = entity.substring(2).toIntOrNull(16)
                    if (cp != null && cp > 0 && Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                        String(Character.toChars(cp))
                    } else m.value
                }
                entity.startsWith("#") -> {
                    val cp = entity.substring(1).toIntOrNull(10)
                    if (cp != null && cp > 0 && Character.isValidCodePoint(cp) && cp !in 0xD800..0xDFFF) {
                        String(Character.toChars(cp))
                    } else m.value
                }
                else -> m.value
            }
        }
    }

    // =========================================================================
    // 5. HTTP / COOKIE / HELPER UTILITIES
    // =========================================================================

    private fun makeLoginPrompt(
        url: String,
        title: String,
        host: String,
        site: CookieStore.Site,
        reason: String
    ) = InspectedMedia(
        url = url,
        title = title,
        uploader = "",
        hostLabel = host,
        durationSec = 0L,
        thumbnailUrl = null,
        localThumbPath = null,
        hasSubtitles = false,
        isPlaylist = false,
        videoOptions = emptyList(),
        audioOptions = emptyList(),
        requiresLoginSite = site,
        loginReason = reason
    )

    private fun loadNetscapeCookiesIntoMap(file: File?, out: MutableMap<String, String>) {
        if (file == null || !file.exists()) return
        try {
            file.readLines().forEach { line ->
                if (line.isBlank() || line.startsWith("#")) return@forEach
                val parts = line.split('\t')
                if (parts.size >= 7) {
                    val name = parts[5].trim()
                    val value = parts[6].trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun httpRequest(
        urlStr: String,
        method: String,
        body: String? = null,
        cookies: MutableMap<String, String>,
        headers: Map<String, String>
    ): String? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 9000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_UA)
                if (cookies.isNotEmpty()) {
                    setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                }
            }
            try {
                if (body != null) {
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                // Capture Set-Cookie headers into cookie map for subsequent requests
                conn.headerFields?.forEach { (k, vals) ->
                    if (k != null && k.equals("Set-Cookie", ignoreCase = true)) {
                        vals?.forEach { sc ->
                            val pair = sc.substringBefore(';').trim()
                            val eq = pair.indexOf('=')
                            if (eq > 0) {
                                val cn = pair.substring(0, eq).trim()
                                val rawVal = pair.substring(eq + 1).trim()
                                val cv = if (rawVal.length >= 2 && rawVal.startsWith('"') && rawVal.endsWith('"')) {
                                    rawVal.substring(1, rawVal.length - 1).trim()
                                } else {
                                    rawVal
                                }
                                if (cn.isNotEmpty() && cv.isNotEmpty() && !cv.equals("deleted", ignoreCase = true)) {
                                    cookies[cn] = cv
                                }
                            }
                        }
                    }
                }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    null
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveRedirectUrl(urlStr: String, userAgent: String = DESKTOP_UA): String? {
        return try {
            var current = urlStr
            repeat(5) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgent)
                }
                try {
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location") ?: return current
                        current = if (loc.startsWith("http")) loc else URL(URL(current), loc).toString()
                    } else {
                        return current
                    }
                } finally {
                    conn.disconnect()
                }
            }
            current
        } catch (_: Throwable) {
            null
        }
    }

    private fun prefetchCarouselThumbs(
        ctx: Context,
        token: String,
        slides: List<CarouselSlide>,
        onReady: (Int, String) -> Unit
    ) {
        slides.forEach { slide ->
            if (slide.localPreviewPath != null) return@forEach
            thumbPool.execute {
                if (activeInspectToken.get() != token) return@execute
                val fileName = "slide_${slide.previewUrl.hashCode()}_${slide.index}.jpg"
                val path = downloadPreviewFile(ctx, slide.previewUrl, fileName) ?: return@execute
                slide.localPreviewPath = path
                mainHandler.post {
                    if (activeInspectToken.get() == token) {
                        onReady(slide.index, path)
                    }
                }
            }
        }
    }

    private fun fetchUrlText(
        urlStr: String,
        extraHeaders: Map<String, String> = emptyMap(),
        userAgent: String = DESKTOP_UA
    ): String? {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 9000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", userAgent)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanupPreviewsIfDue(dir: File) {
        val now = System.currentTimeMillis()
        val prev = lastPreviewCleanupMs.get()
        if (now - prev < PREVIEW_CLEANUP_INTERVAL_MS) return
        if (!lastPreviewCleanupMs.compareAndSet(prev, now)) return
        try {
            val files = dir.listFiles()?.filter { it.isFile } ?: return
            val cutoff = now - PREVIEW_TTL_MS
            val kept = ArrayList<File>(files.size)
            for (f in files) {
                if (f.lastModified() < cutoff) {
                    f.delete()
                } else {
                    kept.add(f)
                }
            }
            if (kept.size > PREVIEW_MAX_FILES) {
                kept.sortBy { it.lastModified() }
                val toRemove = kept.size - PREVIEW_MAX_FILES
                for (i in 0 until toRemove) {
                    kept[i].delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun downloadPreviewFile(ctx: Context, urlStr: String, fileName: String): String? {
        return try {
            val dir = File(ctx.cacheDir, "previews").apply { mkdirs() }
            cleanupPreviewsIfDue(dir)
            val dest = File(dir, fileName)
            if (dest.exists() && dest.length() > 1024L) return dest.absolutePath
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_UA)
            }
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.use { input ->
                        FileOutputStream(dest).use { out -> input.copyTo(out) }
                    }
                    if (dest.exists() && dest.length() > 0L) dest.absolutePath else null
                } else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun bucketResolution(res: Int): Int = when {
        res >= 2000 -> 2160
        res >= 1350 -> 1440
        res >= 980 -> 1080
        res >= 680 -> 720
        res >= 440 -> 480
        res >= 320 -> 360
        else -> 240
    }

    private fun Double.roundToIntSafe(): Int = if (this.isNaN() || this.isInfinite()) 0 else this.toInt()

    private fun postSuccess(token: String, media: InspectedMedia, onSuccess: (InspectedMedia) -> Unit) {
        mainHandler.post {
            if (activeInspectToken.get() == token) onSuccess(media)
        }
    }

    private fun postError(token: String, msg: String, onError: (String) -> Unit) {
        mainHandler.post {
            if (activeInspectToken.get() == token) onError(msg)
        }
    }

    private fun friendlyInspectError(raw: String?): String {
        if (raw.isNullOrBlank()) return "Could not fetch media info"
        val lower = raw.lowercase()
        return when {
            "unsupported url" in lower -> "Unsupported link"
            "not a bot" in lower -> "YouTube check — tap Ready to update yt-dlp"
            "rate-limit" in lower || "rate limit" in lower -> "Rate-limited — connect account in Drawer or retry"
            "login required" in lower || "cookies" in lower || "not available to everyone" in lower || "isn't available to everyone" in lower ->
                "Sign-in required — connect account in Drawer"
            "private" in lower -> "Private or login-only content"
            "drm" in lower -> "DRM-protected media is not supported"
            "unable to resolve" in lower || "timed out" in lower -> "Network error — check connection"
            else -> raw.lines()
                .lastOrNull { it.contains("ERROR:", ignoreCase = true) }
                ?.substringAfter("ERROR:", "")
                ?.trim()
                ?.take(120)
                ?.ifBlank { "Could not fetch link" }
                ?: "Could not fetch link"
        }
    }
}
