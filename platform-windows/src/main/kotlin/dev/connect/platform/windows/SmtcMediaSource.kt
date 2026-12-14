package dev.connect.platform.windows

import dev.connect.core.plugin.Logger
import dev.connect.core.storage.ImageCache
import dev.connect.core.time.WallClock
import dev.connect.plugins.media.Artwork
import dev.connect.plugins.media.LocalSession
import dev.connect.plugins.media.MediaCommand
import dev.connect.plugins.media.MediaSource
import dev.connect.plugins.media.MediaSourceProvider
import dev.connect.plugins.media.SourceStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Windows media (notifications-media-calls.md §2): the System Media Transport Controls — what Spotify, browsers and
 * most players publish to the Windows media flyout — read by `smtc-bridge.ps1` under Windows PowerShell 5.1 and
 * relayed as JSON lines. No native code to build or sign; PowerShell 5.1 ships with every Windows 10/11.
 *
 * The bridge is supervised: if it exits it is restarted with backoff, and the plugin shows `Unavailable` meanwhile.
 * [launch] starts the process — a fake bridge in tests.
 */
class SmtcMediaSource(private val launch: () -> Process, private val log: Logger, private val nowMs: () -> Long = WallClock::nowMs) : MediaSource {
    override val sessions = MutableStateFlow<List<LocalSession>>(emptyList())
    override val status = MutableStateFlow<SourceStatus>(SourceStatus.Unavailable("starting the Windows media bridge"))

    @Volatile private var process: Process? = null
    private var job: Job? = null
    private val seq = AtomicLong()
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<Boolean>>()

    /** Cover per session, with the track it belongs to — dropped when the track changes, until the new one arrives. */
    private val covers = ConcurrentHashMap<String, Pair<String, Artwork>>()
    @Volatile private var last = SmtcProtocol.Sessions()

    override fun start(scope: CoroutineScope) {
        job = scope.launch(Dispatchers.IO) {
            var backoffMs = MIN_BACKOFF_MS
            while (isActive) {
                val started = System.nanoTime()
                val exit = runOnce()
                sessions.value = emptyList()
                status.value = SourceStatus.Unavailable("Windows media bridge stopped ($exit); restarting")
                backoffMs = if (System.nanoTime() - started > HEALTHY_RUN_NANOS) MIN_BACKOFF_MS else (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                delay(backoffMs)
            }
        }
    }

    /** One bridge lifetime. Returns how it ended. */
    private fun runOnce(): String {
        val p = try {
            launch()
        } catch (e: IOException) {
            return "could not start PowerShell: ${e.message}"
        }
        process = p
        val drain = { p.errorStream.bufferedReader().useLines { lines -> lines.forEach { log.debug("smtc bridge stderr: ${it.take(STDERR_CHARS)}") } } }
        Thread(drain, "smtc-stderr")
            .apply { isDaemon = true }.start()
        try {
            p.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach(::onLine) }
        } catch (e: IOException) {
            log.debug("smtc bridge closed: ${e.message}")
        }
        waiting.values.forEach { it.complete(false) }
        return "exit ${p.waitFor()}"
    }

    private fun onLine(line: String) {
        when (val m = SmtcProtocol.parse(line)) {
            is SmtcProtocol.Sessions -> {
                last = m
                publish()
                status.value = SourceStatus.Ok
            }
            is SmtcProtocol.Art -> ArtScaler.fit(m.bytes, ImageCache.DEFAULT_MAX_ITEM_BYTES)?.let {
                covers[m.id] = m.key to Artwork(it)
                publish()
            }
            is SmtcProtocol.Result -> waiting.remove(m.seq)?.complete(m.ok)
            is SmtcProtocol.Problem -> log.debug("smtc bridge: ${m.what} failed (${m.message})")
            SmtcProtocol.Hello -> status.value = SourceStatus.Ok
            null -> log.debug("smtc bridge: unreadable line (${line.length} chars)") // never the line itself: it may hold a title
        }
    }

    private fun publish() {
        val now = nowMs()
        val nanos = System.nanoTime()
        val current = last
        // Current session first: the plugin ranks by activity, but on a fresh start the OS's choice is the best hint.
        val ordered = current.sessions.sortedByDescending { it.id == current.current }
        sessions.value = ordered.map { s ->
            val cover = covers[s.id]?.takeIf { it.first == SmtcProtocol.trackKey(s) }?.second
            SmtcProtocol.toLocal(s, cover, now, nanos)
        }
    }

    override suspend fun command(sessionId: String?, cmd: MediaCommand): Boolean {
        val p = process?.takeIf { it.isAlive }
        if (p == null || !SmtcProtocol.supported(cmd.action)) return false
        val n = seq.incrementAndGet()
        val reply = CompletableDeferred<Boolean>().also { waiting[n] = it }
        val sent = try {
            synchronized(p) {
                p.outputStream.write((SmtcProtocol.commandLine(n, sessionId, cmd) + "\n").toByteArray(Charsets.UTF_8))
                p.outputStream.flush()
            }
            true
        } catch (e: IOException) {
            waiting.remove(n)
            log.debug("smtc bridge: command not delivered (${e.message})")
            false
        }
        return sent && (withTimeoutOrNull(COMMAND_TIMEOUT_MS) { reply.await() } ?: false.also { waiting.remove(n) })
    }

    override fun close() {
        job?.cancel()
        process?.let { p -> runCatching { p.outputStream.close() }; p.destroy() } // closing stdin is the bridge's exit signal
    }

    private companion object {
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 300_000L
        const val HEALTHY_RUN_NANOS = 60_000_000_000L
        const val COMMAND_TIMEOUT_MS = 3_000L
        const val STDERR_CHARS = 160
    }
}

/** Found by the daemon with `ServiceLoader`; only says yes on Windows. */
class SmtcMediaSourceProvider : MediaSourceProvider {
    override fun available() = System.getProperty("os.name").orEmpty().startsWith("Windows")

    override fun create(dataDir: Path, log: Logger): MediaSource {
        Files.createDirectories(dataDir)
        val script = dataDir.resolve("smtc-bridge.ps1")
        val text = SmtcMediaSourceProvider::class.java.getResourceAsStream("smtc-bridge.ps1")!!.use { it.readBytes() }
        Files.write(script, text)
        val ps = Path.of(System.getenv("SystemRoot") ?: "C:\\Windows", "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        // Run the script's text, not the file: a machine policy of AllSigned would refuse an unsigned .ps1 path.
        val quoted = script.toAbsolutePath().toString().replace("'", "''")
        val command = "& ([ScriptBlock]::Create([IO.File]::ReadAllText('$quoted')))"
        return SmtcMediaSource({ ProcessBuilder(ps.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", command).start() }, log)
    }
}
