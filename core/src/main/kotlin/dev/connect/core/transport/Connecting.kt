package dev.connect.core.transport

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import kotlinx.serialization.Serializable

@Serializable
data class PeerAddress(val host: String, val port: Int) {
    override fun toString() = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        fun parse(s: String, defaultPort: Int): PeerAddress {
            val t = s.trim()
            if (t.startsWith("[")) {
                val host = t.substringAfter('[').substringBefore(']')
                val port = t.substringAfter("]:", "").toIntOrNull() ?: defaultPort
                return PeerAddress(host, port)
            }
            return if (t.count { it == ':' } == 1) PeerAddress(t.substringBefore(':'), t.substringAfter(':').toIntOrNull() ?: defaultPort)
            else PeerAddress(t, defaultPort)
        }
    }
}

/** What a node says about itself during pairing, before trust exists (sent inside the encrypted XX channel). */
@Serializable
data class PairingInfo(
    val nodeId: NodeId,
    val displayName: String,
    val platform: Platform,
    val isAdmin: Boolean,
    val adminKey: ByteArray?,
    val staticKey: ByteArray = ByteArray(0),
)

enum class KeyCheck { KNOWN, UNKNOWN, CHANGED, NEEDS_REPAIR }

/** A pairing in progress: both humans compare [sas] and confirm on both screens. */
interface PairingAttempt {
    val id: String
    val sas: String
    val peer: PairingInfo
    val initiator: Boolean
    val address: PeerAddress

    /** Local confirmation. Suspends until the peer also confirmed (true) or rejected / timed out (false). */
    suspend fun confirm(): Boolean
    suspend fun reject()
}

/** Callbacks the session layer gives a connection-oriented transport. */
interface SessionHooks {
    /** Static keys of every paired peer that may reconnect (IK responder trust set). */
    fun trustedKeys(): Set<ByteArray>
    fun checkKey(nodeId: NodeId, staticKey: ByteArray): KeyCheck
    fun localPairingInfo(): PairingInfo
    /** Responder side: a device wants to pair. The UI shows the SAS. */
    fun onIncomingPairing(attempt: PairingAttempt)
    /** Both sides confirmed: persist the peer before the link comes up. */
    fun onPaired(info: PairingInfo, address: PeerAddress)
    /** An authenticated session came up from/to this address (used to cache the last-known address). */
    fun onConnected(nodeId: NodeId, address: PeerAddress)
}

/** A transport that dials, listens and pairs — the socket transport. The loopback transport is pre-linked. */
interface ConnectingTransport : Transport {
    val listenPort: Int
    fun setHooks(hooks: SessionHooks)
    suspend fun start()
    suspend fun stop()

    /** IK reconnect to a paired peer. */
    suspend fun connect(peer: NodeId, staticKey: ByteArray, address: PeerAddress): Result<Unit>

    /** XX pairing with whatever listens at [address]. Returns once the SAS is known. */
    suspend fun pair(address: PeerAddress): PairingAttempt

    /** Reachability probe for [dev.connect.core.discovery.diagnoseLink]: can we open TCP to it at all? */
    suspend fun probe(address: PeerAddress, timeoutMs: Int = 1500): Boolean
}

class PairingRejected(msg: String) : Exception(msg)
