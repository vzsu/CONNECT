package dev.connect.core

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.StreamClass
import dev.connect.core.node.Node
import dev.connect.core.plugin.CapabilityDenied
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import dev.connect.core.plugin.PluginHealth
import dev.connect.core.transport.LoopbackNetwork
import dev.connect.core.transport.PeerAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A plugin that throws on every message: it must take itself down, never its host. */
class ChaosPlugin : Plugin {
    override val decl = PluginDecl("test.chaos", 1, sends = listOf("test.chaos.msg"), receives = listOf("test.chaos.msg"))
    override val typeCaps = mapOf("test.chaos.msg" to "file.send")
    lateinit var ctx: PluginContext
    override suspend fun onStart(ctx: PluginContext) { this.ctx = ctx }
    override suspend fun onPeerUp(peer: PeerHandle) {}
    override suspend fun onPeerDown(peer: String, reason: DownReason) {}
    override suspend fun handle(peer: PeerHandle, env: Envelope) { error("boom") }
    override suspend fun onStop() {}
}

class PluginHostTest {
    private val nodes = mutableListOf<Node>()
    @AfterTest fun tearDown() = runBlocking { nodes.forEach { runCatching { it.stop() } } }

    private fun plugin(id: String, sends: List<String>, receives: List<String>, caps: Map<String, String>) = object : Plugin {
        override val decl = PluginDecl(id, 1, sends, receives)
        override val typeCaps = caps
        override suspend fun onStart(ctx: PluginContext) {}
        override suspend fun onPeerUp(peer: PeerHandle) {}
        override suspend fun onPeerDown(peer: String, reason: DownReason) {}
        override suspend fun handle(peer: PeerHandle, env: Envelope) {}
        override suspend fun onStop() {}
    }

    @Test fun `conflicting or illegal declarations fail at startup with a clear error`() {
        val net = LoopbackNetwork()
        val a = plugin("a", listOf("x.msg"), listOf("x.msg"), mapOf("x.msg" to "file.send"))
        val b = plugin("b", listOf("x.msg"), emptyList(), mapOf("x.msg" to "file.send"))
        val e1 = assertFails { testNode("n", net.join("n1"), plugins = listOf(a, b)) }
        assertTrue("conflict" in e1.message.orEmpty(), e1.message)
        assertFails {
            testNode("n", net.join("n2"), plugins = listOf(plugin("s", listOf("session.evil"), emptyList(), mapOf("session.evil" to "file.send"))))
        }
        assertFails {
            testNode("n", net.join("n3"), plugins = listOf(plugin("u", listOf("u.msg"), emptyList(), mapOf("u.msg" to "made.up"))))
        }
    }

    @Test fun `a crashing plugin is isolated and the node keeps working`() = runBlocking {
        val net = LoopbackNetwork()
        val pcKeys = dev.connect.core.session.crypto.KeyRing(dev.connect.core.session.crypto.InMemorySecretStore())
        val phoneKeys = dev.connect.core.session.crypto.KeyRing(dev.connect.core.session.crypto.InMemorySecretStore())
        val pcProbe = ProbePlugin(); val phoneProbe = ProbePlugin()
        val phoneChaos = ChaosPlugin(); val pcChaos = ChaosPlugin()
        val pc = testNode("pc", net.join(pcKeys.identity.nodeId), keys = pcKeys, plugins = listOf(pcProbe, pcChaos))
        val phone = testNode("phone", net.join(phoneKeys.identity.nodeId), keys = phoneKeys, platform = Platform.ANDROID,
            plugins = listOf(phoneProbe, phoneChaos))
        nodes += pc; nodes += phone
        pc.start(); phone.start()
        // Pair out-of-band (the XX ceremony is covered by NetSessionTest) and bring the simulated link up.
        val addr = PeerAddress("loopback", 1)
        pc.completePairing(phone.pairingInfo(), addr)
        phone.completePairing(pc.pairingInfo(), addr)
        net.connect(pc.selfId, phone.selfId)
        eventually(what = "loopback session") { pc.isConnected(phone.selfId) && phone.isConnected(pc.selfId) }
        eventually(what = "grants") { phone.checker.check(pc.selfId, phone.selfId, "file.send") is dev.connect.core.session.caps.Decision.Allow }

        repeat(3) {
            pcChaos.ctx.send(phone.selfId, pcChaos.ctx.envelope("test.chaos.msg", "file.send", StreamClass.CONTROL, byteArrayOf(), phone.selfId, null))
        }
        eventually(what = "chaos plugin marked failed") { phone.host.health("test.chaos") is PluginHealth.Failed }
        assertIs<PluginHealth.Ok>(phone.host.health("test.probe"))

        // The rest of the node still delivers.
        pcProbe.ctx.send(phone.selfId, pcProbe.ctx.envelope(pcProbe.sendType, pcProbe.cap, StreamClass.CONTROL, byteArrayOf(42), phone.selfId, null))
        val (from, env) = withTimeout(5000) { phoneProbe.received.receive() }
        assertEquals(pc.selfId, from); assertEquals(42, env.payload[0].toInt())

        // Restart brings it back.
        assertTrue(phone.host.restart("test.chaos"))
        assertIs<PluginHealth.Ok>(phone.host.health("test.chaos"))
        Unit
    }

    @Test fun `outbound sends without a grant are refused at the host`() = runBlocking {
        val net = LoopbackNetwork()
        val probe = ProbePlugin(cap = "screen.view") // off by default: no grant is ever issued for it
        val keys = dev.connect.core.session.crypto.KeyRing(dev.connect.core.session.crypto.InMemorySecretStore())
        val other = dev.connect.core.session.crypto.KeyRing(dev.connect.core.session.crypto.InMemorySecretStore())
        val pc = testNode("pc", net.join(keys.identity.nodeId), keys = keys, plugins = listOf(probe))
        val phone = testNode(
            "phone", net.join(other.identity.nodeId), keys = other, platform = Platform.ANDROID,
            plugins = listOf(ProbePlugin(cap = "screen.view")),
        )
        nodes += pc; nodes += phone
        pc.start(); phone.start()
        pc.completePairing(phone.pairingInfo(), PeerAddress("loopback", 1))
        phone.completePairing(pc.pairingInfo(), PeerAddress("loopback", 1))
        net.connect(pc.selfId, phone.selfId)
        eventually { pc.isConnected(phone.selfId) }
        assertFailsWith<CapabilityDenied> {
            probe.ctx.send(phone.selfId, probe.ctx.envelope(probe.sendType, "screen.view", StreamClass.CONTROL, byteArrayOf(), phone.selfId, null))
        }
        Unit
    }
}
