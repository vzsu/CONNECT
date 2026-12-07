package dev.connect.plugins.files

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.node.Node
import dev.connect.core.session.crypto.Blake3Stream
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.tempDir
import dev.connect.core.testNode
import dev.connect.core.transport.LinkProfile
import dev.connect.core.transport.LoopbackNetwork
import dev.connect.core.transport.PeerAddress
import dev.connect.core.transport.Transport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FilesPluginTest {
    private val nodes = mutableListOf<Node>()
    @AfterTest fun tearDown() = runBlocking { nodes.forEach { runCatching { it.stop() } } }

    private class Side(val node: Node, val files: FilesPlugin, val keys: KeyRing, val dir: Path, val inbox: Path)

    private fun side(net: LoopbackNetwork, name: String, platform: Platform, keys: KeyRing = KeyRing(InMemorySecretStore()),
        dir: Path = tempDir(name), wrap: (Transport) -> Transport = { it }): Side {
        val inbox = dir.resolve("inbox")
        val files = FilesPlugin({ DirectoryDestination(inbox) })
        val node = testNode(name, wrap(net.join(keys.identity.nodeId)), keys = keys, platform = platform, plugins = listOf(files), dir = dir)
        nodes += node
        return Side(node, files, keys, dir, inbox)
    }

    private suspend fun pair(net: LoopbackNetwork, a: Side, b: Side, profile: LinkProfile = LinkProfile(), start: Boolean = true) {
        if (start) { a.node.start(); b.node.start() }
        a.node.completePairing(b.node.pairingInfo(), PeerAddress("loopback", 1))
        b.node.completePairing(a.node.pairingInfo(), PeerAddress("loopback", 1))
        net.connect(a.node.selfId, b.node.selfId, profile)
        eventually(what = "session") { a.node.isConnected(b.node.selfId) && b.node.isConnected(a.node.selfId) }
        eventually(what = "file grants") {
            b.node.checker.check(a.node.selfId, b.node.selfId, "file.recv") is dev.connect.core.session.caps.Decision.Allow &&
                a.node.checker.check(b.node.selfId, a.node.selfId, "file.send") is dev.connect.core.session.caps.Decision.Allow
        }
    }

    private fun randomFile(dir: Path, name: String, size: Int, seed: Int = 1): Path {
        Files.createDirectories(dir)
        val p = dir.resolve(name)
        val r = Random(seed)
        Files.newOutputStream(p).use { o ->
            val buf = ByteArray(64 * 1024); var left = size
            while (left > 0) { r.nextBytes(buf); val n = minOf(left, buf.size); o.write(buf, 0, n); left -= n }
        }
        return p
    }

    private fun blake3(p: Path): ByteArray = Files.newInputStream(p).use { i ->
        val h = Blake3Stream(); val buf = ByteArray(1 shl 16); while (true) { val n = i.read(buf); if (n < 0) break; h.update(buf, 0, n) }; h.digest()
    }

    private fun Side.transfer(id: String) = files.transfers().firstOrNull { it.transferId == id }

    private suspend fun awaitComplete(s: Side, id: String, timeoutMs: Long = 60_000) =
        eventually(timeoutMs, "transfer $id complete on ${s.node.displayName}") { s.transfer(id)?.state == TransferState.COMPLETE }

    @Test fun `FastCDC boundaries are content defined and stable under insertion`() {
        val data = Random(5).nextBytes(12 * 1024 * 1024)
        val a = FastCdc.index(data.inputStream())
        val shifted = byteArrayOf(1, 2, 3) + data
        val b = FastCdc.index(shifted.inputStream())
        assertTrue(a.chunks in 4..40, "${a.chunks} chunks for 12 MB")
        (0 until a.chunks).forEach { assertTrue(a.chunkLength(it) <= FastCdc.MAX) }
        val ha = (0 until a.chunks).map { a.hash(it).toList() }.toSet()
        val hb = (0 until b.chunks).map { b.hash(it).toList() }.toSet()
        // An insertion at the front only changes the chunk(s) around it: most hashes are shared.
        assertTrue((ha intersect hb).size >= a.chunks - 2, "shared ${(ha intersect hb).size} of ${a.chunks}")
        assertEquals(data.size.toLong(), a.size)
    }

    @Test fun `filenames from the peer cannot escape the destination`() {
        assertEquals("passwd", Names.sanitize("../../etc/passwd"))
        assertEquals("evil.dll", Names.sanitize("..\\..\\Windows\\System32\\evil.dll"))
        assertEquals("_CON.txt", Names.sanitize("CON.txt"))
        assertEquals("unnamed", Names.sanitize(".."))
        assertEquals("a_b_c", Names.sanitize("a<b>c"))
        val d = DirectoryDestination(tempDir("dest"))
        val part = d.createPart("../../../../tmp/x", 10)
        assertTrue(Path.of(part.ref).startsWith(Path.of(d.description).toAbsolutePath()))
        part.close()
        assertFailsWith<java.io.IOException> { d.reopenPart("/etc/passwd") }
    }

    @Test fun `a file arrives intact and a second send of it is deduplicated`() = runBlocking {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone)
        val src = randomFile(pc.dir.resolve("out"), "holiday photos.zip", 9 * 1024 * 1024 + 123)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        awaitComplete(pc, t.transferId); awaitComplete(phone, t.transferId)
        val landed = Path.of(phone.transfer(t.transferId)!!.location!!)
        assertEquals("holiday photos.zip", landed.fileName.toString())
        assertContentEquals(blake3(src), blake3(landed))
        assertTrue(Files.list(phone.inbox).use { s -> s.noneMatch { it.toString().endsWith(".part") } })

        val bulkBefore = pc.node.transport.stats().peers[phone.node.selfId]!!.bulkBytesSent
        val again = pc.files.send(src.toString(), phone.node.selfId)
        awaitComplete(pc, again.transferId)
        val extra = pc.node.transport.stats().peers[phone.node.selfId]!!.bulkBytesSent - bulkBefore
        assertTrue(extra < 64 * 1024, "dedup sent $extra bulk bytes")
    }

    @Test fun `a send to a device that isn't paired is refused, not queued forever`() = runBlocking {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pc.node.start(); phone.node.start()
        val src = randomFile(pc.dir.resolve("out"), "a.bin", 1024)
        assertFailsWith<IllegalArgumentException> { pc.files.send(src.toString(), phone.node.selfId) }
        assertFailsWith<IllegalArgumentException> { pc.files.send(src.toString(), "pc") }
        assertTrue(pc.files.transfers().isEmpty(), "nothing queued")
        pair(net, pc, phone, start = false)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        awaitComplete(pc, t.transferId)
    }

    @Test fun `receiver killed mid-transfer resumes and the hash matches`() = runBlocking {
        val net = LoopbackNetwork()
        val slow = LinkProfile(meanLatencyMs = 2.0, bandwidthBps = 80_000_000L)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, slow)
        val size = 40 * 1024 * 1024
        val src = randomFile(pc.dir.resolve("out"), "big.bin", size, seed = 9)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        eventually(30_000, "half way") { (phone.transfer(t.transferId)?.bytes ?: 0) > size / 2 }

        // "App killed": the phone process goes away mid-transfer.
        phone.node.stop(); nodes.remove(phone.node); net.cut(pc.node.selfId, phone.node.selfId)
        eventually(what = "pc sees the phone gone") { !pc.node.isConnected(phone.node.selfId) }
        assertEquals(TransferState.WAITING, pc.transfer(t.transferId)!!.state)

        val phone2 = side(net, "phone", Platform.ANDROID, keys = phone.keys, dir = phone.dir)
        phone2.node.start()
        net.connect(pc.node.selfId, phone2.node.selfId, slow)
        awaitComplete(phone2, t.transferId, 90_000); awaitComplete(pc, t.transferId)
        assertContentEquals(blake3(src), blake3(Path.of(phone2.transfer(t.transferId)!!.location!!)))
        val sent = pc.node.transport.stats().peers[phone2.node.selfId]?.bulkBytesSent ?: 0
        println("resume after receiver kill: bulk bytes on the new link ${sent / 1_000_000} MB of ${size / 1_000_000} MB")
        assertTrue(sent < size * 0.75, "resume re-sent $sent of $size bytes")
    }

    @Test fun `sender killed mid-transfer resumes from the receiver's manifest`() = runBlocking {
        val net = LoopbackNetwork()
        val slow = LinkProfile(meanLatencyMs = 2.0, bandwidthBps = 80_000_000L)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, slow)
        val size = 40 * 1024 * 1024
        val src = randomFile(pc.dir.resolve("out"), "video.mp4", size, seed = 11)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        eventually(30_000, "half way") { (phone.transfer(t.transferId)?.bytes ?: 0) > size / 2 }

        pc.node.stop(); nodes.remove(pc.node); net.cut(pc.node.selfId, phone.node.selfId)
        eventually(what = "phone sees the pc gone") { !phone.node.isConnected(pc.node.selfId) }
        val pc2 = side(net, "pc", Platform.WINDOWS, keys = pc.keys, dir = pc.dir)
        pc2.node.start()
        net.connect(pc2.node.selfId, phone.node.selfId, slow)
        awaitComplete(pc2, t.transferId, 90_000); awaitComplete(phone, t.transferId)
        assertContentEquals(blake3(src), blake3(Path.of(phone.transfer(t.transferId)!!.location!!)))
        val sent = pc2.node.transport.stats().peers[phone.node.selfId]?.bulkBytesSent ?: 0
        assertTrue(sent < size * 0.75, "resume re-sent $sent of $size bytes")
    }

    @Test fun `a chunk corrupted in flight is detected and re-requested`() = runBlocking {
        val net = LoopbackNetwork()
        val corruptOnce = AtomicBoolean(true)
        val pc = side(net, "pc", Platform.WINDOWS)
        val phone = side(net, "phone", Platform.ANDROID, wrap = { inner -> CorruptingTransport(inner, corruptOnce) })
        pair(net, pc, phone)
        val src = randomFile(pc.dir.resolve("out"), "doc.pdf", 3 * 1024 * 1024, seed = 3)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        awaitComplete(phone, t.transferId); awaitComplete(pc, t.transferId)
        assertTrue(!corruptOnce.get(), "a chunk was corrupted")
        assertContentEquals(blake3(src), blake3(Path.of(phone.transfer(t.transferId)!!.location!!)))
    }

    @Test fun `queued files complete in queue order`() = runBlocking {
        val net = LoopbackNetwork()
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone)
        val ids = (0 until 60).map { i ->
            val f = randomFile(pc.dir.resolve("many"), "f$i.txt", 1000 + i, seed = i)
            pc.files.send(f.toString(), phone.node.selfId).transferId
        }
        eventually(60_000, "all complete") { ids.all { phone.transfer(it)?.state == TransferState.COMPLETE } }
        // transfers() is newest first; reversed, it must be the queue order.
        val order = phone.files.transfers().filter { it.transferId in ids }.reversed().map { it.transferId }
        assertEquals(ids, order)
        assertEquals(60, Files.list(phone.inbox).use { it.count() }.toInt())
    }
}

/** Flips one byte in the first `file.chunk` that arrives — corruption in flight the AEAD would normally prevent. */
private class CorruptingTransport(private val inner: Transport, private val armed: AtomicBoolean) : Transport by inner {
    override val incomingBulk: Flow<Pair<NodeId, Envelope>> = inner.incomingBulk.map { (peer, env) ->
        if (env.type == FilesPlugin.CHUNK && env.payload.size > 1000 && armed.compareAndSet(true, false)) {
            val p = env.payload.copyOf(); p[p.size - 1] = (p[p.size - 1].toInt() xor 0x5a).toByte()
            peer to env.copy(payload = p)
        } else peer to env
    }
}
