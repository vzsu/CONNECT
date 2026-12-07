package dev.connect.core.envelope

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.CborLabel
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * A node's identity: the public-key fingerprint (03-transport/pairing-crypto.md).
 * 16 lowercase base32 characters. Nothing else is ever encoded into it.
 */
typealias NodeId = String

/**
 * QoS class — 03-transport/quic-streams-qos.md. Encoded on the wire as a small integer
 * (0/1/2) so the header stays compact; the names are the contract.
 */
@Serializable(with = StreamClassSerializer::class)
enum class StreamClass(val wire: Int) {
    /** Unreliable datagrams, newest-wins, never queued. */
    REALTIME(0),
    /** One reliable stream, small, prompt. */
    CONTROL(1),
    /** Reliable, rate-capped, yields to everything. */
    BULK(2);

    companion object {
        fun ofWire(w: Int): StreamClass = entries.firstOrNull { it.wire == w } ?: CONTROL
    }
}

object StreamClassSerializer : KSerializer<StreamClass> {
    override val descriptor = PrimitiveSerialDescriptor("StreamClass", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: StreamClass) = encoder.encodeInt(value.wire)
    override fun deserialize(decoder: Decoder): StreamClass = StreamClass.ofWire(decoder.decodeInt())
}

/**
 * THE envelope — 02-architecture/message-envelope.md. Every byte that crosses the network travels in one.
 *
 * Field table (keep in sync with the spec; never remove or repurpose a field):
 *
 * | label | field   | meaning |
 * |-------|---------|---------|
 * | 0     | v       | protocol version, currently 1 |
 * | 1     | id      | ULID |
 * | 2     | from    | sender node id |
 * | 3     | to      | recipient node id, null = broadcast |
 * | 4     | type    | `<plugin>.<action>` |
 * | 5     | cap     | capability required to handle this (explicit, never inferred) |
 * | 6     | cls     | stream class |
 * | 7     | seq     | per-(sender,type) monotonic sequence |
 * | 8     | ts      | sender's clock micros (epoch-aligned monotonic, see SyncedClock) |
 * | 9     | corr    | correlation id |
 * | 10    | payload | opaque bytes, never base64 |
 *
 * Integer CBOR labels are used instead of field names purely to keep header overhead down
 * (target < 120 B for `input.move`). They are part of the wire contract.
 */
@Serializable
class Envelope(
    @CborLabel(0) val v: Int = PROTOCOL_VERSION,
    @CborLabel(1) val id: String,
    @CborLabel(2) val from: NodeId,
    @CborLabel(3) val to: NodeId? = null,
    @CborLabel(4) val type: String,
    @CborLabel(5) val cap: String,
    @CborLabel(6) val cls: StreamClass,
    @CborLabel(7) val seq: Long = 0,
    @CborLabel(8) val ts: Long = 0,
    @CborLabel(9) val corr: String? = null,
    @CborLabel(10) val payload: ByteArray = EMPTY,
) {
    fun copy(
        v: Int = this.v, id: String = this.id, from: NodeId = this.from, to: NodeId? = this.to,
        type: String = this.type, cap: String = this.cap, cls: StreamClass = this.cls,
        seq: Long = this.seq, ts: Long = this.ts, corr: String? = this.corr, payload: ByteArray = this.payload,
    ) = Envelope(v, id, from, to, type, cap, cls, seq, ts, corr, payload)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Envelope) return false
        return v == other.v && id == other.id && from == other.from && to == other.to && type == other.type &&
            cap == other.cap && cls == other.cls && seq == other.seq && ts == other.ts && corr == other.corr &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int = id.hashCode()

    override fun toString(): String =
        "Envelope(v=$v, id=$id, from=$from, to=$to, type=$type, cap=$cap, cls=$cls, seq=$seq, ts=$ts, corr=$corr, payload=${payload.size}B)"

    /** The plugin namespace of [type]: `file.chunk` -> `file`. */
    val namespace: String get() = type.substringBefore('.')

    companion object {
        const val PROTOCOL_VERSION = 1
        val EMPTY = ByteArray(0)

        /** Reserved for core; plugins may not register these (message-envelope.md). */
        val RESERVED_NAMESPACES = setOf("session", "cap", "clock", "audit")
    }
}

enum class Platform { WINDOWS, ANDROID, LINUX, MACOS }

/** Privilege levels — 05-platform-android/privilege-provider.md. Desktop is always NONE. */
enum class Privilege { NONE, SHIZUKU, ROOT }

@Serializable
data class PluginDecl(
    val id: String,
    val version: Int,
    val sends: List<String>,
    val receives: List<String>,
    val requiresPrivilege: Privilege = Privilege.NONE,
)

/** Exchanged immediately after the secure handshake (message-envelope.md "Capability negotiation"). */
@Serializable
data class Hello(
    val protocolVersions: List<Int>,
    val nodeId: NodeId,
    val displayName: String,
    val platform: Platform,
    val appVersion: String,
    val plugins: List<PluginDecl>,
    /** UDP port for REALTIME datagrams (transport-specific, optional). */
    val udpPort: Int = 0,
    /** Ed25519 public key of the admin that manages this node, if any. */
    val adminKey: ByteArray? = null,
    /** True if this node holds `admin.grant`. */
    val isAdmin: Boolean = false,
    /** Current privilege level, so the peer UI can explain inactive plugins. */
    val privilege: Privilege = Privilege.NONE,
    /** MAC address for Wake-on-LAN, if known. */
    val mac: String? = null,
    /** True when this hello answers the peer's hello (hellos are request/response so a replaced link always re-syncs). */
    val reply: Boolean = false,
)
