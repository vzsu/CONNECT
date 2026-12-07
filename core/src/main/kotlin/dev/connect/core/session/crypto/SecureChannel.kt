package dev.connect.core.session.crypto

import nl.sanderdijkhuis.noise.Handshake
import nl.sanderdijkhuis.noise.MessageType
import nl.sanderdijkhuis.noise.Payload
import nl.sanderdijkhuis.noise.Role
import nl.sanderdijkhuis.noise.Transport
import nl.sanderdijkhuis.noise.cryptography.PublicKey
import nl.sanderdijkhuis.noise.data.Data

/** Message pipe a handshake runs over (a TCP socket, an in-memory channel in tests...). */
interface HandshakeIo {
    suspend fun send(msg: ByteArray)
    suspend fun receive(): ByteArray
}

class HandshakeFailed(msg: String) : Exception(msg)

/** Thrown when a known node id presents a different static key — the signature of impersonation. */
class KeyChangedException(val nodeId: String) : Exception("Key changed for known node $nodeId — re-pair or remove. Refusing.")

/** Output of a completed Noise handshake. */
class HandshakeResult(
    val initiator: Boolean,
    val handshakeHash: ByteArray,
    val remoteStatic: ByteArray,
    private val i2r: ByteArray,
    private val r2i: ByteArray,
) {
    val remoteNodeId: String get() = Identity.nodeIdOf(remoteStatic)
    val sas: String get() = sas(handshakeHash)

    /** Per-channel, per-direction keys: never reuse one key+nonce space across the TCP and UDP channels. */
    fun sendKey(channel: String): ByteArray = Hashes.hkdf(if (initiator) i2r else r2i, "connect/$channel", salt = handshakeHash)
    fun recvKey(channel: String): ByteArray = Hashes.hkdf(if (initiator) r2i else i2r, "connect/$channel", salt = handshakeHash)
}

/**
 * Drives the vendored Noise state machine over a [HandshakeIo]. No handshake logic lives here — only the
 * alternation of write/read, which is fixed by the pattern.
 */
object NoiseHandshake {
    private val PROLOGUE = "CONNECT/1".toByteArray()

    suspend fun xxInitiator(id: Identity, io: HandshakeIo) =
        run(init(NoisePatterns.XX, Role.INITIATOR, id, null, emptySet(), trustAny = true), Role.INITIATOR, io)

    suspend fun xxResponder(id: Identity, io: HandshakeIo) =
        run(init(NoisePatterns.XX, Role.RESPONDER, id, null, emptySet(), trustAny = true), Role.RESPONDER, io)

    suspend fun ikInitiator(id: Identity, remoteStatic: ByteArray, io: HandshakeIo) =
        run(init(NoisePatterns.IK, Role.INITIATOR, id, remoteStatic, emptySet(), trustAny = false), Role.INITIATOR, io)

    /** [trusted]: static keys of every paired peer. An unknown key fails the handshake. */
    suspend fun ikResponder(id: Identity, trusted: Set<ByteArray>, io: HandshakeIo) =
        run(init(NoisePatterns.IK, Role.RESPONDER, id, null, trusted.map { PublicKey(Data(it)) }.toSet(), trustAny = false),
            Role.RESPONDER, io)

    private fun init(
        pattern: Handshake.Pattern, role: Role, id: Identity, remote: ByteArray?, trusted: Set<PublicKey>, trustAny: Boolean,
    ): Handshake = Handshake.initialize(
        cryptography = BcNoiseCryptography,
        pattern = pattern,
        role = role,
        prologue = Data(PROLOGUE + pattern.name.toByteArray()),
        localStaticKeyPair = id.keyPair,
        localEphemeralKeyPair = Identity.ephemeral(),
        remoteStaticKey = remote?.let { PublicKey(Data(it)) },
        trustedStaticKeys = trusted,
        trustAnyStaticKey = trustAny,
    ) ?: throw HandshakeFailed("cannot initialise ${pattern.name}")

    private suspend fun run(h0: Handshake, role: Role, io: HandshakeIo): HandshakeResult {
        var state: MessageType = h0
        var i = 0
        while (state is Handshake) {
            val weWrite = (i % 2 == 0) == (role == Role.INITIATOR)
            state = if (weWrite) {
                val st = state.writeMessage(Payload(Data.empty)) ?: throw HandshakeFailed("write failed at message $i")
                io.send(st.result.value)
                st.value
            } else {
                val msg = io.receive()
                state.readMessage(Data(msg))?.value ?: throw HandshakeFailed("message $i rejected (bad key, bad MAC or untrusted peer)")
            }
            i++
        }
        val t = state as Transport
        val remote = t.remoteStaticKey ?: throw HandshakeFailed("no remote static key")
        return HandshakeResult(
            initiator = role == Role.INITIATOR,
            handshakeHash = t.handshakeHash.data.value,
            remoteStatic = remote.data.value,
            i2r = t.initiatorCipherState.key!!.data.value,
            r2i = t.responderCipherState.key!!.data.value,
        )
    }
}

/** ChaCha20-Poly1305 with an implicit counter nonce, for ordered streams (TCP control / bulk). */
class StreamCipher(private val key: ByteArray) {
    private var n = 0L
    private val nonce = ByteArray(12)

    @Synchronized fun seal(pt: ByteArray): ByteArray { setNonce(n++); return Aead.seal(key, nonce.copyOf(), EMPTY, pt) }
    @Synchronized fun open(ct: ByteArray): ByteArray? { setNonce(n); return Aead.open(key, nonce.copyOf(), EMPTY, ct)?.also { n++ } }

    private fun setNonce(v: Long) { for (i in 0 until 8) nonce[4 + i] = (v ushr (8 * i)).toByte() }

    companion object { private val EMPTY = ByteArray(0) }
}

/**
 * ChaCha20-Poly1305 with an explicit 8-byte counter for unordered datagrams, plus a 64-entry sliding replay window
 * (the WireGuard approach). Wire: [counter:8][ciphertext].
 */
class DatagramCipher(private val sendKey: ByteArray, private val recvKey: ByteArray) {
    private val sendCounter = java.util.concurrent.atomic.AtomicLong()
    private var highest = -1L
    private var window = 0L

    fun seal(pt: ByteArray, header: ByteArray): ByteArray {
        val c = sendCounter.getAndIncrement()
        val nonce = ByteArray(12).also { for (i in 0 until 8) it[4 + i] = (c ushr (8 * i)).toByte() }
        val ct = Aead.seal(sendKey, nonce, header, pt)
        val out = ByteArray(header.size + 8 + ct.size)
        System.arraycopy(header, 0, out, 0, header.size)
        for (i in 0 until 8) out[header.size + i] = (c ushr (8 * i)).toByte()
        System.arraycopy(ct, 0, out, header.size + 8, ct.size)
        return out
    }

    fun open(packet: ByteArray, off: Int, len: Int, headerLen: Int): ByteArray? {
        if (len < headerLen + 8 + 16) return null
        var c = 0L
        for (i in 0 until 8) c = c or ((packet[off + headerLen + i].toLong() and 0xff) shl (8 * i))
        synchronized(this) { if (!fresh(c)) return null }
        val nonce = ByteArray(12).also { for (i in 0 until 8) it[4 + i] = (c ushr (8 * i)).toByte() }
        val header = packet.copyOfRange(off, off + headerLen)
        val ct = packet.copyOfRange(off + headerLen + 8, off + len)
        val pt = Aead.open(recvKey, nonce, header, ct) ?: return null
        synchronized(this) { if (!fresh(c)) return null; mark(c) }
        return pt
    }

    private fun fresh(c: Long): Boolean = when {
        c > highest -> true
        highest - c >= 64 -> false
        else -> (window and (1L shl (highest - c).toInt())) == 0L
    }

    private fun mark(c: Long) {
        if (c > highest) {
            val shift = c - highest
            window = if (shift >= 64) 1L else (window shl shift.toInt()) or 1L
            highest = c
        } else window = window or (1L shl (highest - c).toInt())
    }
}
