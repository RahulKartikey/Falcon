package dev.falcon.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class SavedMediaResult(
    val uri: Uri,
    val displayPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val thumbnailPath: String?
)

object MediaStoreSaver {

    private const val APP_FOLDER = "Falcon"

    fun saveToGallery(
        context: Context,
        sourceFile: File,
        kind: MediaKind,
        jobId: String,
        preFetchedThumb: File?
    ): SavedMediaResult {
        val defaultExt = when (kind) {
            MediaKind.AUDIO -> "mp3"
            MediaKind.PHOTO -> "jpg"
            MediaKind.VIDEO -> "mp4"
        }
        var actualSource = sourceFile
        var tempConverted: File? = null
        var ext = sourceFile.extension.lowercase().ifBlank { defaultExt }

        // Fix WebP-saved-as-JPG bug (e.g. YouTube maxresdefault.webp cover or Reddit/Pinterest WebP):
        // transcode WebP photo payloads into crisp real JPEG so all Gallery/WhatsApp apps accept them.
        if (kind == MediaKind.PHOTO && (ext == "webp" || isWebpHeader(sourceFile))) {
            val converted = transcodeToJpeg(context, sourceFile, jobId)
            if (converted != null) {
                actualSource = converted
                tempConverted = converted
                ext = "jpg"
            } else {
                ext = "webp"
            }
        }

        val mimeType = resolveMimeType(ext, kind)
        val cleanName = sanitizeFileName(sourceFile.nameWithoutExtension)
        val displayName = "$cleanName.$ext"
        val sizeBytes = actualSource.length()

        val savedThumbPath = persistThumbnail(context, actualSource, kind, jobId, preFetchedThumb)

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(context, actualSource, displayName, mimeType, kind, sizeBytes, savedThumbPath)
            } else {
                saveLegacy(context, actualSource, displayName, mimeType, kind, sizeBytes, savedThumbPath)
            }
        } finally {
            try {
                tempConverted?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun isWebpHeader(file: File): Boolean {
        return try {
            val hdr = ByteArray(12)
            FileInputStream(file).use { if (it.read(hdr) < 12) return false }
            hdr[0] == 'R'.code.toByte() && hdr[1] == 'I'.code.toByte() &&
                hdr[2] == 'F'.code.toByte() && hdr[3] == 'F'.code.toByte() &&
                hdr[8] == 'W'.code.toByte() && hdr[9] == 'E'.code.toByte() &&
                hdr[10] == 'B'.code.toByte() && hdr[11] == 'P'.code.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    private fun transcodeToJpeg(context: Context, source: File, jobId: String): File? {
        return try {
            val bmp = BitmapFactory.decodeFile(source.absolutePath) ?: return null
            val out = File(context.cacheDir, "jpg_${jobId}_${System.nanoTime()}.jpg")
            try {
                FileOutputStream(out).use { os ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 94, os)
                }
                if (out.exists() && out.length() > 0L) out else null
            } finally {
                bmp.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveViaMediaStore(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        kind: MediaKind,
        sizeBytes: Long,
        thumbPath: String?
    ): SavedMediaResult {
        val resolver = context.contentResolver
        val collection = when (kind) {
            MediaKind.AUDIO -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaKind.PHOTO -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

        val relativeDir = when (kind) {
            MediaKind.AUDIO -> "${Environment.DIRECTORY_MUSIC}/$APP_FOLDER"
            MediaKind.PHOTO -> "${Environment.DIRECTORY_PICTURES}/$APP_FOLDER"
            MediaKind.VIDEO -> "${Environment.DIRECTORY_MOVIES}/$APP_FOLDER"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (kind == MediaKind.AUDIO) {
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
            }
        }

        val itemUri = resolver.insert(collection, values)
            ?: throw IllegalStateException("MediaStore insert returned null")

        try {
            resolver.openOutputStream(itemUri, "w")?.use { out ->
                FileInputStream(sourceFile).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            } ?: throw IllegalStateException("Could not open MediaStore output stream")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(itemUri, doneValues, null, null)
        } catch (t: Throwable) {
            try {
                resolver.delete(itemUri, null, null)
            } catch (_: Throwable) {
            }
            throw t
        }

        return SavedMediaResult(
            uri = itemUri,
            displayPath = "$relativeDir/$displayName",
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            thumbnailPath = thumbPath
        )
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String,
        kind: MediaKind,
        sizeBytes: Long,
        thumbPath: String?
    ): SavedMediaResult {
        val baseDirType = when (kind) {
            MediaKind.AUDIO -> Environment.DIRECTORY_MUSIC
            MediaKind.PHOTO -> Environment.DIRECTORY_PICTURES
            MediaKind.VIDEO -> Environment.DIRECTORY_MOVIES
        }
        val publicBase = Environment.getExternalStoragePublicDirectory(baseDirType)
        val targetDir = File(publicBase, APP_FOLDER)
        val usableDir = if (targetDir.exists() || targetDir.mkdirs()) {
            targetDir
        } else {
            File(context.getExternalFilesDir(baseDirType) ?: context.filesDir, APP_FOLDER).apply {
                mkdirs()
            }
        }

        val destFile = uniqueFile(usableDir, displayName)
        FileInputStream(sourceFile).use { input ->
            FileOutputStream(destFile).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.flush()
            }
        }

        var scannedUri: Uri? = null
        val latch = CountDownLatch(1)
        try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf(mimeType)
            ) { _, uri ->
                scannedUri = uri
                latch.countDown()
            }
            latch.await(4, TimeUnit.SECONDS)
        } catch (_: Throwable) {
        }

        val finalUri = scannedUri ?: Uri.fromFile(destFile)
        return SavedMediaResult(
            uri = finalUri,
            displayPath = destFile.absolutePath,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            thumbnailPath = thumbPath
        )
    }

    fun deleteMedia(context: Context, item: RecentDownload): Boolean {
        var deleted = false
        try {
            val uri = Uri.parse(item.mediaUri)
            if (uri.scheme == "content") {
                deleted = context.contentResolver.delete(uri, null, null) > 0
            } else if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                deleted = File(uri.path!!).delete()
            }
        } catch (_: Throwable) {
        }
        if (!deleted && item.filePath.startsWith("/")) {
            try {
                deleted = File(item.filePath).delete()
            } catch (_: Throwable) {
            }
        }
        item.thumbnailPath?.let { path ->
            try {
                File(path).delete()
            } catch (_: Throwable) {
            }
        }
        return deleted
    }

    fun deleteMediaBatch(context: Context, items: List<RecentDownload>): Int {
        var deletedCount = 0
        for (item in items) {
            try {
                if (deleteMedia(context, item)) deletedCount++
            } catch (_: Throwable) {
            }
        }
        return deletedCount
    }

    private fun persistThumbnail(
        context: Context,
        sourceFile: File,
        kind: MediaKind,
        jobId: String,
        preFetchedThumb: File?
    ): String? {
        val thumbsDir = File(context.filesDir, "thumbs").apply { mkdirs() }
        val target = File(thumbsDir, "$jobId.jpg")
        try {
            var bmp: Bitmap? = null
            if (kind == MediaKind.PHOTO) {
                bmp = decodeScaledBitmap(sourceFile.absolutePath, 280)
            }
            if (bmp == null && preFetchedThumb != null && preFetchedThumb.exists() && preFetchedThumb.length() > 0) {
                bmp = decodeScaledBitmap(preFetchedThumb.absolutePath, 280)
            }
            if (bmp == null && kind == MediaKind.VIDEO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(sourceFile.absolutePath)
                    bmp = retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                } finally {
                    try {
                        retriever.release()
                    } catch (_: Throwable) {
                    }
                }
            }
            if (bmp != null) {
                val scaled = scaleDown(bmp, 280)
                FileOutputStream(target).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 84, out)
                }
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                return target.absolutePath
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun decodeScaledBitmap(path: String, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / sample > maxDim * 2 || opts.outHeight / sample > maxDim * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, decodeOpts)
    }

    private fun scaleDown(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxDim && h <= maxDim) return src
        val ratio = maxDim.toFloat() / maxOf(w, h).toFloat()
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun uniqueFile(dir: File, displayName: String): File {
        var candidate = File(dir, displayName)
        if (!candidate.exists()) return candidate
        val base = displayName.substringBeforeLast('.', displayName)
        val ext = displayName.substringAfterLast('.', "")
        var idx = 1
        while (candidate.exists() && idx < 500) {
            candidate = if (ext.isNotEmpty()) File(dir, "$base ($idx).$ext") else File(dir, "$base ($idx)")
            idx++
        }
        return candidate
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(96)
        return cleaned.ifBlank { "Falcon_${System.currentTimeMillis()}" }
    }

    private fun resolveMimeType(ext: String, kind: MediaKind): String {
        val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        if (!mapped.isNullOrBlank()) return mapped
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> if (kind == MediaKind.AUDIO) "audio/webm" else "video/webm"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus", "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> when (kind) {
                MediaKind.AUDIO -> "audio/*"
                MediaKind.PHOTO -> "image/*"
                MediaKind.VIDEO -> "video/*"
            }
        }
    }
}
