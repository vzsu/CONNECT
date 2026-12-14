package dev.connect.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.core.content.FileProvider
import dev.connect.ui.tokens.FileKind
import java.io.File

/**
 * Square thumbnails for the Files gallery (app-shell.md), made on this device from the file itself and kept in a
 * small LRU so scrolling back does not decode again. Images are decoded subsampled, never at full size.
 */
object Thumbnails {
    private const val CACHE_ENTRIES = 96
    private val cache = LruCache<String, Bitmap>(CACHE_ENTRIES)

    fun load(context: Context, location: String, px: Int): Bitmap? = cache.get("$location@$px") ?: decode(context, location, px)?.also {
        cache.put("$location@$px", it)
    }

    private fun decode(context: Context, location: String, px: Int): Bitmap? {
        val kind = FileKind.of(location.substringAfterLast('/'))
        val uri = if (isUri(location)) Uri.parse(location) else Uri.fromFile(File(location))
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isUri(location) ->
                    context.contentResolver.loadThumbnail(uri, Size(px, px), null)
                kind == FileKind.VIDEO -> videoFrame(context, uri)
                else -> subsampled(context, uri, px)
            }
        }.getOrNull()
    }

    /**
     * For the viewer: the whole picture at about screen size, aspect kept and EXIF rotation applied, not cached (the
     * LRU holds small tiles only). Thumbnails from loadThumbnail are cropped square, so they are not used here.
     */
    fun full(context: Context, location: String, px: Int): Bitmap? {
        val uri = if (isUri(location)) Uri.parse(location) else Uri.fromFile(File(location))
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val src = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
                android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / px))
                }
            } else {
                subsampled(context, uri, px)
            }
        }.getOrNull()
    }

    /** A content:// URI another app may read, for a file in this app's own storage. */
    fun shareable(context: Context, path: String): Uri = FileProvider.getUriForFile(context, "${context.packageName}.files", File(path))

    private fun isUri(s: String) = s.startsWith("content:") || s.startsWith("file:")

    private fun videoFrame(context: Context, uri: Uri): Bitmap? = MediaMetadataRetriever().run {
        try { setDataSource(context, uri); frameAtTime } finally { release() }
    }

    private fun subsampled(context: Context, uri: Uri, px: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
}
