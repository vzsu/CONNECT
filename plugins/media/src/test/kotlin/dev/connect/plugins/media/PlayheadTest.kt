package dev.connect.plugins.media

import dev.connect.core.config.Config
import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.plugin.LinkStats
import dev.connect.core.plugin.NoPrivilege
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.PluginContext
import dev.connect.core.plugin.PluginStorage
import dev.connect.core.session.clock.SyncedClock
import dev.connect.core.storage.Db
import dev.connect.core.tempDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * notifications-media-calls.md "Testing": *Media position extrapolation — progress bar within 500 ms of truth after
 * 60 s with no updates.* Driven through the real receive path (`MediaPlugin.handle` → `state()`), with two simulated
 * clocks so offset, drift, sync error and transit delay are all in play.
 */
class PlayheadTest {
    /**
     * Two machines. The phone's clock reads [offsetMicros] ahead of the PC's and runs [driftPpm] fast. The PC's clock
     * service re-syncs as it goes (as ClockService does), but its offset estimate is off by [residualMicros].
     */
    private class TwoClocks(
        private val offsetMicros: Long,
        private val driftPpm: Double,
        private val residualMicros: Long,
        private val synced: Boolean = true,
    ) :
        SyncedClock {
        var pc = 7_000_000_000L
        fun phone(at: Long = pc): Long = offsetMicros + (at * (1 + driftPpm / 1e6)).toLong()
        override fun nowMicros() = pc
        override fun nowInPeerFrame(peer: NodeId) = phone()
        override fun toLocal(peer: NodeId, peerTs: Long) = peerTs - (phone() - pc) - residualMicros
        override fun errorMicros(peer: NodeId) = abs(residualMicros)
        override fun isSynced(peer: NodeId) = synced
    }

    private class DirStorage(override val dir: Path) : PluginStorage {
        override val db: Db get() = error("media keeps no database")
        override suspend fun <T> transaction(block: suspend () -> T): T = block()
    }

    private val scopes = mutableListOf<CoroutineScope>()
    @AfterTest fun tearDown() = scopes.forEach { it.cancel() }

    private val phone = PeerHandle("phone", "Pixel", Platform.ANDROID, caps = emptySet(), ourCaps = setOf("media.read", "media.control"), link = LinkStats())

    /** A PC-side media plugin that hears from [phone] through [clock]. */
    private fun pc(clock: SyncedClock): MediaPlugin {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes += it }
        val ctx = PluginContext(
            selfId = "pc", scope = scope, send = { _, _ -> }, storage = DirStorage(tempDir("media-pc")),
            config = Config.parse("").plugin("media"), events = { _, _ -> }, clock = clock, privilege = NoPrivilege(),
            log = ConsoleLogger.named("pc"),
            envelope = { type, cap, cls, payload, to, corr ->
                Envelope(id = "x", from = "pc", to = to, type = type, cap = cap, cls = cls, corr = corr, payload = payload)
            },
            peers = { listOf(phone) }, ask = { _, _ -> false },
        )
        return MediaPlugin(ManualMediaSource(status = SourceStatus.None)).also { runBlocking { it.onStart(ctx) } }
    }

    /** The phone reports a playhead it stamped [ageMicros] before the PC receives it (link delay + coalescing). */
    private fun report(plugin: MediaPlugin, clock: TwoClocks, positionMs: Long, rate: Float, ageMicros: Long): Long {
        val stamp = clock.phone(clock.pc - ageMicros)
        val state = MediaState("s1", "com.spotify.music", "Spotify", "Song", "Artist", "Album", positionMs, 600_000, playing = true,
            positionUpdatedAt = stamp, rate = rate)
        val env = Envelope(id = "1", from = "phone", to = "pc", type = MediaPlugin.STATE, cap = MediaPlugin.READ, cls = StreamClass.CONTROL,
            ts = stamp, payload = Wire.body(MediaUpdate(listOf(state), "s1")))
        runBlocking { plugin.handle(phone, env) }
        return stamp
    }

    private fun shownPositionMs(plugin: MediaPlugin): Long =
        Json.decodeFromJsonElement(MediaViewJson.serializer(), plugin.state()).sessions.single().positionMs

    @Test fun `progress is within 500 ms of truth after 60 s with no updates`() {
        val clock = TwoClocks(offsetMicros = -3_200_000, driftPpm = 200.0, residualMicros = 15_000)
        val plugin = pc(clock)
        val stamp = report(plugin, clock, positionMs = 30_000, rate = 1f, ageMicros = 400_000)
        clock.pc += 60_000_000
        val truth = 30_000 + (clock.phone() - stamp) / 1_000
        val shown = shownPositionMs(plugin)
        println("extrapolation after 60 s: shown=$shown truth=$truth error=${shown - truth} ms")
        assertTrue(abs(shown - truth) < 500, "shown $shown, truth $truth")
        // The test has teeth: a bar that stayed where the last message put it would be a minute out.
        assertTrue(abs(30_000 - truth) > 500)
    }

    @Test fun `holds over random offsets, drift, sync error, transit delay and playback rates`() {
        val r = Random(42)
        var worst = 0L
        repeat(200) {
            val clock = TwoClocks(
                offsetMicros = r.nextLong(-3_600_000_000, 3_600_000_000), driftPpm = r.nextDouble(-500.0, 500.0),
                residualMicros = r.nextLong(-50_000, 50_000),
            )
            val plugin = pc(clock)
            val rate = listOf(1f, 1.5f, 2f, 0.75f)[r.nextInt(4)]
            val start = r.nextLong(0, 200_000)
            val stamp = report(plugin, clock, positionMs = start, rate = rate, ageMicros = r.nextLong(0, 2_000_000))
            clock.pc += 60_000_000
            val truth = (start + (clock.phone() - stamp) / 1_000 * rate).toLong().coerceAtMost(600_000)
            val err = abs(shownPositionMs(plugin) - truth)
            worst = maxOf(worst, err)
            scopes.removeLast().cancel()
        }
        println("worst extrapolation error over 200 scenarios: $worst ms")
        assertTrue(worst < 500, "worst $worst ms")
    }

    @Test fun `before the clocks are synced the playhead is anchored at arrival, aged by the sender`() {
        val clock = TwoClocks(offsetMicros = 900_000_000, driftPpm = 0.0, residualMicros = 0, synced = false)
        val plugin = pc(clock)
        val stamp = report(plugin, clock, positionMs = 10_000, rate = 1f, ageMicros = 50_000)
        clock.pc += 60_000_000
        val truth = 10_000 + (clock.phone() - stamp) / 1_000
        assertTrue(abs(shownPositionMs(plugin) - truth) < 500)
    }

    @Test fun `the playhead stops at the end, freezes when paused and never goes negative`() {
        assertEquals(240_000, Playhead.at(239_000, 240_000, playing = true, rate = 1f, elapsedMs = 10_000))
        assertEquals(5_000, Playhead.at(5_000, 240_000, playing = false, rate = 1f, elapsedMs = 60_000))
        assertEquals(0, Playhead.at(0, 240_000, playing = true, rate = 1f, elapsedMs = -3_000))
        assertEquals(65_000, Playhead.at(5_000, 0, playing = true, rate = 1f, elapsedMs = 60_000)) // live stream: no end
        assertEquals(95_000, Playhead.at(5_000, 0, playing = true, rate = 1.5f, elapsedMs = 60_000))
    }
}
