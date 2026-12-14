package dev.connect.api.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Local API wire types (04-features/local-api-cli.md). Strings rather than core enums on purpose: this module is the
 * contract the UI compiles against, and the UI must not depend on core.
 */
object ApiJson {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }
    val pretty = Json(json) { prettyPrint = true }
}

object ApiPaths {
    const val DEFAULT_PORT = 47600
    const val PORT_FALLBACK_LAST = 47610
    const val TOKEN_FILE = "api.token"
    const val PORT_FILE = "api.port"
    /** WebSocket close code for a client that stopped reading (local-api-cli.md "slow consumer"). */
    const val CLOSE_SLOW_CONSUMER: Short = 4008
    const val SLOW_CONSUMER = "slow_consumer"
}

@Serializable
data class NodeInfo(
    val id: String,
    val name: String,
    val platform: String,
    val admin: Boolean,
    val version: String,
    val ready: Boolean,
    val listenPort: Int,
    val apiPort: Int,
    /** What protects the private keys (DPAPI, Android Keystore, …) — shown so the owner knows. */
    val keyStore: String,
    val privilege: String = "NONE",
    val uptimeMs: Long = 0,
)

@Serializable
data class DeviceView(
    val id: String,
    val name: String,
    val platform: String,
    val paired: Boolean,
    val connected: Boolean,
    val discovered: Boolean,
    val admin: Boolean = false,
    val address: String? = null,
    val lastSeen: Long? = null,
    val pairedAt: Long? = null,
    val needsRepair: Boolean = false,
    val rttMicros: Long = 0,
    val path: String = "",
    val privilege: String = "NONE",
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val via: String? = null,
)

@Serializable
data class GrantView(
    val id: String,
    val subject: String,
    val obj: String,
    val cap: String,
    val mode: String,
    val issuedAt: Long,
    val expiresAt: Long? = null,
    val issuedBy: String,
    val valid: Boolean,
)

@Serializable
data class CapabilityInfo(
    val cap: String,
    val defaultMode: String,
    val risk: String,
    val defaultOn: Boolean,
    val description: String,
)

@Serializable
data class CapsMatrix(val capabilities: List<CapabilityInfo>, val grants: List<GrantView>, val canEdit: Boolean)

@Serializable
data class PairingView(
    val id: String,
    val sas: String,
    val peer: String,
    val name: String,
    val platform: String,
    val initiator: Boolean,
    val address: String,
)

@Serializable
data class PromptView(
    val id: String,
    val peer: String,
    val peerName: String,
    val cap: String,
    val detail: String? = null,
    val createdAt: Long,
)

@Serializable
data class PluginView(val id: String, val version: Int, val health: String, val detail: String? = null)

@Serializable
data class HealthView(val status: String, val ready: Boolean, val uptimeMs: Long, val plugins: List<PluginView>)

/** Field names match the files plugin's TransferView so its state decodes straight into this. */
@Serializable
data class TransferDto(
    val transferId: String,
    val direction: String,
    val peer: String,
    val name: String,
    val size: Long,
    val bytes: Long,
    val state: String,
    val rateBps: Long = 0,
    val error: String? = null,
    val location: String? = null,
    val createdAt: Long = 0,
) {
    val done: Boolean get() = state in setOf("COMPLETE", "FAILED", "CANCELLED", "REJECTED")
}

@Serializable
data class ClipboardView(
    val text: String? = null,
    val source: String? = null,
    val at: Long = 0,
    val sensitive: Boolean = false,
    val mode: String = "",
)

@Serializable
data class StateSnapshot(
    val node: NodeInfo,
    val devices: List<DeviceView>,
    val transfers: List<TransferDto>,
    val caps: CapsMatrix,
    val pairings: List<PairingView>,
    val prompts: List<PromptView>,
    val plugins: List<PluginView>,
    val clipboard: ClipboardView? = null,
    /** Per-plugin raw state contributions, keyed by plugin id. */
    val pluginState: Map<String, JsonElement> = emptyMap(),
)

/** One event on `/v1/events` — exactly what a plugin emitted. `ts` is microseconds. */
@Serializable
data class EventDto(val topic: String, val ts: Long, val data: JsonElement)

/** RFC 7807 problem details. */
@Serializable
data class Problem(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
    /** For "no such device" / "ambiguous": the names the caller could have meant. */
    val candidates: List<String>? = null,
)

// ----------------------------------------------------------------------------- request bodies

@Serializable data class PairRequest(val address: String)
@Serializable data class ConfirmRequest(val sas: String? = null, val accept: Boolean = true)
@Serializable data class GrantRequest(val mode: String = "PERSISTENT", val expiresAt: Long? = null)
@Serializable data class SendRequest(val path: String, val to: String)
@Serializable data class SendResult(val transferId: String, val transfer: TransferDto)
@Serializable data class ClipboardSet(val text: String, val to: String? = null, val sensitive: Boolean = false)
@Serializable data class CrossRequest(val device: String)
@Serializable data class PromptAnswer(val allow: Boolean)
@Serializable data class RoleRequest(val admin: Boolean)
@Serializable data class ConnectRequest(val address: String)
@Serializable data class RingRequest(val durationMs: Long = 30_000, val stop: Boolean = false)
@Serializable data class Ack(val ok: Boolean = true, val detail: String? = null)
@Serializable data class Diagnosis(val device: String, val result: String, val message: String)

@Serializable
data class LatencyView(
    val peer: String,
    val samples: Int,
    val lost: Int,
    val p50Micros: Long,
    val p95Micros: Long,
    val p99Micros: Long,
    val maxMicros: Long,
    val minMicros: Long,
    /** Per-stage rows from latency-budget.md that this build can measure. */
    val stages: List<StageRow> = emptyList(),
)

@Serializable data class StageRow(val stage: String, val p50Micros: Long, val p99Micros: Long, val note: String? = null)

@Serializable
data class AuditView(
    val ts: Long,
    val peer: String,
    val type: String,
    val cap: String,
    val decision: String,
    val detail: String? = null,
    val count: Int = 1,
)

fun JsonObject.str(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * The owner-editable part of config.toml. Read from the file, so it shows what the next start will use;
 * [restartNeeded] is true while that differs from what the running daemon loaded.
 */
@Serializable
data class SettingsView(
    val name: String,
    val autoAccept: Boolean,
    val destination: String,
    val mdns: Boolean,
    val restartNeeded: Boolean = false,
)

/** A partial change to [SettingsView]: null fields are left as they are. */
@Serializable
data class SettingsUpdate(
    val name: String? = null,
    val autoAccept: Boolean? = null,
    val destination: String? = null,
    val mdns: Boolean? = null,
)

/** Fraction done, 0..1, for progress UI. */
val TransferDto.fraction: Float get() = if (size > 0) (bytes.toDouble() / size).toFloat().coerceIn(0f, 1f) else 0f

// ----------------------------------------------------------------------------- media (now playing)

/**
 * One media session as the media plugin reports it in `pluginState["media"]` and in `media.changed` events — field for
 * field the plugin's NowPlayingJson. [positionMs] is where the playhead was at [asOfMs] (wall-clock ms on this
 * machine); the UI extrapolates with [positionAt] every frame and never polls.
 */
@Serializable
data class NowPlaying(
    val device: String,
    val deviceName: String,
    val local: Boolean = false,
    val sessionId: String,
    val app: String,
    val appName: String = app,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val playing: Boolean = false,
    val rate: Float = 1f,
    val asOfMs: Long = 0,
    val artworkHash: String? = null,
    val artworkReady: Boolean = false,
    val canPlayPause: Boolean = true,
    val canSeek: Boolean = false,
    val canNext: Boolean = false,
    val canPrev: Boolean = false,
    val canSetVolume: Boolean = false,
    /** Ours, or we hold `media.control` over that device. */
    val controllable: Boolean = false,
    val lastActiveMs: Long = 0,
) {
    /** The playhead at [nowMs] — the same rule as the plugin's Playhead: moves only while playing, clamped to the track. */
    fun positionAt(nowMs: Long): Long {
        val elapsed = (nowMs - asOfMs).coerceAtLeast(0)
        val moved = if (playing && rate > 0f) (elapsed * rate.toDouble()).toLong() else 0L
        val p = positionMs + moved
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    /** 0..1 through the track at [nowMs]; 0 when the length is unknown (live streams). */
    fun fractionAt(nowMs: Long): Float = if (durationMs > 0) positionAt(nowMs).toFloat() / durationMs else 0f

    /** What to show as the headline when the app gives no title. */
    val headline: String get() = title?.takeIf { it.isNotBlank() } ?: appName
}

/** Whether this device's own player can be read: `none`, `ok`, `needs_permission` (with an [action]) or `unavailable`. */
@Serializable
data class MediaSourceView(val status: String = "none", val detail: String? = null, val action: String? = null) {
    val needsPermission: Boolean get() = status == "needs_permission"
}

/** A connected device's media grants: [read]/[control] are ours over it, [shared] is whether it may see ours. */
@Serializable
data class MediaPeer(
    val device: String,
    val name: String,
    val platform: String,
    val read: Boolean = false,
    val control: Boolean = false,
    val shared: Boolean = false,
)

/** The media plugin's whole view: [current] is the session the notch shows; [sessions] is everything, current first. */
@Serializable
data class MediaView(
    val current: NowPlaying? = null,
    val sessions: List<NowPlaying> = emptyList(),
    val source: MediaSourceView = MediaSourceView(),
    val peers: List<MediaPeer> = emptyList(),
) {
    companion object {
        const val PLUGIN = "media"
        const val EVENT = "media.changed"
        const val READ = "media.read"
        const val CONTROL = "media.control"
        const val ACTION_NOTIFICATION_ACCESS = "notification_listener"
        val EMPTY = MediaView()

        /** Decodes a snapshot or event contribution; anything unreadable is "nothing playing", never a crash. */
        fun from(element: JsonElement?): MediaView =
            element?.let { runCatching { ApiJson.json.decodeFromJsonElement(serializer(), it) }.getOrNull() } ?: EMPTY

        fun of(snapshot: StateSnapshot): MediaView = from(snapshot.pluginState[PLUGIN])
    }
}

/** The media plugin's `art` command result: base64 image bytes for a hash. */
@Serializable
data class MediaArt(val hash: String, val data: String)
