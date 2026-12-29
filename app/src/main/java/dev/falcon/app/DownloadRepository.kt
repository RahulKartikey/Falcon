package dev.falcon.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

enum class EngineStatus {
    INITIALIZING,
    READY,
    UPDATE_AVAILABLE,
    UPDATING,
    ERROR
}

data class EngineState(
    val status: EngineStatus = EngineStatus.INITIALIZING,
    val version: String? = null,
    val latestVersion: String? = null,
    val errorDetail: String? = null
)

enum class DownloadPhase {
    IDLE,
    PREPARING,
    DOWNLOADING,
    PAUSED,
    PROCESSING,
    SAVING
}

data class ActiveDownload(
    val jobId: String,
    val partialKey: String,
    val url: String,
    val title: String,
    val kind: MediaKind,
    val formatLabel: String,
    val phase: DownloadPhase,
    val progress: Float = -1f,
    val speedText: String = "",
    val etaText: String = "",
    val statusNote: String = "",
    val thumbnailPath: String? = null,
    val queuedTitles: List<String> = emptyList(),
    val canPause: Boolean = true,
    val batchIndex: Int = 0,
    val batchTotal: Int = 0
)

object DownloadRepository {

    interface Listener {
        fun onEngineChanged(state: EngineState) {}
        fun onActiveChanged(active: ActiveDownload?) {}
        fun onRecentsChanged(items: List<RecentDownload>) {}
        fun onMessage(message: String) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    var engineState: EngineState = EngineState()
        private set

    @Volatile
    var activeDownload: ActiveDownload? = null
        private set

    @Volatile
    var recentDownloads: List<RecentDownload> = emptyList()
        private set

    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = Prefs(context)
            recentDownloads = prefs.loadRecentDownloads()
            // Restore paused job if user closed the app while paused (or after network drop)
            if (activeDownload == null) {
                prefs.loadPausedJob()?.let { paused ->
                    activeDownload = ActiveDownload(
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
                }
            }
            loaded = true
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun updateEngine(state: EngineState) {
        engineState = state
        postMain {
            listeners.forEach { it.onEngineChanged(state) }
        }
    }

    fun updateActive(active: ActiveDownload?) {
        activeDownload = active
        postMain {
            listeners.forEach { it.onActiveChanged(active) }
        }
    }

    fun addRecent(context: Context, item: RecentDownload) {
        ensureLoaded(context)
        val updated = synchronized(this) {
            val next = ArrayList<RecentDownload>(recentDownloads.size + 1)
            next.add(item)
            recentDownloads.filterTo(next) { it.id != item.id }
            val trimmed = next.take(40)
            recentDownloads = trimmed
            Prefs(context).saveRecentDownloads(trimmed)
            trimmed
        }
        postMain {
            listeners.forEach { it.onRecentsChanged(updated) }
        }
    }

    fun removeRecent(context: Context, id: String) {
        ensureLoaded(context)
        val updated = synchronized(this) {
            val next = recentDownloads.filter { it.id != id }
            recentDownloads = next
            Prefs(context).saveRecentDownloads(next)
            next
        }
        postMain {
            listeners.forEach { it.onRecentsChanged(updated) }
        }
    }

    fun removeRecents(context: Context, ids: Set<String>) {
        if (ids.isEmpty()) return
        ensureLoaded(context)
        val updated = synchronized(this) {
            val next = recentDownloads.filterNot { it.id in ids }
            recentDownloads = next
            Prefs(context).saveRecentDownloads(next)
            next
        }
        postMain {
            listeners.forEach { it.onRecentsChanged(updated) }
        }
    }

    fun emitMessage(message: String) {
        postMain {
            listeners.forEach { it.onMessage(message) }
        }
    }

    private fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
