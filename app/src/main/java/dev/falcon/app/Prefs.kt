package dev.falcon.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

enum class MediaKind(val id: Int) {
    VIDEO(0),
    AUDIO(1),
    PHOTO(2);

    companion object {
        fun fromId(id: Int): MediaKind = entries.firstOrNull { it.id == id } ?: VIDEO
    }
}

data class RecentDownload(
    val id: String,
    val title: String,
    val sourceUrl: String,
    val mediaUri: String,
    val filePath: String,
    val mimeType: String,
    val kind: MediaKind,
    val fileSizeBytes: Long,
    val thumbnailPath: String?,
    val timestampMs: Long
)

data class PausedDownloadRecord(
    val jobId: String,
    val partialKey: String,
    val url: String,
    val title: String,
    val kind: MediaKind,
    val formatSelector: String,
    val sortSpec: String,
    val audioFormat: String,
    val formatLabel: String,
    val trimStart: String,
    val trimEnd: String,
    val includeSubtitles: Boolean,
    val downloadPlaylist: Boolean,
    val progress: Float,
    val reason: String,
    val thumbnailPath: String?,
    val infoJsonPath: String? = null,
    val directVideoUrl: String? = null,
    val directAudioUrl: String? = null,
    val directVideoMime: String = "",
    val directAudioMime: String = "",
    val directUserAgent: String = "",
    val directVideoBytes: Long = 0L,
    val directAudioBytes: Long = 0L,
    val uploader: String = "",
    val batchId: String = "",
    val batchIndex: Int = 0,
    val batchTotal: Int = 0,
    val batchSucceeded: Int = 0,
    val batchFailed: Int = 0,
    val pendingBatchJson: String = ""
)

class Prefs(context: Context) {

    enum class SharePreset(val id: Int, val label: String) {
        BEST_VIDEO(0, "Best"),
        VIDEO_1080(1, "1080p"),
        VIDEO_720(2, "720p"),
        AUDIO_MP3(3, "Audio");

        companion object {
            fun fromId(id: Int): SharePreset = entries.firstOrNull { it.id == id } ?: BEST_VIDEO
        }
    }

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("falcon_prefs", Context.MODE_PRIVATE)

    var autoDownloadOnShare: Boolean
        get() = sp.getBoolean(KEY_AUTO_SHARE, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_SHARE, value).apply()

    var sharePreset: SharePreset
        get() = SharePreset.fromId(sp.getInt(KEY_SHARE_PRESET, SharePreset.BEST_VIDEO.id))
        set(value) = sp.edit().putInt(KEY_SHARE_PRESET, value.id).apply()

    var skipSponsors: Boolean
        get() = sp.getBoolean(KEY_SKIP_SPONSORS, false)
        set(value) = sp.edit().putBoolean(KEY_SKIP_SPONSORS, value).apply()

    var embedAudioCover: Boolean
        get() = sp.getBoolean(KEY_EMBED_COVER, true)
        set(value) = sp.edit().putBoolean(KEY_EMBED_COVER, value).apply()

    var notifPermissionAsked: Boolean
        get() = sp.getBoolean(KEY_NOTIF_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_NOTIF_ASKED, value).apply()

    var lastDismissedClipboardUrl: String?
        get() = sp.getString(KEY_DISMISSED_CLIP, null)
        set(value) = sp.edit().putString(KEY_DISMISSED_CLIP, value).apply()

    fun savePausedJob(record: PausedDownloadRecord?) {
        if (record == null) {
            sp.edit().remove(KEY_PAUSED_JOB).apply()
            return
        }
        val o = JSONObject().apply {
            put("jobId", record.jobId)
            put("partialKey", record.partialKey)
            put("url", record.url)
            put("title", record.title)
            put("kind", record.kind.id)
            put("formatSelector", record.formatSelector)
            put("sortSpec", record.sortSpec)
            put("audioFormat", record.audioFormat)
            put("formatLabel", record.formatLabel)
            put("trimStart", record.trimStart)
            put("trimEnd", record.trimEnd)
            put("includeSubtitles", record.includeSubtitles)
            put("downloadPlaylist", record.downloadPlaylist)
            put("progress", record.progress.toDouble())
            put("reason", record.reason)
            put("thumbnailPath", record.thumbnailPath ?: "")
            put("infoJsonPath", record.infoJsonPath ?: "")
            put("directVideoUrl", record.directVideoUrl ?: "")
            put("directAudioUrl", record.directAudioUrl ?: "")
            put("directVideoMime", record.directVideoMime)
            put("directAudioMime", record.directAudioMime)
            put("directUserAgent", record.directUserAgent)
            put("directVideoBytes", record.directVideoBytes)
            put("directAudioBytes", record.directAudioBytes)
            put("uploader", record.uploader)
            put("batchId", record.batchId)
            put("batchIndex", record.batchIndex)
            put("batchTotal", record.batchTotal)
            put("batchSucceeded", record.batchSucceeded)
            put("batchFailed", record.batchFailed)
            put("pendingBatchJson", record.pendingBatchJson)
        }
        sp.edit().putString(KEY_PAUSED_JOB, o.toString()).apply()
    }

    fun loadPausedJob(): PausedDownloadRecord? {
        val raw = sp.getString(KEY_PAUSED_JOB, null) ?: return null
        return try {
            val o = JSONObject(raw)
            val url = o.optString("url")
            if (url.isBlank()) return null
            PausedDownloadRecord(
                jobId = o.optString("jobId"),
                partialKey = o.optString("partialKey"),
                url = url,
                title = o.optString("title", "Media"),
                kind = MediaKind.fromId(o.optInt("kind", 0)),
                formatSelector = o.optString("formatSelector"),
                sortSpec = o.optString("sortSpec"),
                audioFormat = o.optString("audioFormat"),
                formatLabel = o.optString("formatLabel"),
                trimStart = o.optString("trimStart"),
                trimEnd = o.optString("trimEnd"),
                includeSubtitles = o.optBoolean("includeSubtitles", false),
                downloadPlaylist = o.optBoolean("downloadPlaylist", false),
                progress = o.optDouble("progress", 0.0).toFloat(),
                reason = o.optString("reason", "Paused"),
                thumbnailPath = o.optString("thumbnailPath", "").takeIf { it.isNotBlank() },
                infoJsonPath = o.optString("infoJsonPath", "").takeIf { it.isNotBlank() },
                directVideoUrl = o.optString("directVideoUrl", "").takeIf { it.isNotBlank() },
                directAudioUrl = o.optString("directAudioUrl", "").takeIf { it.isNotBlank() },
                directVideoMime = o.optString("directVideoMime", ""),
                directAudioMime = o.optString("directAudioMime", ""),
                directUserAgent = o.optString("directUserAgent", ""),
                directVideoBytes = o.optLong("directVideoBytes", 0L),
                directAudioBytes = o.optLong("directAudioBytes", 0L),
                uploader = o.optString("uploader", ""),
                batchId = o.optString("batchId", ""),
                batchIndex = o.optInt("batchIndex", 0),
                batchTotal = o.optInt("batchTotal", 0),
                batchSucceeded = o.optInt("batchSucceeded", 0),
                batchFailed = o.optInt("batchFailed", 0),
                pendingBatchJson = o.optString("pendingBatchJson", "")
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun loadRecentDownloads(): List<RecentDownload> {
        val raw = sp.getString(KEY_RECENTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<RecentDownload>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val mediaUri = obj.optString("mediaUri")
                if (id.isBlank() || mediaUri.isBlank()) continue
                list.add(
                    RecentDownload(
                        id = id,
                        title = obj.optString("title", "Media"),
                        sourceUrl = obj.optString("sourceUrl", ""),
                        mediaUri = mediaUri,
                        filePath = obj.optString("filePath", ""),
                        mimeType = obj.optString("mimeType", "video/mp4"),
                        kind = MediaKind.fromId(obj.optInt("kind", 0)),
                        fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                        thumbnailPath = obj.optString("thumbnailPath", "").takeIf { it.isNotBlank() },
                        timestampMs = obj.optLong("timestampMs", 0L)
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveRecentDownloads(items: List<RecentDownload>) {
        val arr = JSONArray()
        items.take(MAX_RECENTS).forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("sourceUrl", item.sourceUrl)
                    put("mediaUri", item.mediaUri)
                    put("filePath", item.filePath)
                    put("mimeType", item.mimeType)
                    put("kind", item.kind.id)
                    put("fileSizeBytes", item.fileSizeBytes)
                    put("thumbnailPath", item.thumbnailPath ?: "")
                    put("timestampMs", item.timestampMs)
                }
            )
        }
        sp.edit().putString(KEY_RECENTS, arr.toString()).apply()
    }

    companion object {
        private const val MAX_RECENTS = 40
        private const val KEY_AUTO_SHARE = "auto_download_share"
        private const val KEY_SHARE_PRESET = "share_preset"
        private const val KEY_SKIP_SPONSORS = "skip_sponsors"
        private const val KEY_EMBED_COVER = "embed_cover"
        private const val KEY_NOTIF_ASKED = "notif_asked"
        private const val KEY_DISMISSED_CLIP = "dismissed_clip"
        private const val KEY_PAUSED_JOB = "paused_job_v1"
        private const val KEY_RECENTS = "recent_downloads_v2"

        fun parsePendingBatchTitles(raw: String): List<String> {
            if (raw.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("u")
                    if (!u.startsWith("http")) continue
                    val t = o.optString("t", "").ifBlank { UrlExtractor.hostLabel(u) }
                    out.add(t)
                }
                out
            } catch (_: Throwable) {
                emptyList()
            }
        }
    }
}
