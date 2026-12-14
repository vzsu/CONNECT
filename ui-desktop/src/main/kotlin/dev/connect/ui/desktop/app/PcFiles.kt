package dev.connect.ui.desktop.app

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.FileTileModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Collections
import javax.imageio.ImageIO

private val DATE = DateTimeFormatter.ofPattern("d MMM yyyy")
private const val KB = 1024.0
private const val CACHE_ENTRIES = 96

internal fun bytes(n: Long): String {
    if (n < KB) return "$n B"
    val units = listOf("KB", "MB", "GB", "TB")
    var v = n / KB
    var i = 0
    while (v >= KB && i < units.lastIndex) { v /= KB; i++ }
    return "%.1f %s".format(v, units[i])
}

/** Transfer history as files, newest first (app-shell.md "Files") — the same model the phone builds. */
internal fun StateSnapshot.fileTiles(): List<FileTileModel> = transfers
    .filter { it.state == "COMPLETE" }
    .sortedByDescending { it.createdAt }
    .map { t ->
        FileTileModel(
            id = t.transferId,
            name = t.name,
            date = if (t.createdAt > 0) DATE.format(Instant.ofEpochMilli(t.createdAt).atZone(ZoneId.systemDefault())) else "",
            size = bytes(t.size),
            from = if (t.direction == "OUT") "This PC" else devices.firstOrNull { it.id == t.peer }?.name ?: t.peer,
            location = t.location,
        )
    }

/**
 * Thumbnails on the PC: ImageIO decodes images subsampled (never at full size) into a small LRU. Video frames need a
 * decoder the JVM does not ship, so videos show the PLAY tile instead.
 */
internal object PcThumbnails {
    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<String, ImageBitmap>(CACHE_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > CACHE_ENTRIES
        },
    )

    suspend fun load(path: String, px: Int): ImageBitmap? = cache["$path@$px"] ?: withContext(Dispatchers.IO) {
        decode(File(path), px)?.also { cache["$path@$px"] = it }
    }

    /** For the viewer: screen-sized, and never cached — the LRU is for small tiles only. */
    suspend fun loadLarge(path: String, px: Int): ImageBitmap? = withContext(Dispatchers.IO) { decode(File(path), px) }

    private fun decode(file: File, px: Int): ImageBitmap? = runCatching {
        ImageIO.createImageInputStream(file).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val sample = maxOf(1, minOf(reader.getWidth(0), reader.getHeight(0)) / px)
                val param = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                reader.read(0, param).toComposeImageBitmap()
            } finally {
                reader.dispose()
            }
        }
    }.getOrNull()

    fun open(path: String) {
        runCatching { Desktop.getDesktop().open(File(path)) }
    }
}
