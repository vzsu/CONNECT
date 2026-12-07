package dev.connect.core.session.caps

import dev.connect.core.envelope.NodeId
import dev.connect.core.storage.Db
import dev.connect.core.time.WallClock
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

sealed class Decision {
    data object Allow : Decision()
    data class NeedPrompt(val mode: GrantMode, val grant: Grant) : Decision()
    data class Deny(val reason: String) : Decision()
}

/**
 * Who is trusted to sign grants over a given object device. A grant over device O is honoured only if signed by
 * the admin that manages O (O itself if O is the admin).
 */
fun interface AdminKeyResolver {
    fun adminKeyFor(obj: NodeId): ByteArray?
}

/**
 * The checker. Called from exactly one place: the plugin host's dispatch and send paths (capability-model.md
 * "The single enforcement point"). No plugin calls this.
 */
class GrantChecker(
    private val store: GrantStore,
    private val admins: AdminKeyResolver,
    private val nowMs: () -> Long = WallClock::nowMs,
) {
    private val verified = ConcurrentHashMap<String, Boolean>() // grant id+sig → verified, avoids Ed25519 per message

    fun check(subject: NodeId, obj: NodeId, cap: String): Decision {
        if (!Capability.isKnown(cap)) return Decision.Deny("unknown capability $cap")
        val g = store.find(subject, obj, cap) ?: return Decision.Deny("no grant")
        // Expiry is re-checked at the moment of use — never rely on the sweeper alone.
        if (g.expired(nowMs())) return Decision.Deny("expired")
        val adminKey = admins.adminKeyFor(obj) ?: return Decision.Deny("no admin key for $obj")
        val cacheKey = g.id + ":" + adminKey.contentHashCode() + ":" + g.signature.contentHashCode()
        val ok = verified.getOrPut(cacheKey) { g.verify(adminKey) }
        if (!ok) return Decision.Deny("bad signature")
        return when (g.mode) {
            GrantMode.PERSISTENT -> Decision.Allow
            GrantMode.PER_SESSION, GrantMode.ASK_ONCE -> Decision.NeedPrompt(g.mode, g)
        }
    }

    @Volatile var generation = 0L
        private set

    fun invalidateCache() { verified.clear(); generation++ }
}

@Serializable
data class AuditEntry(
    val ts: Long,
    val peer: String,
    val type: String,
    val cap: String,
    val decision: String,
    val detail: String? = null,
    val count: Int = 1,
)

/**
 * Append-only audit log. Never logs payload contents. Realtime traffic is aggregated: one row per (peer, cap,
 * decision) per minute with a count, otherwise cursor movement would write 60 000 rows a minute.
 */
class AuditLog(private val db: Db, private val maxRows: Int = 100_000, private val nowMs: () -> Long = WallClock::nowMs) {
    private class Agg(var minute: Long, var count: Int, var type: String)
    private val aggregates = ConcurrentHashMap<String, Agg>()
    private var writesSinceTrim = 0

    fun record(peer: NodeId, type: String, cap: String, decision: String, detail: String? = null, realtime: Boolean = false) {
        val now = nowMs()
        if (realtime) {
            val minute = now / 60_000
            val key = "$peer|$cap|$decision"
            var flush: Pair<Agg, String>? = null
            val agg = aggregates.compute(key) { _, a ->
                when {
                    a == null -> Agg(minute, 1, type)
                    a.minute != minute -> { flush = Agg(a.minute, a.count, a.type) to key; Agg(minute, 1, type) }
                    else -> a.also { it.count++ }
                }
            }!!
            if (agg.count == 1) insert(now, peer, type, cap, decision, "aggregated", 1) // first in the minute: one row
            flush?.let { (old, _) -> updateLastAggregate(peer, cap, decision, old.count) }
            return
        }
        insert(now, peer, type, cap, decision, detail, 1)
    }

    /** Called periodically and on shutdown to persist in-progress aggregate counts. */
    fun flushAggregates() {
        aggregates.forEach { (key, a) ->
            val (peer, cap, decision) = key.split("|")
            updateLastAggregate(peer, cap, decision, a.count)
        }
    }

    private fun updateLastAggregate(peer: String, cap: String, decision: String, count: Int) {
        db.exec(
            """UPDATE audit SET count=? WHERE rowid = (SELECT MAX(rowid) FROM audit WHERE peer=? AND cap=? AND decision=? AND detail='aggregated')""",
            count, peer, cap, decision,
        )
    }

    private fun insert(ts: Long, peer: String, type: String, cap: String, decision: String, detail: String?, count: Int) {
        db.exec("INSERT INTO audit(ts, peer, type, cap, decision, detail, count) VALUES (?,?,?,?,?,?,?)",
            ts, peer, type, cap, decision, detail, count)
        if (++writesSinceTrim >= 1000) {
            writesSinceTrim = 0
            db.exec("DELETE FROM audit WHERE rowid <= (SELECT MAX(rowid) FROM audit) - ?", maxRows)
        }
    }

    fun recent(limit: Int = 100, sinceMs: Long = 0): List<AuditEntry> =
        db.query("SELECT ts, peer, type, cap, decision, detail, count FROM audit WHERE ts >= ? ORDER BY rowid DESC LIMIT ?",
            sinceMs, limit) { r ->
            AuditEntry(r.long(0)!!, r.str(1)!!, r.str(2)!!, r.str(3)!!, r.str(4)!!, r.str(5), r.long(6)!!.toInt())
        }

    fun rowCount(): Long = db.one("SELECT COUNT(*) FROM audit") { it.long(0) } ?: 0
}
