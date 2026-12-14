package dev.connect.ui.desktop.video

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.io.File

/**
 * The slice of libVLC 3.x the player needs, bound directly with JNA (already a dependency) — no vlcj, which is GPL.
 * libVLC itself is LGPL and comes from the user's own VLC install, so every codec VLC plays, we play, and nothing
 * native ships with CONNECT. See app-shell.md "Video".
 */
@Suppress("FunctionName", "FunctionNaming", "TooManyFunctions")
internal interface LibVlcApi : Library {
    fun libvlc_new(argc: Int, argv: Array<String>?): Pointer?
    fun libvlc_release(instance: Pointer)
    fun libvlc_media_new_path(instance: Pointer, path: String): Pointer?
    fun libvlc_media_release(media: Pointer)
    fun libvlc_media_player_new_from_media(media: Pointer): Pointer?
    fun libvlc_media_player_release(player: Pointer)
    fun libvlc_media_player_set_hwnd(player: Pointer, hwnd: Pointer)
    fun libvlc_media_player_play(player: Pointer): Int
    fun libvlc_media_player_set_pause(player: Pointer, pause: Int)
    fun libvlc_media_player_stop(player: Pointer)
    fun libvlc_media_player_is_playing(player: Pointer): Int
    fun libvlc_media_player_get_time(player: Pointer): Long
    fun libvlc_media_player_set_time(player: Pointer, ms: Long)
    fun libvlc_media_player_get_length(player: Pointer): Long
    fun libvlc_audio_set_volume(player: Pointer, volume: Int): Int
}

internal object LibVlc {
    /** VLC's folder: the installer's registry entry, else the default locations. */
    val dir: File? by lazy {
        val fromRegistry = runCatching {
            Advapi32Util.registryGetStringValue(WinReg.HKEY_LOCAL_MACHINE, """SOFTWARE\VideoLAN\VLC""", "InstallDir")
        }.getOrNull()
        listOfNotNull(fromRegistry, """C:\Program Files\VideoLAN\VLC""", """C:\Program Files (x86)\VideoLAN\VLC""")
            .map(::File).firstOrNull { File(it, "libvlc.dll").isFile }
    }

    /** Loaded once; null when VLC is not installed (the caller then hands the file to the system player). */
    val api: LibVlcApi? by lazy {
        val d = dir ?: return@lazy null
        runCatching {
            NativeLibrary.addSearchPath("libvlccore", d.path)
            NativeLibrary.addSearchPath("libvlc", d.path)
            NativeLibrary.getInstance("libvlccore") // libvlc.dll links against it; load it from VLC's folder first
            Native.load("libvlc", LibVlcApi::class.java)
        }.getOrNull()
    }

    val available: Boolean get() = api != null

    /** One libVLC instance per process: quiet, no VLC UI of its own, hardware decoding where the GPU offers it. */
    val instance: Pointer? by lazy { api?.libvlc_new(ARGS.size, ARGS) }

    private val ARGS = arrayOf("--quiet", "--no-video-title-show", "--avcodec-hw=any", "--no-snapshot-preview")
}
