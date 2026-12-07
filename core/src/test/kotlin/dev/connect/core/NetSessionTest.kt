package dev.connect.core

import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.StreamClass
import dev.connect.core.node.Node
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.session.caps.Decision
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.transport.PeerAddress
import dev.connect.core.transport.net.NetTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two full nodes over real TCP/UDP sockets on this machine — the path a phone and a PC take on a LAN: XX pairing with
 * matching SAS on both screens, IK reconnect after a restart, grants synced from the admin, all three stream classes.
 */
class NetSessionTest {
    private val running = mutableListOf<Node>()

    private class Side(val node: Node, val transport: NetTransport, val probe: ProbePlugin, val keys: KeyRing, val dir: Path)

    private fun side(name: String, platform: Platform, keys: KeyRing = KeyRing(InMemorySecretStore()), dir: Path = tempDir(name)): Side {
        val t = NetTransport(keys.identity, preferredPort = 0, log = ConsoleLogger.named("$name/net"))
        val probe = ProbePlugin()
        val node = testNode(name, t, keys = keys, platform = platform, plugins = listOf(probe), dir = dir)
        running += node
        return Side(node, t, probe, keys, dir)
    }

    @AfterTest fun tearDown() = runBlocking { running.forEach { runCatching { it.stop() } } }

    private suspend fun pairUp(pc: Side, phone: Side) {
        val attempt = pc.node.pair(PeerAddress("127.0.0.1", phone.transport.listenPort))
        eventually(what = "incoming pairing on the phone") { phone.node.pendingPairings().isNotEmpty() }
        val incoming = phone.node.pendingPairings().single()
        // The whole point of the SAS: both screens show the same six digits.
        assertEquals(attempt.sas, incoming.sas)
        assertEquals(6, attempt.sas.length)
        assertEquals(pc.node.selfId, incoming.peer.nodeId)
        assertEquals(phone.node.selfId, attempt.peer.nodeId)
        val a = pc.node.scope.async { pc.node.confirmPairing(attempt.id) }
        val b = phone.node.scope.async { phone.node.confirmPairing(incoming.id) }
        assertTrue(a.await(), "PC side pairing")
        assertTrue(b.await(), "phone side pairing")
    }

    private suspend fun awaitSession(x: Side, y: Side) = eventually(15_000, "session ${x.node.displayName}<->${y.node.displayName}") {
        x.node.isConnected(y.node.selfId) && y.node.isConnected(x.node.selfId)
    }

    private suspend fun awaitGrant(on: Side, subject: String, cap: String) = eventually(what = "grant $cap") {
        on.node.checker.check(subject, on.node.selfId, cap) is Decision.Allow
    }

    private suspend fun roundTrip(from: Side, to: Side, cls: StreamClass, payload: ByteArray) {
        val ctx = from.probe.ctx
        from.node.scope.async {
            ctx.send(to.node.selfId, ctx.envelope(from.probe.sendType, from.probe.cap, cls, payload, to.node.selfId, null))
        }.await()
        val (who, env) = withTimeout(10_000) { to.probe.received.receive() }
        assertEquals(from.node.selfId, who)
        assertEquals(cls, env.cls)
        assertContentEquals(payload, env.payload)
    }

    @Test
    fun `pair with matching SAS, then exchange every stream class over real sockets`() = runBlocking {
        val pc = side("pc", Platform.WINDOWS)
        val phone = side("phone", Platform.ANDROID)
        pc.node.start(); phone.node.start()

        pairUp(pc, phone)
        awaitSession(pc, phone)
        assertTrue(pc.node.isAdmin)
        assertFalse(phone.node.isAdmin)

        // Admin-issued default grants reached the member and verify against the pinned admin key.
        awaitGrant(phone, pc.node.selfId, "clip.write")
        awaitGrant(pc, phone.node.selfId, "clip.write")

        roundTrip(pc, phone, StreamClass.CONTROL, "hello phone".encodeToByteArray())
        roundTrip(phone, pc, StreamClass.CONTROL, "hello pc".encodeToByteArray())
        // Bulk: 3 MB in 64 KB slices over the paced second connection, reassembled intact.
        val big = ByteArray(3 * 1024 * 1024) { (it * 31 + 7).toByte() }
        roundTrip(phone, pc, StreamClass.BULK, big)
        roundTrip(pc, phone, StreamClass.BULK, big)

        // Realtime goes over UDP once the datagram path is verified (it falls back to control before that).
        eventually(what = "UDP verified") { pc.transport.stats().peers[phone.node.selfId]?.datagramsAvailable == true }
        roundTrip(pc, phone, StreamClass.REALTIME, byteArrayOf(1, 2, 3))
        roundTrip(phone, pc, StreamClass.REALTIME, byteArrayOf(4, 5, 6))
        assertTrue(phone.transport.stats().peers[pc.node.selfId]!!.realtimeSent > 0)

        // Both directions report link stats the HUD can show.
        assertTrue(pc.transport.stats().peers[phone.node.selfId]!!.rttMicros > 0)
    }

    @Test
    fun `a restarted phone reconnects by itself with IK, and no stranger can`() = runBlocking {
        val pc = side("pc", Platform.WINDOWS)
        val phone = side("phone", Platform.ANDROID)
        pc.node.start(); phone.node.start()
        pairUp(pc, phone)
        awaitSession(pc, phone)

        // Kill the phone (app swiped away / process death) and bring it back on a new port with the same identity.
        phone.node.stop(); running.remove(phone.node)
        eventually(what = "PC notices the phone left") { !pc.node.isConnected(phone.node.selfId) }
        val phone2 = side("phone", Platform.ANDROID, keys = phone.keys, dir = phone.dir)
        assertEquals(phone.node.selfId, phone2.node.selfId)
        phone2.node.start()
        awaitSession(pc, phone2)
        awaitGrant(phone2, pc.node.selfId, "clip.write")
        roundTrip(pc, phone2, StreamClass.CONTROL, "welcome back".encodeToByteArray())

        // A device that never paired cannot open a session: IK fails because its key is not trusted.
        val stranger = side("stranger", Platform.ANDROID)
        stranger.node.start()
        val r = stranger.transport.connect(pc.node.selfId, pc.keys.identity.publicKey, PeerAddress("127.0.0.1", pc.transport.listenPort))
        assertTrue(r.isFailure, "stranger must be refused")
        assertFalse(pc.node.isConnected(stranger.node.selfId))
    }

    @Test
    fun `rejecting the SAS pairs nothing`() = runBlocking {
        val pc = side("pc", Platform.WINDOWS)
        val phone = side("phone", Platform.ANDROID)
        pc.node.start(); phone.node.start()
        val attempt = pc.node.pair(PeerAddress("127.0.0.1", phone.transport.listenPort))
        eventually { phone.node.pendingPairings().isNotEmpty() }
        val incoming = phone.node.pendingPairings().single()
        val a = pc.node.scope.async { pc.node.confirmPairing(attempt.id) }
        phone.node.rejectPairing(incoming.id)
        assertFalse(a.await())
        assertTrue(pc.node.peers.all().isEmpty())
        assertTrue(phone.node.peers.all().isEmpty())
    }

    @Test
    fun `both sides dialling at once converges on one session`() = runBlocking {
        val pc = side("pc", Platform.WINDOWS)
        val phone = side("phone", Platform.ANDROID)
        pc.node.start(); phone.node.start()
        pairUp(pc, phone) // both dialers start immediately after pairing: a simultaneous open by construction
        awaitSession(pc, phone)
        repeat(3) { i -> roundTrip(pc, phone, StreamClass.CONTROL, byteArrayOf(i.toByte())) }
        assertEquals(setOf(phone.node.selfId), pc.transport.links.value)
        assertEquals(setOf(pc.node.selfId), phone.transport.links.value)
    }
}
