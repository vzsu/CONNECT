package dev.connect.platform.windows

import dev.connect.core.plugin.ConsoleLogger
import dev.connect.plugins.media.MediaAction
import dev.connect.plugins.media.MediaCommand
import dev.connect.plugins.media.SourceStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Everything on the Kotlin side of the Windows media bridge, run against a fake bridge (a shell script speaking the same
 * JSON lines). The PowerShell script itself only runs on Windows: see HANDOFF.md for the on-hardware check.
 */
class SmtcMediaSourceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @AfterTest fun tearDown() = scope.cancel()

    private fun noisyJpeg(side: Int): ByteArray {
        val img = BufferedImage(side, side, BufferedImage.TYPE_INT_RGB)
        val r = Random(9)
        for (y in 0 until side) for (x in 0 until side) img.setRGB(x, y, r.nextInt(0xFFFFFF))
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    private fun session(updatedAt: Long, title: String = "Song A", status: String = "Playing") =
        """{"id":"Spotify.exe","app":"Spotify.exe","title":"$title","artist":"Band","album":"LP","status":"$status","positionMs":61000,""" +
            """"durationMs":200000,"updatedAt":$updatedAt,"rate":1.0,"canPlay":true,"canPause":true,"canToggle":true,"canNext":true,""" +
            """"canPrev":true,"canSeek":true}"""

    /** A bridge that reports one playing Spotify session with a large cover, then answers every command with ok. */
    private fun fakeBridge(dir: Path, now: Long, exitAfterHello: Boolean = false): () -> Process {
        val cover = Base64.getEncoder().encodeToString(noisyJpeg(600))
        Files.writeString(dir.resolve("out.jsonl"), listOf(
            """{"t":"hello","version":1,"ps":"5.1"}""",
            """{"t":"sessions","current":"Spotify.exe","sessions":[${session(now - 2_000)}]}""",
            """{"t":"art","id":"Spotify.exe","key":"Song A|Band|LP","data":"$cover"}""",
            "not json at all",
        ).joinToString("\n", postfix = "\n"))
        val loop = if (exitAfterHello) "exit 3" else
            """while read -r line; do echo "${'$'}line" >> commands.log; """ +
                """seq=${'$'}(echo "${'$'}line" | sed 's/.*"seq":\([0-9]*\).*/\1/'); """ +
                """echo "{\"t\":\"result\",\"seq\":${'$'}seq,\"ok\":true}"; done"""
        return { ProcessBuilder("sh", "-c", "cat out.jsonl; $loop").directory(dir.toFile()).start() }
    }

    @Test fun `sessions, a scaled cover and commands flow through the bridge`() = runBlocking {
        val dir = Files.createTempDirectory("smtc")
        val now = System.currentTimeMillis()
        val source = SmtcMediaSource(fakeBridge(dir, now), ConsoleLogger.named("smtc"), nowMs = { now })
        source.start(scope)
        withTimeout(10_000) { while (source.sessions.value.firstOrNull()?.artwork == null) delay(20) }
        val s = source.sessions.value.single()
        assertEquals("Spotify", s.appName)
        assertEquals("Song A", s.title)
        assertTrue(s.playing && s.canNext && s.canSeek && s.canPlayPause && !s.canSetVolume)
        assertEquals(61_000, s.positionMs)
        val ageMs = (System.nanoTime() - s.anchorNanos) / 1_000_000
        assertTrue(ageMs in 1_900..4_000, "the position was true 2 s before the bridge reported it: $ageMs ms")
        val cover = s.artwork!!.bytes
        assertTrue(cover.size <= 64 * 1024, "cover ${cover.size} bytes")
        val decoded = ImageIO.read(cover.inputStream())
        assertTrue(decoded.width <= 256 && decoded.height <= 256)
        assertEquals(SourceStatus.Ok, source.status.value)

        assertTrue(source.command("Spotify.exe", MediaCommand(MediaAction.PAUSE)))
        assertTrue(source.command(null, MediaCommand(MediaAction.SEEK, positionMs = 90_000)))
        assertFalse(source.command("Spotify.exe", MediaCommand(MediaAction.SET_VOLUME, volume = 0.5f)), "SMTC has no volume")
        val log = Files.readAllLines(dir.resolve("commands.log"))
        assertEquals(2, log.size)
        assertTrue(log[0].contains("\"action\":\"PAUSE\"") && log[0].contains("\"id\":\"Spotify.exe\""))
        assertTrue(log[1].contains("\"action\":\"SEEK\"") && log[1].contains("\"positionMs\":90000") && log[1].contains("\"id\":null"))
        source.close()
    }

    @Test fun `a bridge that dies is reported and restarted`() = runBlocking {
        val dir = Files.createTempDirectory("smtc-dies")
        val launches = AtomicInteger()
        val start = fakeBridge(dir, System.currentTimeMillis(), exitAfterHello = true)
        val source = SmtcMediaSource({ launches.incrementAndGet(); start() }, ConsoleLogger.named("smtc"))
        source.start(scope)
        withTimeout(10_000) { while (launches.get() < 2) delay(20) }
        assertTrue(source.status.value is SourceStatus.Unavailable || source.status.value == SourceStatus.Ok)
        source.close()
    }

    @Test fun `protocol edge cases`() {
        assertNull(SmtcProtocol.parse("{"))
        assertNull(SmtcProtocol.parse("[1,2]"))
        assertNull(SmtcProtocol.parse("""{"t":"art","id":"x","key":"k","data":"!!!"}"""))
        assertEquals(SmtcProtocol.Result(7, true), SmtcProtocol.parse("""{"t":"result","seq":7,"ok":true}"""))
        assertEquals("Spotify", SmtcProtocol.appName("SpotifyAB.SpotifyMusic_zpdnekdrzrea0!Spotify"))
        assertEquals("Firefox", SmtcProtocol.appName("308046B0AF4A39CB"))
        assertEquals("Edge", SmtcProtocol.appName("MSEdge"))
        assertEquals("Foo", SmtcProtocol.appName("C:\\Apps\\foo.exe"))
        val raw = (SmtcProtocol.parse("""{"t":"sessions","sessions":[${session(0, status = "Paused")}]}""") as SmtcProtocol.Sessions).sessions.single()
        val now = 1_700_000_000_000L
        val nanos = 5_000_000_000L
        assertEquals(nanos, SmtcProtocol.toLocal(raw, null, now, nanos).anchorNanos, "never-stamped timeline = now")
        assertEquals(nanos, SmtcProtocol.toLocal(raw.copy(updatedAt = now + 3_600_000), null, now, nanos).anchorNanos, "future stamp = now")
        assertFalse(SmtcProtocol.toLocal(raw, null, now, nanos).playing)
    }
}
