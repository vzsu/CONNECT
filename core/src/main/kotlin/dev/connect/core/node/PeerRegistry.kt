package dev.connect.core.node

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.storage.Db
import dev.connect.core.transport.PeerAddress
import kotlinx.serialization.Serializable

@Serializable
data class PeerRecord(
    val nodeId: NodeId,
    val staticKey: ByteArray,
    val displayName: String,
    val platform: Platform,
    /** Ed25519 key of the admin that manages this peer (its own key if it is the admin). */
    val adminKey: ByteArray?,
    val isAdmin: Boolean,
    val lastAddress: PeerAddress?,
    val mac: String?,
    val pairedAt: Long,
    val lastSeen: Long?,
    val needsRepair: Boolean,
) {
    override fun equals(other: Any?) = other is PeerRecord && other.nodeId == nodeId && other.staticKey.contentEquals(staticKey)
    override fun hashCode() = nodeId.hashCode()
}

/** Paired peers (SQLite `peers`). Public keys only — private key material never leaves the SecretStore. */
class PeerRegistry(private val db: Db) {
    @Volatile private var cache: Map<NodeId, PeerRecord> = load()

    private fun load(): Map<NodeId, PeerRecord> = db.query(
        "SELECT node_id, static_key, display_name, platform, admin_key, is_admin, last_address, last_port, mac, paired_at, last_seen, needs_repair FROM peers",
    ) { r ->
        PeerRecord(
            nodeId = r.str(0)!!, staticKey = r.bytes(1)!!, displayName = r.str(2)!!, platform = Platform.valueOf(r.str(3)!!),
            adminKey = r.bytes(4), isAdmin = r.long(5) == 1L,
            lastAddress = r.str(6)?.let { h -> PeerAddress(h, r.long(7)?.toInt() ?: 0) },
            mac = r.str(8), pairedAt = r.long(9)!!, lastSeen = r.long(10), needsRepair = r.long(11) == 1L,
        )
    }.associateBy { it.nodeId }

    fun all(): List<PeerRecord> = cache.values.sortedBy { it.displayName }
    fun get(id: NodeId): PeerRecord? = cache[id]

    fun put(p: PeerRecord) {
        db.exec(
            """INSERT OR REPLACE INTO peers(node_id, static_key, display_name, platform, admin_key, is_admin, last_address, last_port, mac, paired_at, last_seen, needs_repair)
               VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
            p.nodeId, p.staticKey, p.displayName, p.platform.name, p.adminKey, p.isAdmin, p.lastAddress?.host, p.lastAddress?.port,
            p.mac, p.pairedAt, p.lastSeen, p.needsRepair,
        )
        cache = load()
    }

    fun update(id: NodeId, f: (PeerRecord) -> PeerRecord) { get(id)?.let { put(f(it)) } }

    fun remove(id: NodeId) { db.exec("DELETE FROM peers WHERE node_id=?", id); cache = load() }

    /** Resolve a user-typed device name: exact id, id prefix, or unambiguous name prefix (CLI design rules). */
    fun resolve(query: String): List<PeerRecord> {
        val q = query.lowercase()
        cache[query]?.let { return listOf(it) }
        val byId = cache.values.filter { it.nodeId.startsWith(q) }
        if (byId.isNotEmpty()) return byId
        val exact = cache.values.filter { it.displayName.lowercase() == q }
        if (exact.isNotEmpty()) return exact
        return cache.values.filter { p -> p.displayName.lowercase().split(' ', '-', '_').any { it.startsWith(q) } || p.displayName.lowercase().startsWith(q) }
    }
}
