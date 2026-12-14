package dev.connect.plugins.files

import dev.connect.core.ProbePlugin
import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.RealtimeFilter
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Ulid
import dev.connect.core.eventually
import dev.connect.core.node.Node
import dev.connect.core.session.caps.Decision
import dev.connect.core.session.caps.GrantMode
import dev.connect.core.session.crypto.Blake3Stream
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.tempDir
import dev.connect.core.testNode
import dev.connect.core.time.WallClock
import dev.connect.core.transport.LinkProfile
import dev.connect.core.transport.LinkProfiles
import dev.connect.core.transport.LoopbackNetwork
import dev.connect.core.transport.PeerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 09-testing/strategy.md "Chaos scenarios" and network-chaos.md: the twelve, on loopback, with the property that must
 * hold under all of them — **no scenario may leave the system in a state that requires manual repair**.
 *
 * | #  | Scenario         | Where                                                                        |
 * |----|------------------|------------------------------------------------------------------------------|
 * | 1  | FLAKY_WIFI       | here                                                                         |
 * | 2  | BRIEF_DROP       | here                                                                         |
 * | 3  | LONG_DROP        | here (30 s by default; `-Dconnect.chaos.longDropMs=120000` for the full run) |
 * | 4  | SENDER_DEATH     | FilesPluginTest "sender killed mid-transfer resumes…"                        |
 * | 5  | RECEIVER_DEATH   | FilesPluginTest "receiver killed mid-transfer resumes…"; PhoneToPcTest       |
 * | 6  | SLOW_LINK        | here                                                                         |
 * | 7  | ASYMMETRIC       | here                                                                         |
 * | 8  | REORDER          | here                                                                         |
 * | 9  | CAP_REVOKED      | here                                                                         |
 * | 10 | PRIVILEGE_LOST   | Phase 2 — there is no privilege provider or input injection yet              |
 * | 11 | DISK_FULL        | here                                                                         |
 * | 12 | CLOCK_JUMP       | here                                                                         |
 *
 * Loopback is approximate (network-chaos.md "Two levels"); the real-link runs are on the hardware checklist.
 */
class ChaosTest {
    private val nodes = mutableListOf<Node>()

    @AfterTest fun tearDown() = runBlocking {
        WallClock.skewMs = 0
        nodes.forEach { runCatching { it.stop() } }
    }

    // ------------------------------------------------------------------ rig

    private class Side(
        val node: Node, val files: FilesPlugin, val keys: KeyRing, val dir: Path, val inbox: Path,
        /** CONTROL-class probe: one-way delivery latency (same JVM, so System.nanoTime is a shared clock). */
        val ctl: ProbePlugin,
        /** REALTIME-class probe: what survives the realtime filter, in what order. */
        val rt: ProbePlugin,
    )

    private fun side(
        net: LoopbackNetwork, name: String, platform: Platform, keys: KeyRing = KeyRing(InMemorySecretStore()),
        dir: Path = tempDir(name), destination: (Path) -> Destination = { DirectoryDestination(it) },
    ): Side {
        val inbox = dir.resolve("inbox")
        val files = FilesPlugin({ destination(inbox) })
        val ctl = ProbePlugin("test.ctl", "test.ctl.msg", "fleet.read")
        // Any default-on persistent cap will do; input.inject is the one real REALTIME traffic (input.move) rides on.
        val rt = ProbePlugin("test.rt", "test.rt.tick", "input.inject")
        val node = testNode(name, net.join(keys.identity.nodeId), keys = keys, platform = platform, plugins = listOf(files, ctl, rt), dir = dir)
        nodes += node
        return Side(node, files, keys, dir, inbox, ctl, rt)
    }

    private suspend fun pair(net: LoopbackNetwork, a: Side, b: Side, ab: LinkProfile = LinkProfile(), ba: LinkProfile = ab) {
        a.node.start(); b.node.start()
        a.node.completePairing(b.node.pairingInfo(), PeerAddress("loopback", 1))
        b.node.completePairing(a.node.pairingInfo(), PeerAddress("loopback", 1))
        net.connect(a.node.selfId, b.node.selfId, ab, ba)
        awaitSession(a, b)
        eventually(15_000, "file grants") {
            b.node.checker.check(a.node.selfId, b.node.selfId, "file.recv") is Decision.Allow &&
                a.node.checker.check(b.node.selfId, a.node.selfId, "file.recv") is Decision.Allow
        }
    }

    private suspend fun awaitSession(a: Side, b: Side, timeoutMs: Long = 15_000) =
        eventually(timeoutMs, "session ${a.node.displayName}↔${b.node.displayName}") { a.node.isConnected(b.node.selfId) && b.node.isConnected(a.node.selfId) }

    private fun randomFile(dir: Path, name: String, size: Int, seed: Int): Path {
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

    private suspend fun awaitState(s: Side, id: String, state: TransferState, timeoutMs: Long = 60_000) =
        eventually(timeoutMs, "$id $state on ${s.node.displayName} (is ${s.transfer(id)?.state} ${s.transfer(id)?.error ?: ""})") {
            s.transfer(id)?.state == state
        }

    private fun assertLanded(src: Path, receiver: Side, id: String) {
        val landed = Path.of(receiver.transfer(id)!!.location!!)
        assertContentEquals(blake3(src), blake3(landed), "hash of ${landed.fileName}")
        assertTrue(Files.list(receiver.inbox).use { s -> s.noneMatch { it.toString().endsWith(".part") } }, "no .part left behind")
    }

    private fun bulkSent(from: Side, to: Side) = from.node.transport.stats().peers[to.node.selfId]?.bulkBytesSent ?: 0L

    private fun nanosPayload(n: Int = 0): ByteArray = ByteBuffer.allocate(12).putLong(System.nanoTime()).putInt(n).array()

    private class Arrival(val env: Envelope, val ageMs: Double)

    /**
     * Sends [count] probes [spacingMs] apart on CONTROL or REALTIME and records each one the receiving plugin is handed,
     * with its one-way age stamped on arrival (same JVM, so System.nanoTime is a shared clock).
     */
    private suspend fun probe(from: Side, to: Side, cls: StreamClass, count: Int, spacingMs: Long): List<Arrival> = coroutineScope {
        val rt = cls == StreamClass.REALTIME
        val sender = if (rt) from.rt else from.ctl
        val receiver = if (rt) to.rt else to.ctl
        val type = if (rt) "test.rt.tick" else "test.ctl.msg"
        val cap = if (rt) "input.inject" else "fleet.read"
        val out = Collections.synchronizedList(ArrayList<Arrival>())
        val collector = launch(Dispatchers.Default) {
            for ((_, env) in receiver.received) out += Arrival(env, (System.nanoTime() - ByteBuffer.wrap(env.payload).long) / 1e6)
        }
        repeat(count) { n ->
            sender.ctx.send(to.node.selfId, sender.ctx.envelope(type, cap, cls, nanosPayload(n), to.node.selfId, null))
            delay(spacingMs)
        }
        if (rt) delay(1_000) // let the stragglers land (or be dropped)
        else eventually(20_000, "$count control probes") { out.size >= count }
        collector.cancel()
        synchronized(out) { out.toList() }
    }

    private suspend fun controlLatencies(from: Side, to: Side, count: Int, spacingMs: Long) =
        probe(from, to, StreamClass.CONTROL, count, spacingMs).map { it.ageMs }

    private suspend fun realtimeTicks(from: Side, to: Side, count: Int, spacingMs: Long) =
        probe(from, to, StreamClass.REALTIME, count, spacingMs)

    private suspend fun firstUp(s: Side) = eventually(what = "plugins see the peer") { s.ctl.ups.tryReceive().isSuccess }

    private fun pct(xs: List<Double>, p: Double) = xs.sorted().let { it[((it.size - 1) * p).toInt()] }

    private fun report(name: String, line: String) = println("CHAOS $name: $line")

    // ------------------------------------------------------------------ 1 FLAKY_WIFI

    @Test fun `FLAKY_WIFI - everything still works, latency degrades gracefully`() = runBlocking {
        val net = LoopbackNetwork(seed = 1)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, LinkProfiles.BAD_WIFI)
        firstUp(phone)

        val src = randomFile(pc.dir.resolve("out"), "flaky.bin", 6 * 1024 * 1024, seed = 101)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        val ctl = controlLatencies(pc, phone, count = 40, spacingMs = 50)
        val ticks = realtimeTicks(pc, phone, count = 300, spacingMs = 10)
        awaitState(pc, t.transferId, TransferState.COMPLETE, 90_000); awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertLanded(src, phone, t.transferId)

        // Reliable classes lose nothing. Realtime loses what the air loses plus whatever is older than the 50 ms
        // staleness budget at 45 ± 35 ms — by design (clock-sync.md) — and what it does deliver is fresh and in order.
        assertEquals(40, ctl.size)
        val seqs = ticks.map { it.env.seq }
        assertEquals(seqs.sorted().distinct(), seqs, "realtime delivered in order, no duplicates")
        val delivered = ticks.size / 300.0
        assertTrue(delivered in 0.15..0.95, "realtime delivered ${"%.1f".format(delivered * 100)}%")
        val budgetMs = (RealtimeFilter.DEFAULT_STALENESS_US + phone.node.clock.errorMicros(pc.node.selfId)) / 1000.0
        val ages = ticks.map { it.ageMs }
        assertTrue(ages.max() <= budgetMs + 15, "oldest delivered realtime event ${ages.max()} ms, budget $budgetMs ms")
        // Degrades gracefully: control latency tracks the link, it doesn't explode under the transfer.
        assertTrue(pct(ctl, 0.50) >= 10.0, "p50 ${pct(ctl, 0.50)} ms reflects the impaired link")
        assertTrue(pct(ctl, 0.95) < 400.0, "p95 ${pct(ctl, 0.95)} ms under a concurrent transfer")
        assertTrue(phone.ctl.ups.tryReceive().isFailure, "one session the whole time — no reconnects")
        report("FLAKY_WIFI", "6 MB ok; control p50 ${"%.0f".format(pct(ctl, .5))} ms p95 ${"%.0f".format(pct(ctl, .95))} ms; " +
            "realtime ${"%.0f".format(delivered * 100)}% delivered, oldest ${"%.0f".format(ages.max())} ms (budget ${"%.0f".format(budgetMs)} ms), in order")
    }

    // ------------------------------------------------------------------ 2 BRIEF_DROP / 3 LONG_DROP

    private suspend fun dropScenario(name: String, dropMs: Long) {
        val net = LoopbackNetwork(seed = 2)
        val link = LinkProfiles.TYPICAL_WIFI.copy(bandwidthBps = 80_000_000)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, link)
        val size = 30 * 1024 * 1024
        val src = randomFile(pc.dir.resolve("out"), "drop.bin", size, seed = 202)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        eventually(30_000, "a third of the way") { (phone.transfer(t.transferId)?.bytes ?: 0) > size / 3 }

        net.cut(pc.node.selfId, phone.node.selfId)
        eventually(what = "both sides see the drop") { !pc.node.isConnected(phone.node.selfId) && !phone.node.isConnected(pc.node.selfId) }
        awaitState(pc, t.transferId, TransferState.WAITING, 5_000); awaitState(phone, t.transferId, TransferState.WAITING, 5_000)
        val heldAtDrop = phone.transfer(t.transferId)!!.bytes
        delay(dropMs)
        // Manifests intact across the outage: nothing expired, nothing was thrown away.
        assertEquals(TransferState.WAITING, pc.transfer(t.transferId)!!.state)
        assertEquals(heldAtDrop, phone.transfer(t.transferId)!!.bytes)

        val back = System.nanoTime()
        net.connect(pc.node.selfId, phone.node.selfId, link)
        awaitSession(pc, phone, 3_000) // network-chaos.md: reconnect ≤ 3 s after return
        val reconnectMs = (System.nanoTime() - back) / 1_000_000
        val bulkBefore = bulkSent(pc, phone)
        awaitState(pc, t.transferId, TransferState.COMPLETE, 90_000); awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertLanded(src, phone, t.transferId)
        val resent = bulkSent(pc, phone) - bulkBefore
        assertTrue(resent < size - heldAtDrop + 4 * 1024 * 1024, "resumed: re-sent $resent bytes with $heldAtDrop already held")
        report(
            name,
            "${dropMs / 1000} s outage; reconnect $reconnectMs ms after return; " +
                "held ${heldAtDrop / 1_000_000} MB, re-sent ${resent / 1_000_000} MB of ${size / 1_000_000} MB",
        )
    }

    @Test fun `BRIEF_DROP - auto-reconnect, transfer resumes`() = runBlocking { dropScenario("BRIEF_DROP", 5_000) }

    @Test fun `LONG_DROP - reconnect on return, state intact`() = runBlocking {
        dropScenario("LONG_DROP", System.getProperty("connect.chaos.longDropMs")?.toLongOrNull() ?: 30_000)
    }

    // ------------------------------------------------------------------ 6 SLOW_LINK

    @Test fun `SLOW_LINK - 1 Mbit per second, no timeout, progress continues`() = runBlocking {
        val net = LoopbackNetwork(seed = 6)
        val slow = LinkProfiles.CONGESTED.copy(bandwidthBps = 1_000_000)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, slow)
        val size = 1_200_000
        val src = randomFile(pc.dir.resolve("out"), "slow.bin", size, seed = 606)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        val samples = ArrayList<Long>()
        val ctl = ArrayList<Double>()
        while (pc.transfer(t.transferId)?.state?.terminal != true) {
            samples += phone.transfer(t.transferId)?.bytes ?: 0
            ctl += controlLatencies(pc, phone, count = 1, spacingMs = 0)
            delay(1_000)
            assertTrue(samples.size < 60, "a 1.2 MB file at 1 Mbit/s took over a minute")
        }
        awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertEquals(TransferState.COMPLETE, pc.transfer(t.transferId)!!.state, pc.transfer(t.transferId)!!.error)
        assertLanded(src, phone, t.transferId)
        // Progress never stalls for long: no stretch of 4 s without new bytes.
        val stalls = samples.windowed(5).count { w -> w.first() == w.last() && w.last() < size }
        assertEquals(0, stalls, "progress samples $samples")
        // The pacer keeps the bottleneck queue short, so control traffic is not stuck behind seconds of bulk.
        assertTrue(ctl.max() < 2_000.0, "control latency under load up to ${ctl.max()} ms; per second: ${ctl.map { it.toInt() }}")
        report(
            "SLOW_LINK",
            "1.2 MB at 1 Mbit/s in ${samples.size} s; control under load p50 ${"%.0f".format(pct(ctl, .5))} ms max ${"%.0f".format(ctl.max())} ms",
        )
    }

    // ------------------------------------------------------------------ 7 ASYMMETRIC

    @Test fun `ASYMMETRIC - clock sync reports a large error and never a wrong answer`() = runBlocking {
        // Part 1: the named profile, 100 down / 1 up, with the phone's uplink busy.
        run {
            val net = LoopbackNetwork(seed = 7)
            val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
            pair(net, phone, pc, ab = LinkProfiles.ASYMMETRIC_UP, ba = LinkProfiles.ASYMMETRIC_DOWN)
            val src = randomFile(phone.dir.resolve("out"), "up.bin", 300_000, seed = 707)
            val t = phone.files.send(src.toString(), pc.node.selfId)
            var worst = 0L; var maxErr = 0L; var checks = 0
            while (phone.transfer(t.transferId)?.state?.terminal != true) {
                for ((a, b) in listOf(phone to pc, pc to phone)) {
                    if (!a.node.clock.isSynced(b.node.selfId)) continue
                    val truth = b.node.clock.nowMicros() - a.node.clock.nowMicros()
                    val est = a.node.clock.nowInPeerFrame(b.node.selfId) - a.node.clock.nowMicros()
                    val err = a.node.clock.errorMicros(b.node.selfId)
                    worst = maxOf(worst, abs(est - truth) - err); maxErr = maxOf(maxErr, err); checks++
                    assertTrue(abs(est - truth) <= err + 50, "${a.node.displayName}: estimate off by ${abs(est - truth)} µs but claims ±$err µs")
                }
                delay(100)
                assertTrue(checks < 2_000, "upload never finished")
            }
            awaitState(pc, t.transferId, TransferState.COMPLETE)
            assertLanded(src, pc, t.transferId)
            assertTrue(maxErr >= 7_000, "reported error bound $maxErr µs — a 15 ± 8 ms link cannot be known better than ~7 ms")
            report("ASYMMETRIC", "100/1 Mbit, uplink busy: $checks checks, error bound up to ${maxErr / 1000} ms, never exceeded")
        }
        // Part 2: pure path asymmetry (2 ms one way, 40 ms back) — the offset estimate MUST be wrong by ~19 ms; the
        // error bound must say so.
        run {
            val net = LoopbackNetwork(seed = 77)
            val pc = side(net, "pc2", Platform.WINDOWS); val phone = side(net, "phone2", Platform.ANDROID)
            pair(net, phone, pc, ab = LinkProfile(meanLatencyMs = 2.0), ba = LinkProfile(meanLatencyMs = 40.0))
            eventually(what = "clock synced") { phone.node.clock.isSynced(pc.node.selfId) && pc.node.clock.isSynced(phone.node.selfId) }
            for ((a, b) in listOf(phone to pc, pc to phone)) {
                val truth = b.node.clock.nowMicros() - a.node.clock.nowMicros()
                val est = a.node.clock.nowInPeerFrame(b.node.selfId) - a.node.clock.nowMicros()
                val err = a.node.clock.errorMicros(b.node.selfId)
                assertTrue(abs(est - truth) in 15_000..23_000, "asymmetry shows up in the estimate: off by ${abs(est - truth)} µs")
                assertTrue(abs(est - truth) <= err, "…and the error bound ±$err µs covers it")
                report("ASYMMETRIC", "2/40 ms path, ${a.node.displayName}: estimate off by ${abs(est - truth) / 1000} ms, reported ±${err / 1000} ms")
            }
        }
    }

    // ------------------------------------------------------------------ 8 REORDER

    @Test fun `REORDER - realtime drops stale, bulk reassembles correctly`() = runBlocking {
        val net = LoopbackNetwork(seed = 8)
        val link = LinkProfile(meanLatencyMs = 5.0, jitterMs = 2.0, reorderRate = 0.10, bandwidthBps = 200_000_000)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, link)
        val src = randomFile(pc.dir.resolve("out"), "reorder.bin", 12 * 1024 * 1024, seed = 808)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        val ticks = realtimeTicks(pc, phone, count = 400, spacingMs = 3)
        awaitState(pc, t.transferId, TransferState.COMPLETE, 60_000); awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertLanded(src, phone, t.transferId)

        val seqs = ticks.map { it.env.seq }
        assertEquals(seqs.sorted().distinct(), seqs, "a reordered realtime message is dropped, never delivered after a newer one")
        val dropped = 400 - ticks.size
        val why = phone.node.realtimeDrops() + ("overwrittenAtSender" to (pc.node.transport.stats().peers[phone.node.selfId]?.realtimeOverwritten ?: 0))
        val truth = pc.node.clock.nowMicros() - phone.node.clock.nowMicros()
        val est = phone.node.clock.nowInPeerFrame(pc.node.selfId) - phone.node.clock.nowMicros()
        println(
            "CHAOS REORDER drops: $why; delivered age p50 ${"%.1f".format(pct(ticks.map { it.ageMs }, .5))} " +
                "max ${"%.1f".format(ticks.maxOf { it.ageMs })} ms; " +
                "phone's offset estimate off by ${(est - truth) / 1000.0} ms, " +
                "claims ±${phone.node.clock.errorMicros(pc.node.selfId) / 1000.0} ms; status ${phone.node.clock.status(pc.node.selfId)}",
        )
        assertTrue(dropped in 1..120, "$dropped of 400 dropped at 10% reorder: $why")
        report("REORDER", "12 MB bulk reassembled, hash ok; realtime $dropped/400 late arrivals dropped, delivery strictly in order")
    }

    // ------------------------------------------------------------------ 9 CAP_REVOKED

    @Test fun `CAP_REVOKED - clean stop, state preserved, clear message`() = runBlocking {
        val net = LoopbackNetwork(seed = 9)
        val link = LinkProfile(meanLatencyMs = 2.0, bandwidthBps = 80_000_000)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, link)
        val size = 30 * 1024 * 1024
        val src = randomFile(phone.dir.resolve("out"), "revoked.bin", size, seed = 909)
        val t = phone.files.send(src.toString(), pc.node.selfId)
        eventually(30_000, "a quarter of the way") { (pc.transfer(t.transferId)?.bytes ?: 0) > size / 4 }

        // The PC (admin) turns off "phone may send files to this PC" in the matrix.
        pc.node.revokeGrant(phone.node.selfId, pc.node.selfId, FilesPlugin.RECV)
        awaitState(phone, t.transferId, TransferState.PAUSED, 5_000)
        awaitState(pc, t.transferId, TransferState.WAITING, 5_000)
        assertEquals(FilesPlugin.PERMISSION_REMOVED, phone.transfer(t.transferId)!!.error)
        assertEquals(FilesPlugin.PERMISSION_REMOVED, pc.transfer(t.transferId)!!.error)
        val held = pc.transfer(t.transferId)!!.bytes
        delay(1_000)
        assertEquals(held, pc.transfer(t.transferId)!!.bytes, "clean stop: nothing more is written")
        assertTrue(Files.list(pc.inbox).use { s -> s.anyMatch { it.toString().endsWith(".part") } }, ".part kept")
        assertTrue(pc.node.isConnected(phone.node.selfId), "revoking one cap does not drop the session")
        // A new send is refused at the outbound check — it pauses with the same message instead of failing silently.
        val other = randomFile(phone.dir.resolve("out"), "second.bin", 10_000, seed = 910)
        val t2 = phone.files.send(other.toString(), pc.node.selfId)
        awaitState(phone, t2.transferId, TransferState.PAUSED, 5_000)

        // Granted again → both resume by themselves from what the PC already holds.
        val bulkBefore = bulkSent(phone, pc)
        pc.node.setGrant(phone.node.selfId, pc.node.selfId, FilesPlugin.RECV, GrantMode.PERSISTENT)
        awaitState(phone, t.transferId, TransferState.COMPLETE, 60_000); awaitState(pc, t.transferId, TransferState.COMPLETE)
        awaitState(phone, t2.transferId, TransferState.COMPLETE); awaitState(pc, t2.transferId, TransferState.COMPLETE)
        assertLanded(src, pc, t.transferId)
        val resent = bulkSent(phone, pc) - bulkBefore
        assertTrue(resent < size - held + 4 * 1024 * 1024, "state preserved: re-sent $resent with $held held")
        report(
            "CAP_REVOKED",
            "stopped at ${held / 1_000_000} MB with \"${FilesPlugin.PERMISSION_REMOVED}\"; re-grant resumed, re-sent ${resent / 1_000_000} MB",
        )
    }

    // ------------------------------------------------------------------ 11 DISK_FULL

    @Test fun `DISK_FULL - clean failure, no corruption, part kept`() = runBlocking {
        val net = LoopbackNetwork(seed = 11)
        val quota = AtomicLong(5L * 1024 * 1024)
        val pc = side(net, "pc", Platform.WINDOWS)
        val phone = side(net, "phone", Platform.ANDROID, destination = { FillingDestination(DirectoryDestination(it), quota) })
        pair(net, pc, phone, LinkProfile(meanLatencyMs = 1.0))
        val size = 14 * 1024 * 1024
        val src = randomFile(pc.dir.resolve("out"), "too big.bin", size, seed = 1111)
        val t = pc.files.send(src.toString(), phone.node.selfId)

        awaitState(phone, t.transferId, TransferState.FAILED, 30_000)
        awaitState(pc, t.transferId, TransferState.FAILED, 5_000)
        val msg = phone.transfer(t.transferId)!!.error!!
        assertTrue(msg.startsWith("Not enough space — ") && msg.endsWith(" needed"), msg)
        assertEquals(msg, pc.transfer(t.transferId)!!.error, "the sender is told why, not just 'cancelled'")
        val parts = Files.list(phone.inbox).use { s -> s.filter { it.toString().endsWith(".part") }.toList() }
        assertEquals(1, parts.size, ".part kept")
        assertTrue(Files.list(phone.inbox).use { s -> s.noneMatch { it.fileName.toString() == "too big.bin" } }, "no truncated file under the real name")
        assertTrue(pc.node.isConnected(phone.node.selfId))

        // Space freed, the user taps Retry: it resumes from the kept .part and the root hash proves nothing was corrupted.
        quota.set(Long.MAX_VALUE)
        val held = phone.transfer(t.transferId)!!.bytes
        val bulkBefore = bulkSent(pc, phone)
        pc.files.resume(t.transferId)
        awaitState(pc, t.transferId, TransferState.COMPLETE, 60_000); awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertLanded(src, phone, t.transferId)
        val resent = bulkSent(pc, phone) - bulkBefore
        assertTrue(held > 0 && resent < size - held + 4 * 1024 * 1024, "retry used the .part: held $held, re-sent $resent")
        report("DISK_FULL", "\"$msg\" on both sides; .part kept with ${held / 1_000_000} MB; retry re-sent ${resent / 1_000_000} MB, hash ok")
    }

    // ------------------------------------------------------------------ 12 CLOCK_JUMP

    @Test fun `CLOCK_JUMP - moving the wall clock an hour mid-session breaks nothing`() = runBlocking {
        val net = LoopbackNetwork(seed = 12)
        val link = LinkProfile(meanLatencyMs = 2.0, bandwidthBps = 80_000_000)
        val pc = side(net, "pc", Platform.WINDOWS); val phone = side(net, "phone", Platform.ANDROID)
        pair(net, pc, phone, link)
        firstUp(phone)
        eventually(what = "clock synced") { pc.node.clock.isSynced(phone.node.selfId) }
        val offsetBefore = pc.node.clock.nowInPeerFrame(phone.node.selfId) - pc.node.clock.nowMicros()
        val errBefore = pc.node.clock.errorMicros(phone.node.selfId)

        val size = 30 * 1024 * 1024
        val src = randomFile(pc.dir.resolve("out"), "jump.bin", size, seed = 1212)
        val t = pc.files.send(src.toString(), phone.node.selfId)
        eventually(30_000, "a quarter of the way") { (phone.transfer(t.transferId)?.bytes ?: 0) > size / 4 }
        val idBefore = Ulid.next()

        WallClock.skewMs = 3_600_000            // +1 h
        delay(500)
        val ticksForward = realtimeTicks(pc, phone, count = 50, spacingMs = 5)
        WallClock.skewMs = -3_600_000           // and back past where it started
        val idAfter = Ulid.next()
        val ticksBack = realtimeTicks(pc, phone, count = 50, spacingMs = 5)
        val ctl = controlLatencies(pc, phone, count = 10, spacingMs = 20)

        awaitState(pc, t.transferId, TransferState.COMPLETE, 60_000); awaitState(phone, t.transferId, TransferState.COMPLETE)
        assertLanded(src, phone, t.transferId)
        assertTrue(idAfter > idBefore, "ids stay sortable across a backwards jump ($idBefore → $idAfter)")
        assertTrue(
            ticksForward.size >= 45 && ticksBack.size >= 45,
            "realtime still flows: ${ticksForward.size}, ${ticksBack.size} of 50; receiver drops ${phone.node.realtimeDrops()}",
        )
        assertTrue(ctl.max() < 200.0, "control latency ${ctl.max()} ms")
        val offsetAfter = pc.node.clock.nowInPeerFrame(phone.node.selfId) - pc.node.clock.nowMicros()
        val errAfter = pc.node.clock.errorMicros(phone.node.selfId)
        // The true offset never changes here (both clocks are monotonic), and each estimate is guaranteed within its
        // reported error of it — so the two may differ by at most the sum. A jump that leaked in would be ~1 h.
        assertTrue(abs(offsetAfter - offsetBefore) <= errBefore + errAfter,
            "peer clock offset unchanged (monotonic): ${offsetBefore}µs ±$errBefore → ${offsetAfter}µs ±$errAfter")
        assertTrue(phone.ctl.ups.tryReceive().isFailure && pc.node.isConnected(phone.node.selfId), "no session churn")
        // A file created after the jump back still lists after the one created before it (queue order by id).
        val t2 = pc.files.send(randomFile(pc.dir.resolve("out"), "after.bin", 1000, seed = 1213).toString(), phone.node.selfId)
        assertTrue(t2.transferId > t.transferId)
        awaitState(pc, t2.transferId, TransferState.COMPLETE)
        report(
            "CLOCK_JUMP",
            "+1 h then −2 h mid-transfer: hash ok, realtime ${ticksForward.size}+${ticksBack.size}/100, " +
                "clock offset drift ${abs(offsetAfter - offsetBefore)} µs, no reconnect",
        )
    }
}

/** A destination on a disk that fills up: writes past [quota] bytes fail with ENOSPC, the way a real full disk does. */
private class FillingDestination(private val inner: Destination, private val quota: AtomicLong) : Destination by inner {
    private val written = AtomicLong()
    override fun usableSpace(): Long? = null // someone else filled the disk after our pre-check — the hard case
    override fun createPart(name: String, size: Long): PartFile = Filling(inner.createPart(name, size))
    override fun reopenPart(ref: String): PartFile? = inner.reopenPart(ref)?.let { Filling(it) }

    private inner class Filling(private val p: PartFile) : PartFile by p {
        override fun write(offset: Long, data: ByteArray, off: Int, len: Int) {
            if (written.get() + len > quota.get()) throw IOException("No space left on device")
            p.write(offset, data, off, len)
            written.addAndGet(len.toLong())
        }
    }
}
