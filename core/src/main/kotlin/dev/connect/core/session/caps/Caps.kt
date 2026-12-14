package dev.connect.core.session.caps

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Ulid
import dev.connect.core.session.crypto.SigningKey
import dev.connect.core.storage.Db
import dev.connect.core.time.WallClock
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

enum class GrantMode {
    /** Applies silently every time. */
    PERSISTENT,
    /** Prompts once per connection session, then silent. */
    PER_SESSION,
    /** Prompts on every single use (one logical operation = one `corr`). */
    ASK_ONCE,
}

enum class Risk { LOW, MEDIUM, HIGH, CRITICAL }

/**
 * The capability catalogue — capability-model.md. The single source of truth for cap names.
 *
 * Direction: a capability is expressed from the perspective of the device it is granted **over** (the object).
 * `file.recv` granted to the laptop (subject) over the tablet (object) = the laptop may send files to the tablet.
 */
enum class Capability(
    val wire: String,
    val defaultMode: GrantMode,
    val risk: Risk,
    /** Granted automatically when two devices pair. High-risk privacy caps default off (notifications-media-calls.md). */
    val defaultOn: Boolean,
    val description: String,
) {
    SESSION_PAIR("session.pair", GrantMode.PERSISTENT, Risk.LOW, false, "Establish trust at all"),
    FILE_RECV("file.recv", GrantMode.PERSISTENT, Risk.LOW, true, "Send files to this device"),
    FILE_SEND("file.send", GrantMode.PERSISTENT, Risk.LOW, true, "Accept files from this device"),
    CLIP_READ("clip.read", GrantMode.PERSISTENT, Risk.MEDIUM, true, "Read this device's clipboard"),
    CLIP_WRITE("clip.write", GrantMode.PERSISTENT, Risk.LOW, true, "Set this device's clipboard"),
    CLIP_HISTORY("clip.history", GrantMode.PER_SESSION, Risk.HIGH, true, "Read this device's clipboard history"),
    INPUT_INJECT("input.inject", GrantMode.PERSISTENT, Risk.HIGH, true, "Drive this device's cursor/keyboard"),
    INPUT_CAPTURE("input.capture", GrantMode.PERSISTENT, Risk.MEDIUM, true, "Take input from this device's peripherals"),
    SCREEN_VIEW("screen.view", GrantMode.PER_SESSION, Risk.HIGH, false, "Mirror this device's screen"),
    NOTIF_READ("notif.read", GrantMode.PERSISTENT, Risk.HIGH, false, "Mirror this device's notifications"),
    NOTIF_ACT("notif.act", GrantMode.PERSISTENT, Risk.MEDIUM, false, "Trigger notification actions"),
    // notifications-media-calls.md "Shared concerns": persistent, but off for a newly paired device — pairing a
    // friend's phone must not start streaming what they listen to. One tap in the Island turns it on.
    MEDIA_READ("media.read", GrantMode.PERSISTENT, Risk.LOW, false, "See what's playing"),
    MEDIA_CONTROL("media.control", GrantMode.PERSISTENT, Risk.LOW, false, "Play/pause/skip"),
    CALL_READ("call.read", GrantMode.PERSISTENT, Risk.MEDIUM, false, "See incoming calls"),
    CALL_ACT("call.act", GrantMode.PERSISTENT, Risk.MEDIUM, false, "Answer/reject"),
    CAMERA_USE("camera.use", GrantMode.PER_SESSION, Risk.HIGH, false, "Use this device's camera"),
    MIC_USE("mic.use", GrantMode.PER_SESSION, Risk.HIGH, false, "Use this device's microphone"),
    SENSOR_READ("sensor.read", GrantMode.PER_SESSION, Risk.HIGH, false, "GPS / IMU / magnetometer"),
    MIDI_USE("midi.use", GrantMode.PERSISTENT, Risk.LOW, false, "Attached MIDI device"),
    SERIAL_USE("serial.use", GrantMode.PER_SESSION, Risk.MEDIUM, false, "Attached serial device"),
    FLEET_READ("fleet.read", GrantMode.PERSISTENT, Risk.LOW, true, "Battery/storage/thermal state"),
    ADMIN_GRANT("admin.grant", GrantMode.PERSISTENT, Risk.CRITICAL, false, "Issue and revoke grants"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun of(wire: String): Capability? = byWire[wire]
        fun isKnown(wire: String) = wire in byWire

        /** Caps that make sense in the matrix UI (not the implicit/admin ones). */
        val grantable: List<Capability> = entries.filter { it != SESSION_PAIR && it != ADMIN_GRANT }
    }
}

/** A signed capability grant (capability-model.md "The grant record"). */
@Serializable
data class Grant(
    val id: String,
    /** Who may act. */
    val subject: NodeId,
    /** On which device. Named `object_` in the spec. */
    val obj: NodeId,
    val cap: String,
    val mode: GrantMode,
    val issuedAt: Long,
    val expiresAt: Long?,
    val issuedBy: NodeId,
    val signature: ByteArray = ByteArray(0),
) {
    /**
     * Canonical encoding for signing — fixed field order, length-prefixed UTF-8, big-endian integers.
     * Never the CBOR form: CBOR is for transport, this is for signatures.
     */
    fun canonical(): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { o ->
            fun str(s: String) { val b = s.toByteArray(Charsets.UTF_8); o.writeInt(b.size); o.write(b) }
            str("connect-grant-v1"); str(id); str(subject); str(obj); str(cap); str(mode.name)
            o.writeLong(issuedAt)
            o.writeBoolean(expiresAt != null); o.writeLong(expiresAt ?: 0L)
            str(issuedBy)
        }
        return bos.toByteArray()
    }

    fun signedWith(key: SigningKey) = copy(signature = key.sign(canonical()))
    fun verify(adminPublicKey: ByteArray) = SigningKey.verify(adminPublicKey, canonical(), signature)
    fun expired(nowMs: Long) = expiresAt != null && nowMs >= expiresAt

    override fun equals(other: Any?) = other is Grant && other.id == id && other.signature.contentEquals(signature)
    override fun hashCode() = id.hashCode()

    companion object {
        fun issue(subject: NodeId, obj: NodeId, cap: String, mode: GrantMode, issuedBy: NodeId, key: SigningKey,
            nowMs: Long = WallClock.nowMs(), ttlMs: Long? = null) =
            Grant(Ulid.next(), subject, obj, cap, mode, nowMs, ttlMs?.let { nowMs + it }, issuedBy).signedWith(key)
    }
}

/**
 * SQLite grant store (`caps` table). Grants are signed records — never TOML.
 *
 * `find` runs on every dispatched message (and once per grantable capability when a peer handle is built), so it is
 * read-through cached. Every write goes through this class and clears the cache, so a revocation is visible to the
 * very next check. Expiry is not cached state: the checker compares `expiresAt` with the clock at each use.
 */
class GrantStore(private val db: Db) {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<Grant>>()
    private val lock = Any()
    @Volatile private var generation = 0L

    /** Bumped by every write; lets callers cache what they derive from grants. */
    val writeGeneration: Long get() = generation

    private inline fun <T> write(block: () -> T): T {
        val r = block()
        synchronized(lock) { generation++; cache.clear() }
        return r
    }

    fun put(g: Grant) = write {
        db.exec(
            """INSERT OR REPLACE INTO caps(id, subject, object, cap, mode, issued_at, expires_at, issued_by, signature)
               VALUES (?,?,?,?,?,?,?,?,?)""",
            g.id, g.subject, g.obj, g.cap, g.mode.name, g.issuedAt, g.expiresAt, g.issuedBy, g.signature,
        )
    }

    fun find(subject: NodeId, obj: NodeId, cap: String): Grant? {
        val key = "$subject|$obj|$cap"
        cache[key]?.let { return it.orElse(null) }
        val gen = generation
        val g = db.one("SELECT id, subject, object, cap, mode, issued_at, expires_at, issued_by, signature FROM caps WHERE subject=? AND object=? AND cap=?",
            subject, obj, cap, map = ::row)
        // A write that raced this read bumped the generation: don't cache what may already be stale.
        synchronized(lock) { if (generation == gen) cache[key] = java.util.Optional.ofNullable(g) }
        return g
    }

    fun all(): List<Grant> =
        db.query("SELECT id, subject, object, cap, mode, issued_at, expires_at, issued_by, signature FROM caps", map = ::row)

    fun involving(node: NodeId): List<Grant> =
        db.query("SELECT id, subject, object, cap, mode, issued_at, expires_at, issued_by, signature FROM caps WHERE subject=? OR object=?",
            node, node, map = ::row)

    fun delete(subject: NodeId, obj: NodeId, cap: String) =
        write { db.exec("DELETE FROM caps WHERE subject=? AND object=? AND cap=?", subject, obj, cap) }

    fun deleteInvolving(node: NodeId) = write { db.exec("DELETE FROM caps WHERE subject=? OR object=?", node, node) }
    fun deleteAll() = write { db.exec("DELETE FROM caps") }

    fun expired(nowMs: Long): List<Grant> =
        db.query(
            "SELECT id, subject, object, cap, mode, issued_at, expires_at, issued_by, signature FROM caps " +
                "WHERE expires_at IS NOT NULL AND expires_at <= ?",
            nowMs, map = ::row)

    fun deleteById(id: String) = write { db.exec("DELETE FROM caps WHERE id=?", id) }

    private fun row(r: dev.connect.core.storage.Row) = Grant(
        id = r.str(0)!!, subject = r.str(1)!!, obj = r.str(2)!!, cap = r.str(3)!!, mode = GrantMode.valueOf(r.str(4)!!),
        issuedAt = r.long(5)!!, expiresAt = r.long(6), issuedBy = r.str(7)!!, signature = r.bytes(8)!!,
    )
}
