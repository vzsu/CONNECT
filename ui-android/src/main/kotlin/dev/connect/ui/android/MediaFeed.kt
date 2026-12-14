package dev.connect.ui.android

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.MediaView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** The phone's now-playing view and its cover art, fed by [ConnectController] from snapshots and `media.changed`. */
class MediaFeed(private val scope: CoroutineScope) {
    private val _media = MutableStateFlow(MediaView.EMPTY)
    val media: StateFlow<MediaView> = _media
    private val _art = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val art: StateFlow<Map<String, ImageBitmap>> = _art
    private val fetching = HashSet<String>()

    /** Show [m]; fetch any artwork the daemon holds and we lack — once per image, by hash. No client: previews. */
    fun show(m: MediaView, client: ConnectClient? = null) {
        _media.value = m
        val c = client ?: return
        m.sessions.filter { it.artworkReady }.mapNotNull { it.artworkHash }.distinct()
            .filter { it !in _art.value && synchronized(fetching) { fetching.add(it) } }
            .forEach { h ->
                scope.launch {
                    val img = runCatching { c.mediaArt(h)?.let { b -> BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() } }.getOrNull()
                    if (img != null) _art.value = (_art.value + (h to img)).entries.toList().takeLast(MAX_ART).associate { it.toPair() }
                    synchronized(fetching) { fetching.remove(h) }
                }
            }
    }

    private companion object {
        const val MAX_ART = 16
    }
}
