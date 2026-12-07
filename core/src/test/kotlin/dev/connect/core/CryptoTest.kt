package dev.connect.core

import dev.connect.core.session.crypto.DatagramCipher
import dev.connect.core.session.crypto.HandshakeFailed
import dev.connect.core.session.crypto.HandshakeIo
import dev.connect.core.session.crypto.HandshakeResult
import dev.connect.core.session.crypto.Identity
import dev.connect.core.session.crypto.NoiseHandshake
import dev.connect.core.session.crypto.StreamCipher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class CryptoTest {
    private fun pipe(): Pair<HandshakeIo, HandshakeIo> {
        val ab = Channel<ByteArray>(8); val ba = Channel<ByteArray>(8)
        return object : HandshakeIo { override suspend fun send(msg: ByteArray) = ab.send(msg); override suspend fun receive() = ba.receive() } to
            object : HandshakeIo { override suspend fun send(msg: ByteArray) = ba.send(msg); override suspend fun receive() = ab.receive() }
    }

    private suspend fun xx(a: Identity, b: Identity): Pair<HandshakeResult, HandshakeResult> = coroutineScope {
        val (ia, ib) = pipe()
        val ra = async { NoiseHandshake.xxInitiator(a, ia) }
        val rb = async { NoiseHandshake.xxResponder(b, ib) }
        ra.await() to rb.await()
    }

    @Test fun `XX gives both sides the same SAS and each other's identity`() = runBlocking {
        val a = Identity.generate(); val b = Identity.generate()
        val (ra, rb) = xx(a, b)
        assertEquals(ra.sas, rb.sas)
        assertEquals(6, ra.sas.length)
        assertEquals(b.nodeId, ra.remoteNodeId); assertEquals(a.nodeId, rb.remoteNodeId)
        assertContentEquals(ra.sendKey("control"), rb.recvKey("control"))
        assertContentEquals(rb.sendKey("udp"), ra.recvKey("udp"))
        // Channels are key-separated.
        assertNotEquals(ra.sendKey("control").toList(), ra.sendKey("bulk").toList())
    }

    @Test fun `a man in the middle shows different SAS on the two screens`() = runBlocking {
        val a = Identity.generate(); val b = Identity.generate(); val m = Identity.generate()
        val (aSide, _) = xx(a, m)
        val (_, bSide) = xx(m, b)
        assertNotEquals(aSide.sas, bSide.sas) // the humans see different digits and reject
    }

    @Test fun `IK reconnect works for trusted keys and fails for strangers`() = runBlocking {
        val a = Identity.generate(); val b = Identity.generate(); val stranger = Identity.generate()
        coroutineScope {
            val (ia, ib) = pipe()
            val ra = async { NoiseHandshake.ikInitiator(a, b.publicKey, ia) }
            val rb = async { NoiseHandshake.ikResponder(b, setOf(a.publicKey), ib) }
            assertEquals(a.nodeId, rb.await().remoteNodeId)
            assertEquals(b.nodeId, ra.await().remoteNodeId)
        }
        assertFailsWith<HandshakeFailed> {
            coroutineScope {
                val (ia, ib) = pipe()
                async { runCatching { NoiseHandshake.ikInitiator(stranger, b.publicKey, ia) } }
                NoiseHandshake.ikResponder(b, setOf(a.publicKey), ib)
            }
        }
        Unit
    }

    @Test fun `stream records detect tampering and datagrams reject replays`() {
        val k = ByteArray(32) { it.toByte() }
        val tx = StreamCipher(k); val rx = StreamCipher(k)
        val c1 = tx.seal("one".toByteArray()); val c2 = tx.seal("two".toByteArray())
        assertContentEquals("one".toByteArray(), rx.open(c1))
        c2[3] = (c2[3].toInt() xor 1).toByte()
        assertNull(rx.open(c2))

        val s = ByteArray(32) { 1 }; val r = ByteArray(32) { 2 }
        val alice = DatagramCipher(s, r); val bob = DatagramCipher(r, s)
        val hdr = ByteArray(8) { 7 }
        val p1 = alice.seal("hi".toByteArray(), hdr)
        assertContentEquals("hi".toByteArray(), bob.open(p1, 0, p1.size, 8))
        assertNull(bob.open(p1, 0, p1.size, 8), "replay must be rejected")
        val later = (0 until 100).map { alice.seal(byteArrayOf(it.toByte()), hdr) }
        assertContentEquals(byteArrayOf(99), bob.open(later[99], 0, later[99].size, 8))
        assertContentEquals(byteArrayOf(60), bob.open(later[60], 0, later[60].size, 8), "reordered within the window is fine")
        assertNull(bob.open(later[10], 0, later[10].size, 8), "older than the 64-packet window")
    }
}
