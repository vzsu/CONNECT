package dev.connect.platform.windows

import dev.connect.plugins.media.Artwork
import dev.connect.plugins.media.LocalSession
import dev.connect.plugins.media.MediaAction
import dev.connect.plugins.media.MediaCommand
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import javax.imageio.ImageIO

/** The JSON lines `smtc-bridge.ps1` speaks. Pure, so all of it is tested without Windows. */
internal object SmtcProtocol {
    sealed interface Message

    @Serializable
    data class RawSession(
        val id: String,
        val app: String,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        /** Closed, Opened, Changing, Stopped, Playing, Paused (GlobalSystemMediaTransportControlsSessionPlaybackStatus). */
        val status: String = "Closed",
        val positionMs: Long = 0,
        val durationMs: Long = 0,
        /** Unix ms of the timeline's LastUpdatedTime — when positionMs was true. */
        val updatedAt: Long = 0,
        val rate: Double = 1.0,
        val canPlay: Boolean = false,
        val canPause: Boolean = false,
        val canToggle: Boolean = false,
        val canNext: Boolean = false,
        val canPrev: Boolean = false,
        val canSeek: Boolean = false,
    )

    @Serializable
    data class Sessions(val current: String? = null, val sessions: List<RawSession> = emptyList()) : Message

    /** A plain class: image bytes have no structural equality. [key] is the track the cover belongs to. */
    class Art(val id: String, val key: String, val bytes: ByteArray) : Message

    data class Result(val seq: Long, val ok: Boolean) : Message

    data class Problem(val what: String, val message: String) : Message

    data object Hello : Message

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** One line from the bridge, or null for anything malformed (logged by the caller, never fatal). */
    fun parse(line: String): Message? = try {
        val o = json.parseToJsonElement(line).jsonObject
        when (o.text("t")) {
            "sessions" -> json.decodeFromJsonElement(Sessions.serializer(), o)
            "art" -> Art(o.text("id").orEmpty(), o.text("key").orEmpty(), Base64.getDecoder().decode(o.text("data").orEmpty()))
            "result" -> Result(o.text("seq")?.toLongOrNull() ?: -1, o.text("ok") == "true")
            "error" -> Problem(o.text("what").orEmpty(), o.text("message").orEmpty())
            "hello" -> Hello
            else -> null
        }
    } catch (ignored: SerializationException) {
        null
    } catch (ignored: IllegalArgumentException) { // bad base64, or not an object
        null
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    fun trackKey(s: RawSession) = "${s.title.orEmpty()}|${s.artist.orEmpty()}|${s.album.orEmpty()}"

    /** Normalises one SMTC session to the shared model. The playhead is re-anchored to `System.nanoTime()`. */
    fun toLocal(s: RawSession, art: Artwork?, nowMs: Long, nowNanos: Long): LocalSession {
        // A timeline that was never stamped (0, or the year 1601) or stamped in the future: take the position as current.
        val age = if (s.updatedAt in 1..nowMs + FUTURE_SLACK_MS) (nowMs - s.updatedAt).coerceAtLeast(0) else 0
        return LocalSession(
            sessionId = s.id, app = s.app, appName = appName(s.app),
            title = s.title?.takeIf { it.isNotBlank() }, artist = s.artist?.takeIf { it.isNotBlank() }, album = s.album?.takeIf { it.isNotBlank() },
            positionMs = s.positionMs.coerceAtLeast(0), durationMs = s.durationMs.coerceAtLeast(0), playing = s.status == "Playing",
            anchorNanos = nowNanos - age * NANOS_PER_MS, rate = s.rate.toFloat().takeIf { it > 0f } ?: 1f, artwork = art,
            canPlayPause = s.canToggle || s.canPlay || s.canPause, canSeek = s.canSeek, canNext = s.canNext, canPrev = s.canPrev,
            canSetVolume = false, // SMTC has no per-session volume
        )
    }

    /** "Spotify.exe" → "Spotify"; "SpotifyAB.SpotifyMusic_zpdnekdrzrea0!Spotify" → "Spotify"; known hashes by name. */
    fun appName(aumid: String): String {
        val tail = aumid.substringAfterLast('!').substringAfterLast('\\').removeSuffix(".exe").removeSuffix(".EXE")
        return KNOWN[aumid.lowercase()] ?: KNOWN[tail.lowercase()] ?: tail.ifBlank { aumid }.replaceFirstChar { it.uppercaseChar() }
    }

    /** One stdin line. [id] null = the OS's current session. */
    fun commandLine(seq: Long, id: String?, cmd: MediaCommand): String = buildJsonObject {
        put("seq", seq)
        put("id", id)
        put("action", cmd.action.name)
        cmd.positionMs?.let { put("positionMs", it) }
    }.toString()

    fun supported(action: MediaAction) = action != MediaAction.SET_VOLUME

    private val KNOWN = mapOf(
        "spotify" to "Spotify", "chrome" to "Chrome", "msedge" to "Edge", "308046b0af4a39cb" to "Firefox", "firefox" to "Firefox",
        "microsoft.zunemusic" to "Media Player", "vlc" to "VLC", "applemusic" to "Apple Music", "itunes" to "iTunes",
        "foobar2000" to "foobar2000", "tidal" to "TIDAL", "deezer" to "Deezer",
    )
    private const val FUTURE_SLACK_MS = 60_000L
    private const val NANOS_PER_MS = 1_000_000L
}

/** Covers arrive as the player made them (often a 300–640 px JPEG). Keep them under the 64 KB artwork cap. */
internal object ArtScaler {
    private val SIDES = listOf(256, 192, 128, 96)

    /** [bytes] as they are when small and readable; otherwise a PNG scaled down until it fits; null if unreadable. */
    fun fit(bytes: ByteArray, maxBytes: Int): ByteArray? {
        val src = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (ignored: IOException) {
            null
        } ?: return null
        return if (bytes.size <= maxBytes) bytes else SIDES.asSequence().map { png(scale(src, it)) }.firstOrNull { it.size <= maxBytes }
    }

    private fun scale(src: BufferedImage, side: Int): BufferedImage {
        val k = side.toDouble() / maxOf(src.width, src.height)
        val w = maxOf(1, (src.width * k).toInt())
        val h = maxOf(1, (src.height * k).toInt())
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    private fun png(img: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
}
