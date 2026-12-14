package dev.connect.plugins.media

import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.node.Node
import dev.connect.core.plugin.CapabilityDenied
import dev.connect.core.plugin.Logger
import dev.connect.core.plugin.PluginHealth
import dev.connect.core.session.caps.Capability
import dev.connect.core.session.caps.GrantMode
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.testNode
import dev.connect.core.transport.LoopbackNetwork
import dev.connect.core.transport.PeerAddress
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Two real nodes over the loopback transport: grants, direction, both-way control, artwork caching, privacy. */
class MediaPluginTest {
    private val nodes = mutableListOf<Node>()
    @AfterTest fun tearDown() = runBlocking { nodes.forEach { runCatching { it.stop() } } }

    /** Records every line at every level, so the privacy test can grep all of it. */
    private class CapturingLogger : Logger {
        val lines = ConcurrentLinkedQueue<String>()
        override fun debug(msg: String) { lines += "D $msg" }
        override fun info(msg: String) { lines += "I $msg" }
        override fun warn(msg: String, t: Throwable?) { lines += "W $msg ${t?.stackTraceToString().orEmpty()}" }
        override fun error(msg: String, t: Throwable?) { lines += "E $msg ${t?.stackTraceToString().orEmpty()}" }
    }

    private class Side(val node: Node, val source: ManualMediaSource, val media: MediaPlugin, val log: CapturingLogger) {
        val id get() = node.selfId
        fun view(): MediaViewJson = Json.decodeFromJsonElement(MediaViewJson.serializer(), media.state())
        fun remoteSessions() = view().sessions.filter { !it.local }
        fun inbound(type: String) = node.audit.recent(10_000).count { it.type == type && it.decision == "ALLOW" }
    }

    private fun side(net: LoopbackNetwork, name: String, platform: Platform): Side {
        val keys = KeyRing(InMemorySecretStore())
        val source = ManualMediaSource()
        val media = MediaPlugin(source)
        val log = CapturingLogger()
        val node = testNode(name, net.join(keys.identity.nodeId), keys = keys, platform = platform, plugins = listOf(media), log = log)
        nodes += node
        return Side(node, source, media, log)
    }

    private suspend fun pair(net: LoopbackNetwork, pc: Side, phone: Side) {
        pc.node.start(); phone.node.start()
        pc.node.completePairing(phone.node.pairingInfo(), PeerAddress("loopback", 1))
        phone.node.completePairing(pc.node.pairingInfo(), PeerAddress("loopback", 1))
        net.connect(pc.id, phone.id)
        eventually(what = "session") { pc.node.isConnected(phone.id) && phone.node.isConnected(pc.id) }
        eventually(what = "plugins see each other") { pc.view().peers.isNotEmpty() && phone.view().peers.isNotEmpty() }
    }

    /** Admin (the PC) lets [subject] see — and with [control], drive — what plays on [obj]. */
    private suspend fun share(pc: Side, subject: Side, obj: Side, control: Boolean = true) {
        pc.node.setGrant(subject.id, obj.id, MediaPlugin.READ, GrantMode.PERSISTENT)
        if (control) pc.node.setGrant(subject.id, obj.id, MediaPlugin.CONTROL, GrantMode.PERSISTENT)
    }

    private fun art(seed: Int) = Artwork(Random(seed).nextBytes(20_000))

    private fun song(id: String, title: String, artist: String, positionMs: Long = 42_000, playing: Boolean = true, art: Artwork? = null) =
        LocalSession(id, "com.spotify.music", "Spotify", title, artist, "Album of $title", positionMs, 215_000, playing, System.nanoTime(),
            artwork = art, canSeek = true, canNext = true, canPrev = true)

    private fun control(device: String, action: String, sessionId: String? = null) = JsonObject(
        buildMap {
            put("device", JsonPrimitive(device)); put("action", JsonPrimitive(action)); sessionId?.let { put("sessionId", JsonPrimitive(it)) }
        },
    )

    @Test fun `media is off for a newly paired device - nothing is sent, nothing is shown`() = runBlocking<Unit> {
        assertFalse(Capability.MEDIA_READ.defaultOn)
        assertFalse(Capability.MEDIA_CONTROL.defaultOn)
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        phone.source.sessions.value = listOf(song("s1", "Quiet Harbour", "The Lanterns"))
        pair(net, pc, phone)
        phone.source.sessions.value = listOf(song("s1", "Quiet Harbour", "The Lanterns", positionMs = 90_000))
        delay(1_500)
        assertTrue(pc.remoteSessions().isEmpty())
        assertEquals(0, pc.node.audit.recent(10_000).count { it.type.startsWith("media.") }, "the phone's host must not even send")
        assertFalse(pc.view().peers.single().read)
        assertFailsWith<CapabilityDenied> { pc.media.command("control", control(phone.id, "pause")) }
    }

    @Test fun `one grant shows the phone's music on the PC with artwork - and not the PC's on the phone`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pc.source.sessions.value = listOf(song("w1", "Desk Song", "PC Artist"))
        phone.source.sessions.value = listOf(song("s1", "Quiet Harbour", "The Lanterns", art = art(1)))
        pair(net, pc, phone)
        val t0 = System.nanoTime()
        share(pc, subject = pc, obj = phone, control = false)
        eventually(what = "phone's song on the PC") { pc.remoteSessions().any { it.title == "Quiet Harbour" && it.artworkReady } }
        println("grant → title and artwork on the PC: ${(System.nanoTime() - t0) / 1_000_000} ms")
        val row = pc.view().current!!
        assertEquals(phone.id, row.device)
        assertEquals("The Lanterns", row.artist)
        assertTrue(row.playing && !row.controllable)
        assertTrue(row.positionMs in 42_000..60_000, "extrapolated from 42 s: ${row.positionMs}")
        // Direction: PC may read the phone; the phone was granted nothing over the PC.
        delay(1_000)
        assertTrue(phone.remoteSessions().isEmpty())
        assertFalse(phone.view().peers.single().read)
        assertTrue(phone.view().peers.single().shared)
    }

    @Test fun `controls work both ways and each direction needs its own media control grant`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pc.source.sessions.value = listOf(song("w1", "Desk Song", "PC Artist"))
        phone.source.sessions.value = listOf(song("s1", "Quiet Harbour", "The Lanterns"))
        pair(net, pc, phone)
        share(pc, subject = pc, obj = phone)
        eventually(what = "phone's song on the PC") { pc.remoteSessions().isNotEmpty() }
        assertTrue(pc.view().current!!.controllable)
        pc.media.command("control", control(phone.id, "pause", "s1"))
        eventually(what = "pause reaches the phone") { phone.source.commands.any { it.second.action == MediaAction.PAUSE && it.first == "s1" } }
        assertFailsWith<CapabilityDenied> { phone.media.command("control", control(pc.id, "next")) }
        share(pc, subject = phone, obj = pc)
        eventually(what = "PC's song on the phone") { phone.remoteSessions().any { it.title == "Desk Song" && it.controllable } }
        phone.media.command("control", control(pc.id, "next"))
        eventually(what = "next reaches the PC") { pc.source.commands.any { it.second.action == MediaAction.NEXT } }
        phone.media.command("control", JsonObject(mapOf("device" to JsonPrimitive(pc.id), "action" to JsonPrimitive("seek"),
            "positionMs" to JsonPrimitive(100_000))))
        eventually(what = "seek reaches the PC") { pc.source.commands.any { it.second.action == MediaAction.SEEK && it.second.positionMs == 100_000L } }
        // Local control never touches the network.
        pc.media.command("control", JsonObject(mapOf("action" to JsonPrimitive("toggle"))))
        assertTrue(pc.source.commands.any { it.second.action == MediaAction.TOGGLE })
    }

    @Test fun `artwork crosses once per image - a second track from the same album sends no bytes`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone)
        share(pc, subject = pc, obj = phone, control = false)
        val cover = art(7)
        phone.source.sessions.value = listOf(song("s1", "Track One", "Band", art = cover))
        eventually(what = "track one with art") { pc.remoteSessions().any { it.title == "Track One" && it.artworkReady } }
        assertEquals(1, pc.inbound(MediaPlugin.ART))
        phone.source.sessions.value = listOf(song("s1", "Track Two", "Band", art = cover))
        eventually(what = "track two") { pc.remoteSessions().any { it.title == "Track Two" } }
        delay(500)
        assertEquals(1, pc.inbound(MediaPlugin.ART), "same cover, no bytes")
        assertEquals(1, phone.inbound(MediaPlugin.ART_REQ))
        phone.source.sessions.value = listOf(song("s1", "Other Album", "Band", art = art(8)))
        eventually(what = "new cover") { pc.remoteSessions().any { it.title == "Other Album" && it.artworkReady } }
        assertEquals(2, pc.inbound(MediaPlugin.ART))
        val fetched = pc.media.command("art", JsonObject(mapOf("hash" to JsonPrimitive(pc.view().current!!.artworkHash!!)))) as JsonObject
        assertEquals(java.util.Base64.getEncoder().encodeToString(art(8).bytes), (fetched["data"] as JsonPrimitive).content)
    }

    @Test fun `the playhead is not pushed on a timer - only a jump it could not predict is sent`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone)
        share(pc, subject = pc, obj = phone, control = false)
        val start = System.nanoTime()
        phone.source.sessions.value = listOf(song("s1", "Long Song", "Band", positionMs = 10_000).copy(anchorNanos = start))
        eventually(what = "first state") { pc.remoteSessions().isNotEmpty() }
        delay(500) // the grant makes both sides offer a state (sync reply and share-on-grant); let both land
        val first = pc.inbound(MediaPlugin.STATE)
        // The OS reports the same playback every 250 ms for 3 s, the playhead advancing with real time — no news.
        repeat(12) {
            delay(250)
            val now = System.nanoTime()
            phone.source.sessions.value = listOf(song("s1", "Long Song", "Band", positionMs = 10_000 + (now - start) / 1_000_000).copy(anchorNanos = now))
        }
        delay(500)
        assertEquals(first, pc.inbound(MediaPlugin.STATE), "no position pushes while nothing changed")
        // A seek is news.
        phone.source.sessions.value = listOf(song("s1", "Long Song", "Band", positionMs = 150_000).copy(anchorNanos = System.nanoTime()))
        eventually(what = "seek arrives") { pc.remoteSessions().single().positionMs >= 150_000 }
        assertEquals(first + 1, pc.inbound(MediaPlugin.STATE))
    }

    @Test fun `revoking media read takes the phone's music off the PC`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        phone.source.sessions.value = listOf(song("s1", "Quiet Harbour", "The Lanterns"))
        pair(net, pc, phone)
        share(pc, subject = pc, obj = phone)
        eventually(what = "shown") { pc.remoteSessions().isNotEmpty() }
        pc.node.revokeGrant(pc.id, phone.id, MediaPlugin.READ)
        eventually(what = "gone") { pc.remoteSessions().isEmpty() }
        val before = pc.node.audit.recent(10_000).count { it.type == MediaPlugin.STATE }
        phone.source.sessions.value = listOf(song("s1", "After Revoke", "The Lanterns"))
        delay(1_000)
        assertTrue(pc.remoteSessions().isEmpty())
        assertEquals(before, pc.node.audit.recent(10_000).count { it.type == MediaPlugin.STATE }, "the phone stopped sending")
    }

    @Test fun `a withdrawn OS permission degrades the plugin and tells the UI where to fix it`() = runBlocking<Unit> {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone)
        phone.source.status.value = SourceStatus.NeedsPermission("notification access is off", "notification_listener")
        eventually(what = "degraded") { phone.node.host.health(MediaPlugin.ID) is PluginHealth.Degraded }
        assertEquals("needs_permission", phone.view().source.status)
        assertEquals("notification_listener", phone.view().source.action)
        phone.source.status.value = SourceStatus.Ok
        eventually(what = "healthy again") { phone.node.host.health(MediaPlugin.ID) == PluginHealth.Ok }
    }

    @Test fun `nothing anyone listens to reaches the logs or the audit`() = runBlocking<Unit> {
        val secrets = listOf("Zebra Moonlight Xyzzy", "Quokka Harmonic Plugh", "Album of Zebra Moonlight Xyzzy", "Hidden Track Frobozz")
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pc.source.sessions.value = listOf(song("w1", "Hidden Track Frobozz", "Quokka Harmonic Plugh"))
        phone.source.sessions.value = listOf(song("s1", "Zebra Moonlight Xyzzy", "Quokka Harmonic Plugh", art = art(3)))
        pair(net, pc, phone)
        share(pc, subject = pc, obj = phone); share(pc, subject = phone, obj = pc)
        eventually(what = "both ways") { pc.remoteSessions().isNotEmpty() && phone.remoteSessions().isNotEmpty() }
        pc.media.command("control", control(phone.id, "next", "s1"))
        phone.media.command("control", control(pc.id, "pause", "w1"))
        eventually(what = "commands delivered") { phone.source.commands.isNotEmpty() && pc.source.commands.isNotEmpty() }
        val logs = pc.log.lines + phone.log.lines
        val audit = (pc.node.audit.recent(100_000) + phone.node.audit.recent(100_000)).map { "${it.type} ${it.cap} ${it.decision} ${it.detail}" }
        val hits = (logs + audit).filter { line -> secrets.any { line.contains(it, ignoreCase = true) } }
        println("privacy grep: ${logs.size} log lines, ${audit.size} audit rows, ${hits.size} matches for ${secrets.size} planted strings")
        assertTrue(logs.isNotEmpty() && audit.isNotEmpty(), "the grep must have something to search")
        assertEquals(emptyList(), hits)
    }
}
