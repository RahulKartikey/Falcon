package dev.falcon.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * High-speed native Kotlin multi-connection Turbo Downloader & hardware/FFmpeg muxer (Falcon v1.0.0):
 * - 8 parallel HTTP/TLS keep-alive workers with dynamic work-stealing 1.5 MB chunks (IDM-style!)
 *   saturating full Wi-Fi/5G bandwidth even when ISPs/CDNs cap single-connection throughput
 * - Independent RandomAccessFile handles per worker -> zero RAM bloat (only ~512 KB buffer total)
 *   even on multi-GB 4K videos
 * - True chunk-level Pause & Resume via lightweight `.chunks` sidecar bitmap
 * - Instant zero-process Android MediaMuxer for H.264 MP4 + AAC M4A (< 0.3s)
 * - Direct bundled native ARM64 `libffmpeg.so` invocation (ZERO Python / ZERO QuickJS!) for
 *   4K/2K VP9/AV1 muxing and MP3/M4A conversion + ID3 cover art embedding
 */
object DirectMediaEngine {

    private const val TAG = "Falcon"
    private const val PARALLEL_WORKERS = 8
    private const val PARALLEL_CHUNK_SIZE = 1536L * 1024L // 1.5 MB dynamic work-stealing chunks
    private const val MIN_PARALLEL_BYTES = 1536L * 1024L  // >= 1.5 MB triggers parallel turbo mode
    private const val SINGLE_CHUNK_SIZE = 2L * 1024L * 1024L
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_CHUNK_RETRIES = 3

    init {
        // Keep all 8 parallel TLS connections to YouTube/X/Instagram CDNs warm across chunks!
        try {
            System.setProperty("http.keepAlive", "true")
            System.setProperty("http.maxConnections", "16")
        } catch (_: Throwable) {
        }
    }

    class HttpStatusException(val code: Int, msg: String) : IOException(msg)
    class StoppedException(val signal: String) : InterruptedException(signal)

    private val CONTENT_RANGE_TOTAL_REGEX = Regex("""bytes\s+\d+-\d+/(\d+)""", RegexOption.IGNORE_CASE)
    private val activeConnections = CopyOnWriteArraySet<HttpURLConnection>()
    private val abortExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "fl-net-abort").apply { isDaemon = true }
    }

    /**
     * Registers an external HTTP connection (e.g. direct photo/slide downloads) so Pause/Cancel
     * immediately disconnects it off the main thread.
     */
    fun trackConnection(conn: HttpURLConnection) {
        activeConnections.add(conn)
    }

    /**
     * Unregisters a previously tracked HTTP connection when it completes or fails.
     */
    fun untrackConnection(conn: HttpURLConnection) {
        activeConnections.remove(conn)
    }

    /**
     * Immediately disconnects any live chunk/probe sockets on a daemon thread so Pause/Cancel
     * never blocks the main thread (avoids NetworkOnMainThreadException) or waits 20s for readTimeout.
     */
    fun abortActiveConnections() {
        val snapshot = activeConnections.toList()
        if (snapshot.isEmpty()) return
        activeConnections.removeAll(snapshot.toSet())
        abortExecutor.execute {
            snapshot.forEach { conn ->
                try {
                    conn.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Downloads [urlStr] into [destFile] at maximum multi-connection turbo speed (up to 8 parallel
     * HTTP Range workers). Automatically falls back to fast single-stream download for small files
     * (< 1.5 MB) or servers without Range support. Fully supports instant Pause & Resume!
     */
    fun downloadChunked(
        urlStr: String,
        destFile: File,
        userAgent: String,
        expectedBytes: Long,
        stopCheck: () -> String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Long {
        destFile.parentFile?.mkdirs()
        val doneFile = File(destFile.parentFile, "${destFile.name}.done")
        val metaFile = File(destFile.parentFile, "${destFile.name}.chunks")
        val localDone = readDoneSize(doneFile)
        val localLen = if (destFile.exists()) destFile.length() else 0L

        // Fast-path: completed file verified by `.done` sentinel and expected byte length -> skip re-download!
        if (localDone != null && localDone > 0L && localLen == localDone && expectedBytes > 0L && localLen == expectedBytes) {
            onProgress(localLen, localLen)
            return localLen
        }

        val ua = userAgent.ifBlank {
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
        }

        // Quick 1-byte Range probe (~120ms) to get exact authoritative size & verify HTTP 206 support
        val probe = probeRangeSupport(urlStr, ua, stopCheck)
        val totalBytes = probe.totalBytes

        // Verify `.done` sentinel against authoritative probe size when expectedBytes was missing/estimated
        if (localDone != null && localDone > 0L && localLen == localDone && (totalBytes <= 0L || localLen == totalBytes)) {
            onProgress(localLen, localLen)
            return localLen
        }
        doneFile.delete()

        if (probe.supportsRange && totalBytes >= MIN_PARALLEL_BYTES) {
            return downloadTurboParallel(urlStr, destFile, doneFile, metaFile, ua, totalBytes, stopCheck, onProgress)
        }

        // Safe fallback wipe: never let single-stream keep or append to sparse pre-allocated parallel bytes
        if (!probe.supportsRange || metaFile.exists()) {
            metaFile.delete()
            destFile.delete()
        }
        return downloadSingleStream(urlStr, destFile, doneFile, ua, maxOf(totalBytes, expectedBytes), stopCheck, onProgress)
    }

    private fun readDoneSize(doneFile: File): Long? = try {
        if (!doneFile.exists()) null else doneFile.readText(Charsets.UTF_8).trim().toLongOrNull()
    } catch (_: Throwable) {
        null
    }

    private fun writeDoneSize(doneFile: File, size: Long) {
        try {
            doneFile.writeText(size.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private data class ProbeResult(val supportsRange: Boolean, val totalBytes: Long)

    private fun probeRangeSupport(
        urlStr: String,
        ua: String,
        stopCheck: () -> String?
    ): ProbeResult {
        stopCheck()?.let { throw StoppedException(it) }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", ua)
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=0-0")
        }
        activeConnections.add(conn)
        return try {
            val code = conn.responseCode
            if (code == 403 || code == 410 || code == 404 || code == 401) {
                throw HttpStatusException(code, "HTTP $code")
            }
            if (code == 206) {
                // Drain 1 byte so HTTP keep-alive socket returns cleanly to the pool!
                try { conn.inputStream.use { it.read() } } catch (_: Throwable) {}
                val cr = conn.getHeaderField("Content-Range")
                val total = cr?.let {
                    CONTENT_RANGE_TOTAL_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
                } ?: 0L
                ProbeResult(supportsRange = total > 0L, totalBytes = total)
            } else if (code == 200) {
                val len = conn.contentLengthLong.coerceAtLeast(0L)
                ProbeResult(supportsRange = false, totalBytes = len)
            } else {
                ProbeResult(supportsRange = false, totalBytes = 0L)
            }
        } catch (ioe: IOException) {
            stopCheck()?.let { throw StoppedException(it) }
            throw ioe
        } finally {
            activeConnections.remove(conn)
            conn.disconnect()
        }
    }

    private fun downloadTurboParallel(
        urlStr: String,
        destFile: File,
        doneFile: File,
        metaFile: File,
        ua: String,
        totalBytes: Long,
        stopCheck: () -> String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Long {
        val chunkCount = ((totalBytes + PARALLEL_CHUNK_SIZE - 1L) / PARALLEL_CHUNK_SIZE).toInt()

        // Restore completed chunks if resuming a paused download of the exact same file size
        val completedChunks = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
        if (destFile.exists() && destFile.length() == totalBytes && metaFile.exists()) {
            loadCompletedChunks(metaFile, totalBytes, chunkCount, completedChunks)
        } else {
            metaFile.delete()
            // Pre-allocate exact sparse/contiguous file size once
            RandomAccessFile(destFile, "rw").use { raf ->
                raf.setLength(totalBytes)
            }
        }

        val pendingQueue = ConcurrentLinkedQueue<Int>()
        var alreadyDoneBytes = 0L
        for (idx in 0 until chunkCount) {
            if (completedChunks.contains(idx)) {
                alreadyDoneBytes += chunkLength(idx, totalBytes)
            } else {
                pendingQueue.offer(idx)
            }
        }

        if (pendingQueue.isEmpty()) {
            metaFile.delete()
            writeDoneSize(doneFile, totalBytes)
            onProgress(totalBytes, totalBytes)
            return totalBytes
        }

        val totalDownloaded = AtomicLong(alreadyDoneBytes)
        onProgress(alreadyDoneBytes, totalBytes)

        val workerCount = minOf(PARALLEL_WORKERS, pendingQueue.size)
        val firstError = AtomicReference<Throwable?>(null)
        val metaLock = Any()
        val pool = Executors.newFixedThreadPool(workerCount) { r ->
            Thread(r, "fl-turbo").apply { isDaemon = true }
        }
        val latch = CountDownLatch(workerCount)

        Log.i(TAG, "Turbo parallel start: ${totalBytes / 1024} KB across $workerCount workers ($chunkCount chunks, resumed=${completedChunks.size})")

        for (w in 0 until workerCount) {
            pool.execute {
                var raf: RandomAccessFile? = null
                try {
                    raf = RandomAccessFile(destFile, "rw")
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        if (firstError.get() != null) break
                        stopCheck()?.let { throw StoppedException(it) }
                        val idx = pendingQueue.poll() ?: break

                        val start = idx.toLong() * PARALLEL_CHUNK_SIZE
                        val end = minOf(start + PARALLEL_CHUNK_SIZE - 1L, totalBytes - 1L)
                        val expectedLen = end - start + 1L

                        var attempt = 0
                        var chunkOk = false
                        var prevAttemptBytes = 0L
                        while (attempt < MAX_CHUNK_RETRIES && !chunkOk) {
                            attempt++
                            if (firstError.get() != null) break
                            stopCheck()?.let { throw StoppedException(it) }

                            // Roll back progress counter if retrying a partially-read failed chunk
                            if (prevAttemptBytes > 0L) {
                                totalDownloaded.addAndGet(-prevAttemptBytes)
                                prevAttemptBytes = 0L
                            }

                            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 10_000
                                readTimeout = 20_000
                                instanceFollowRedirects = true
                                setRequestProperty("User-Agent", ua)
                                setRequestProperty("Accept", "*/*")
                                setRequestProperty("Accept-Encoding", "identity")
                                setRequestProperty("Range", "bytes=$start-$end")
                            }
                            activeConnections.add(conn)

                            try {
                                val code = conn.responseCode
                                if (code == 403 || code == 410 || code == 404 || code == 401) {
                                    throw HttpStatusException(code, "HTTP $code")
                                }
                                if (code != 206 && !(code == 200 && chunkCount == 1)) {
                                    throw IOException("Unexpected HTTP $code on chunk $idx")
                                }

                                raf.seek(start)
                                var chunkRead = 0L
                                conn.inputStream.use { input ->
                                    while (chunkRead < expectedLen) {
                                        if (firstError.get() != null) return@use
                                        stopCheck()?.let { throw StoppedException(it) }
                                        val toRead = minOf(buf.size.toLong(), expectedLen - chunkRead).toInt()
                                        val n = input.read(buf, 0, toRead)
                                        if (n <= 0) break
                                        raf.write(buf, 0, n)
                                        chunkRead += n
                                        prevAttemptBytes += n
                                        val nowDone = totalDownloaded.addAndGet(n.toLong())
                                        onProgress(nowDone.coerceAtMost(totalBytes), totalBytes)
                                    }
                                }

                                if (chunkRead < expectedLen) {
                                    throw IOException("Incomplete chunk $idx ($chunkRead / $expectedLen)")
                                }

                                completedChunks.add(idx)
                                synchronized(metaLock) {
                                    saveCompletedChunks(metaFile, totalBytes, completedChunks)
                                }
                                chunkOk = true
                            } catch (se: StoppedException) {
                                throw se
                            } catch (he: HttpStatusException) {
                                throw he
                            } catch (ioe: IOException) {
                                stopCheck()?.let { throw StoppedException(it) }
                                if (attempt >= MAX_CHUNK_RETRIES || firstError.get() != null) throw ioe
                                Log.w(TAG, "Turbo chunk $idx retry $attempt/$MAX_CHUNK_RETRIES: ${ioe.message}")
                                try {
                                    Thread.sleep(500L * attempt)
                                } catch (_: InterruptedException) {
                                    throw StoppedException(stopCheck() ?: "CANCEL")
                                }
                            } finally {
                                activeConnections.remove(conn)
                                conn.disconnect()
                            }
                        }
                    }
                } catch (t: Throwable) {
                    firstError.compareAndSet(null, t)
                } finally {
                    try { raf?.close() } catch (_: Throwable) {}
                    latch.countDown()
                }
            }
        }

        try {
            latch.await()
        } catch (_: InterruptedException) {
            pool.shutdownNow()
            throw StoppedException(stopCheck() ?: "CANCEL")
        } finally {
            pool.shutdownNow()
        }

        stopCheck()?.let { throw StoppedException(it) }
        firstError.get()?.let { err ->
            when (err) {
                is StoppedException -> throw err
                is HttpStatusException -> throw err
                is IOException -> throw err
                else -> throw IOException(err.message ?: "Turbo download failed", err)
            }
        }

        if (completedChunks.size < chunkCount) {
            throw IOException("Incomplete parallel transfer (${completedChunks.size}/$chunkCount chunks)")
        }
        metaFile.delete()
        writeDoneSize(doneFile, totalBytes)
        onProgress(totalBytes, totalBytes)
        return totalBytes
    }

    private fun chunkLength(idx: Int, totalBytes: Long): Long {
        val start = idx.toLong() * PARALLEL_CHUNK_SIZE
        val end = minOf(start + PARALLEL_CHUNK_SIZE - 1L, totalBytes - 1L)
        return (end - start + 1L).coerceAtLeast(0L)
    }

    private fun loadCompletedChunks(
        metaFile: File,
        expectedTotal: Long,
        chunkCount: Int,
        out: MutableSet<Int>
    ) {
        try {
            val lines = metaFile.readLines()
            if (lines.isEmpty()) return
            if (lines[0].trim().toLongOrNull() != expectedTotal) return
            if (lines.size >= 2 && lines[1].isNotBlank()) {
                lines[1].split(',').forEach { s ->
                    val idx = s.trim().toIntOrNull()
                    if (idx != null && idx in 0 until chunkCount) out.add(idx)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveCompletedChunks(metaFile: File, totalBytes: Long, completed: Set<Int>) {
        val tmpFile = File(metaFile.parentFile, "${metaFile.name}.tmp")
        try {
            val text = "$totalBytes\n${completed.joinToString(",")}"
            FileOutputStream(tmpFile, false).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                try {
                    out.fd.sync()
                } catch (_: Throwable) {
                }
            }
            if (!tmpFile.renameTo(metaFile)) {
                metaFile.delete()
                if (!tmpFile.renameTo(metaFile)) {
                    tmpFile.copyTo(metaFile, overwrite = true)
                    tmpFile.delete()
                }
            }
        } catch (_: Throwable) {
            try {
                tmpFile.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun downloadSingleStream(
        urlStr: String,
        destFile: File,
        doneFile: File,
        ua: String,
        expectedBytes: Long,
        stopCheck: () -> String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Long {
        var offset = if (destFile.exists()) destFile.length() else 0L
        var serverTotalBytes = 0L
        val estTotal = expectedBytes.coerceAtLeast(0L)

        var fullStreamDone = false
        while (!fullStreamDone) {
            stopCheck()?.let { throw StoppedException(it) }

            val chunkEnd = if (serverTotalBytes > 0L) {
                minOf(offset + SINGLE_CHUNK_SIZE - 1L, serverTotalBytes - 1L)
            } else {
                offset + SINGLE_CHUNK_SIZE - 1L
            }

            var attempt = 0
            var chunkSucceeded = false
            while (attempt < MAX_CHUNK_RETRIES && !chunkSucceeded) {
                attempt++
                stopCheck()?.let { throw StoppedException(it) }

                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", ua)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Range", "bytes=$offset-$chunkEnd")
                }
                activeConnections.add(conn)

                try {
                    val code = conn.responseCode
                    if (code == 416) {
                        fullStreamDone = true
                        chunkSucceeded = true
                        break
                    }
                    if (code == 403 || code == 410 || code == 404 || code == 401) {
                        throw HttpStatusException(code, "HTTP $code")
                    }
                    if (code != 206 && code != 200) {
                        throw IOException("Unexpected HTTP $code")
                    }

                    val contentLen = conn.contentLengthLong
                    val contentRange = conn.getHeaderField("Content-Range")
                    if (code == 206) {
                        val parsedTotal = contentRange?.let {
                            CONTENT_RANGE_TOTAL_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull()
                        }
                        if (parsedTotal != null && parsedTotal > 0L) {
                            serverTotalBytes = parsedTotal
                        }
                    } else if (code == 200) {
                        if (offset > 0L) offset = 0L
                        if (contentLen > 0L) serverTotalBytes = contentLen
                    }

                    val appendMode = (code == 206 && offset > 0L)
                    var chunkRead = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(destFile, appendMode).use { out ->
                            val buf = ByteArray(BUFFER_SIZE)
                            while (true) {
                                stopCheck()?.let { throw StoppedException(it) }
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                offset += n
                                chunkRead += n
                                val reportTotal = if (serverTotalBytes > 0L) {
                                    serverTotalBytes
                                } else {
                                    maxOf(estTotal, offset)
                                }
                                onProgress(offset, reportTotal)
                            }
                            out.flush()
                        }
                    }

                    if (code == 200) {
                        if (serverTotalBytes <= 0L) serverTotalBytes = offset
                        fullStreamDone = true
                    } else {
                        val reachedKnownTotal = serverTotalBytes > 0L && offset >= serverTotalBytes
                        val shortChunkEof = serverTotalBytes <= 0L && chunkRead < SINGLE_CHUNK_SIZE
                        if (reachedKnownTotal || shortChunkEof || chunkRead == 0L) {
                            fullStreamDone = true
                        }
                    }
                    chunkSucceeded = true
                } catch (se: StoppedException) {
                    throw se
                } catch (he: HttpStatusException) {
                    throw he
                } catch (ioe: IOException) {
                    stopCheck()?.let { throw StoppedException(it) }
                    if (attempt >= MAX_CHUNK_RETRIES) throw ioe
                    Log.w(TAG, "Direct chunk retry $attempt/$MAX_CHUNK_RETRIES at byte $offset: ${ioe.message}")
                    try {
                        Thread.sleep(600L * attempt)
                    } catch (_: InterruptedException) {
                        throw StoppedException(stopCheck() ?: "CANCEL")
                    }
                    offset = if (destFile.exists()) destFile.length() else 0L
                } finally {
                    activeConnections.remove(conn)
                    conn.disconnect()
                }
            }
        }

        val finalLen = destFile.length()
        if (finalLen <= 0L) throw IOException("Empty download stream")
        writeDoneSize(doneFile, finalLen)
        onProgress(finalLen, finalLen)
        return finalLen
    }

    /**
     * Merges separate video + audio streams into a single playable `.mp4` file:
     * 1. Instant Android hardware `MediaMuxer` (< 0.3s) for H.264 MP4 + AAC M4A.
     * 2. Native bundled `libffmpeg.so` (`-c copy`, ~0.5-1.5s, ZERO Python) for 4K/2K VP9/AV1 or fallback.
     */
    fun muxVideoAndAudio(
        context: Context,
        videoFile: File,
        audioFile: File,
        outFile: File,
        videoMime: String,
        audioMime: String
    ) {
        val t0 = System.currentTimeMillis()
        val isH264Mp4 = videoMime.contains("video/mp4", ignoreCase = true) &&
            videoMime.contains("avc1", ignoreCase = true)
        val isAacM4a = audioMime.contains("audio/mp4", ignoreCase = true)

        if (isH264Mp4 && isAacM4a) {
            try {
                val (videoSamples, audioSamples) = muxWithAndroidMediaMuxer(videoFile, audioFile, outFile)
                if (videoSamples > 0 && audioSamples > 0 &&
                    outFile.exists() && outFile.length() > videoFile.length() * 95L / 100L
                ) {
                    Log.i(TAG, "MediaMuxer merged in ${System.currentTimeMillis() - t0}ms (${outFile.length()} bytes, v=$videoSamples, a=$audioSamples)")
                    return
                }
                Log.w(TAG, "MediaMuxer sanity check failed (size=${outFile.length()}, vSize=${videoFile.length()}, v=$videoSamples, a=$audioSamples), falling back to native FFmpeg")
                outFile.delete()
            } catch (t: Throwable) {
                Log.w(TAG, "MediaMuxer fallback to native FFmpeg: ${t.message}")
                outFile.delete()
            }
        }

        val okCopy = runNativeFfmpeg(
            context,
            listOf(
                "-y", "-hide_banner", "-loglevel", "error",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0",
                "-c", "copy",
                "-movflags", "+faststart",
                outFile.absolutePath
            )
        )
        if (okCopy && outFile.exists() && outFile.length() > 1024L) {
            Log.i(TAG, "Native FFmpeg -c copy merged in ${System.currentTimeMillis() - t0}ms")
            return
        }

        outFile.delete()
        val okAac = runNativeFfmpeg(
            context,
            listOf(
                "-y", "-hide_banner", "-loglevel", "error",
                "-i", videoFile.absolutePath,
                "-i", audioFile.absolutePath,
                "-map", "0:v:0", "-map", "1:a:0",
                "-c:v", "copy",
                "-c:a", "aac", "-b:a", "192k",
                "-movflags", "+faststart",
                outFile.absolutePath
            )
        )
        if (!okAac || !outFile.exists() || outFile.length() <= 1024L) {
            throw IOException("Native FFmpeg merge failed")
        }
        Log.i(TAG, "Native FFmpeg AAC remux merged in ${System.currentTimeMillis() - t0}ms")
    }

    /**
     * Finalizes a direct audio download into MP3, M4A, or original format using bundled native FFmpeg
     * (ZERO Python!), optionally embedding title/artist metadata and JPEG cover art.
     */
    fun finalizeAudio(
        context: Context,
        inputFile: File,
        inputMime: String,
        outDir: File,
        safeTitle: String,
        audioFormat: String,
        title: String,
        uploader: String,
        thumbFile: File?,
        embedCover: Boolean
    ): File {
        val t0 = System.currentTimeMillis()
        val fmt = audioFormat.lowercase()
        val hasThumb = embedCover && thumbFile != null && thumbFile.exists() && thumbFile.length() > 500L

        if (fmt == "mp3") {
            val outFile = File(outDir, "$safeTitle.mp3")
            val args = ArrayList<String>().apply {
                addAll(listOf("-y", "-hide_banner", "-loglevel", "error", "-i", inputFile.absolutePath))
                if (hasThumb) {
                    addAll(listOf("-i", thumbFile!!.absolutePath))
                    addAll(listOf("-map", "0:a:0", "-map", "1:v:0"))
                    addAll(listOf("-c:a", "libmp3lame", "-q:a", "0", "-c:v", "mjpeg", "-id3v2_version", "3"))
                    addAll(listOf("-metadata:s:v", "title=Album cover", "-metadata:s:v", "comment=Cover (front)"))
                } else {
                    addAll(listOf("-vn", "-c:a", "libmp3lame", "-q:a", "0", "-id3v2_version", "3"))
                }
                if (title.isNotBlank()) addAll(listOf("-metadata", "title=$title"))
                if (uploader.isNotBlank()) addAll(listOf("-metadata", "artist=$uploader"))
                add(outFile.absolutePath)
            }
            if (!runNativeFfmpeg(context, args) || !outFile.exists() || outFile.length() < 1024L) {
                outFile.delete()
                val simpleArgs = listOf(
                    "-y", "-hide_banner", "-loglevel", "error",
                    "-i", inputFile.absolutePath,
                    "-vn", "-c:a", "libmp3lame", "-q:a", "0",
                    outFile.absolutePath
                )
                if (!runNativeFfmpeg(context, simpleArgs) || !outFile.exists() || outFile.length() < 1024L) {
                    throw IOException("Native MP3 conversion failed")
                }
            }
            Log.i(TAG, "Native FFmpeg MP3 done in ${System.currentTimeMillis() - t0}ms")
            return outFile
        }

        if (fmt == "m4a" || inputMime.contains("audio/mp4", ignoreCase = true)) {
            val outFile = File(outDir, "$safeTitle.m4a")
            val isAlreadyM4a = inputMime.contains("audio/mp4", ignoreCase = true)
            val isMp4Container = inputMime.contains("video/mp4", ignoreCase = true)
            val canTryCopy = isAlreadyM4a || isMp4Container

            fun buildM4aArgs(copyAudio: Boolean, withCover: Boolean): List<String> =
                ArrayList<String>().apply {
                    addAll(listOf("-y", "-hide_banner", "-loglevel", "error", "-i", inputFile.absolutePath))
                    if (withCover) {
                        addAll(listOf("-i", thumbFile!!.absolutePath))
                        addAll(listOf("-map", "0:a:0", "-map", "1:v:0"))
                        addAll(listOf("-c:v", "mjpeg", "-disposition:v:0", "attached_pic"))
                    } else {
                        addAll(listOf("-map", "0:a:0", "-vn"))
                    }
                    if (copyAudio) {
                        addAll(listOf("-c:a", "copy"))
                    } else {
                        addAll(listOf("-c:a", "aac", "-b:a", "192k"))
                    }
                    if (title.isNotBlank()) addAll(listOf("-metadata", "title=$title"))
                    if (uploader.isNotBlank()) addAll(listOf("-metadata", "artist=$uploader"))
                    addAll(listOf("-movflags", "+faststart", outFile.absolutePath))
                }

            if (canTryCopy) {
                if (runNativeFfmpeg(context, buildM4aArgs(copyAudio = true, withCover = hasThumb)) &&
                    outFile.exists() && outFile.length() > 1024L
                ) {
                    Log.i(TAG, "Native FFmpeg M4A copy done in ${System.currentTimeMillis() - t0}ms")
                    return outFile
                }
                outFile.delete()
                if (isAlreadyM4a) {
                    inputFile.copyTo(outFile, overwrite = true)
                    return outFile
                }
            }

            if (runNativeFfmpeg(context, buildM4aArgs(copyAudio = false, withCover = hasThumb)) &&
                outFile.exists() && outFile.length() > 1024L
            ) {
                Log.i(TAG, "Native FFmpeg M4A AAC done in ${System.currentTimeMillis() - t0}ms")
                return outFile
            }
            outFile.delete()
            val cleanArgs = listOf(
                "-y", "-hide_banner", "-loglevel", "error",
                "-i", inputFile.absolutePath,
                "-map", "0:a:0", "-vn", "-c:a", "aac", "-b:a", "192k",
                "-movflags", "+faststart",
                outFile.absolutePath
            )
            if (runNativeFfmpeg(context, cleanArgs) && outFile.exists() && outFile.length() > 1024L) {
                return outFile
            }
            throw IOException("Native M4A finalize failed")
        }

        val ext = when {
            inputMime.contains("audio/mp4", ignoreCase = true) -> "m4a"
            inputMime.contains("webm", ignoreCase = true) -> "opus"
            else -> "m4a"
        }
        val outFile = File(outDir, "$safeTitle.$ext")
        if (ext == "opus") {
            val ok = runNativeFfmpeg(
                context,
                listOf(
                    "-y", "-hide_banner", "-loglevel", "error",
                    "-i", inputFile.absolutePath,
                    "-vn", "-c:a", "copy",
                    outFile.absolutePath
                )
            )
            if (ok && outFile.exists() && outFile.length() > 1024L) return outFile
            outFile.delete()
        }
        val fallback = File(outDir, "$safeTitle.m4a")
        inputFile.copyTo(fallback, overwrite = true)
        return fallback
    }

    private fun muxWithAndroidMediaMuxer(videoFile: File, audioFile: File, outFile: File): Pair<Int, Int> {
        val vExt = MediaExtractor()
        val aExt = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            vExt.setDataSource(videoFile.absolutePath)
            aExt.setDataSource(audioFile.absolutePath)

            val vTrackSrc = findTrackByPrefix(vExt, "video/")
            val aTrackSrc = findTrackByPrefix(aExt, "audio/")
            if (vTrackSrc < 0 || aTrackSrc < 0) {
                throw IOException("Missing track in stream (v=$vTrackSrc, a=$aTrackSrc)")
            }
            vExt.selectTrack(vTrackSrc)
            aExt.selectTrack(aTrackSrc)

            val vFormat = vExt.getTrackFormat(vTrackSrc)
            val aFormat = aExt.getTrackFormat(aTrackSrc)

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val rotation = if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    vFormat.getInteger(MediaFormat.KEY_ROTATION)
                } else {
                    0
                }
                val normalized = ((rotation % 360) + 360) % 360
                if (normalized == 90 || normalized == 180 || normalized == 270) {
                    muxer.setOrientationHint(normalized)
                }
            } catch (_: Throwable) {
            }
            val vTrackDst = muxer.addTrack(vFormat)
            val aTrackDst = muxer.addTrack(aFormat)
            muxer.start()

            val maxInput = maxOf(
                if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                if (aFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) aFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                1024 * 1024
            ).coerceAtMost(4 * 1024 * 1024)

            val buf = ByteBuffer.allocateDirect(maxInput)
            val info = MediaCodec.BufferInfo()

            val videoSamples = copySamples(vExt, muxer, vTrackDst, buf, info)
            val audioSamples = copySamples(aExt, muxer, aTrackDst, buf, info)
            if (videoSamples <= 0 || audioSamples <= 0) {
                throw IOException("Empty track copied during mux (videoSamples=$videoSamples, audioSamples=$audioSamples)")
            }

            muxer.stop()
            return videoSamples to audioSamples
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { vExt.release() } catch (_: Throwable) {}
            try { aExt.release() } catch (_: Throwable) {}
        }
    }

    private fun findTrackByPrefix(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        dstTrack: Int,
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo
    ): Int {
        var count = 0
        while (true) {
            buf.clear()
            val sampleSize = extractor.readSampleData(buf, 0)
            if (sampleSize < 0) break
            info.offset = 0
            info.size = sampleSize
            info.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
            val sampleFlags = extractor.sampleFlags
            var codecFlags = 0
            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
            }
            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
            }
            info.flags = codecFlags
            muxer.writeSampleData(dstTrack, buf, info)
            count++
            extractor.advance()
        }
        return count
    }

    private fun runNativeFfmpeg(context: Context, args: List<String>): Boolean {
        val appCtx = context.applicationContext
        try {
            FFmpeg.getInstance().init(appCtx)
        } catch (t: Throwable) {
            Log.w(TAG, "FFmpeg init check warning: ${t.message}")
        }

        val nativeDir = appCtx.applicationInfo.nativeLibraryDir
        val ffmpegBin = File(nativeDir, "libffmpeg.so")
        if (!ffmpegBin.exists()) {
            Log.w(TAG, "Bundled libffmpeg.so missing at ${ffmpegBin.absolutePath}")
            return false
        }

        val pkgsDir = File(appCtx.noBackupFilesDir, "youtubedl-android/packages")
        val ldLibPath = listOf(
            File(pkgsDir, "ffmpeg/usr/lib").absolutePath,
            File(pkgsDir, "python/usr/lib").absolutePath,
            File(pkgsDir, "aria2c/usr/lib").absolutePath,
            nativeDir
        ).joinToString(":")

        val cmd = ArrayList<String>(args.size + 1).apply {
            add(ffmpegBin.absolutePath)
            addAll(args)
        }
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = ldLibPath
            pb.environment()["TMPDIR"] = appCtx.cacheDir.absolutePath
            val proc = pb.start()
            val errOut = StringBuilder()
            val readerThread = Thread {
                try {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (errOut.length < 1500) errOut.append(line).append('\n')
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val finished = proc.waitFor(180L, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                Log.w(TAG, "Native FFmpeg timed out")
                return false
            }
            readerThread.join(1000L)
            val exit = proc.exitValue()
            if (exit != 0) {
                Log.w(TAG, "Native FFmpeg exit=$exit: ${errOut.toString().trim()}")
            }
            exit == 0
        } catch (t: Throwable) {
            Log.w(TAG, "Native FFmpeg exec failed: ${t.message}")
            false
        }
    }
}
