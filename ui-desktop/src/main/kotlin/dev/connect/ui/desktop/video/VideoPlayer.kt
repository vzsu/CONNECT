package dev.connect.ui.desktop.video

import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.Canvas
import java.awt.Color
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent

/**
 * One file, one native player, drawing straight into a heavyweight AWT [Canvas] through its HWND: frames never pass
 * through the JVM heap, so a 4K video costs the PC what VLC costs, not what a decoded-frame copy loop would.
 */
internal class VideoPlayer(path: String) : AutoCloseable {
    private val api = checkNotNull(LibVlc.api) { "VLC is not installed" }
    private val player: Pointer

    /** Clicks on the picture land on the native canvas, not in Compose: 1 = single, 2 = double. */
    var onClick: (Int) -> Unit = {}

    val canvas = Canvas().apply {
        background = Color.BLACK
        isFocusable = false // keys stay with the Compose window's shortcuts
        addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = onClick(e.clickCount) })
    }

    init {
        val inst = checkNotNull(LibVlc.instance) { "libVLC did not start" }
        val media = checkNotNull(api.libvlc_media_new_path(inst, path)) { "VLC can't open $path" }
        player = checkNotNull(api.libvlc_media_player_new_from_media(media)) { "VLC can't play $path" }
        api.libvlc_media_release(media)
    }

    /** Call once the canvas is on screen (it has no HWND before that). */
    fun attachAndPlay() {
        api.libvlc_media_player_set_hwnd(player, Pointer(Native.getComponentID(canvas)))
        api.libvlc_media_player_play(player)
    }

    val playing: Boolean get() = api.libvlc_media_player_is_playing(player) != 0
    val timeMs: Long get() = api.libvlc_media_player_get_time(player).coerceAtLeast(0)
    val lengthMs: Long get() = api.libvlc_media_player_get_length(player).coerceAtLeast(0)

    fun toggle() = api.libvlc_media_player_set_pause(player, if (playing) 1 else 0)
    fun seek(ms: Long) = api.libvlc_media_player_set_time(player, ms.coerceIn(0, lengthMs))
    fun volume(pct: Int) = api.libvlc_audio_set_volume(player, pct.coerceIn(0, MAX_VOLUME))

    override fun close() {
        api.libvlc_media_player_stop(player)
        api.libvlc_media_player_release(player)
    }

    private companion object { const val MAX_VOLUME = 100 }
}
