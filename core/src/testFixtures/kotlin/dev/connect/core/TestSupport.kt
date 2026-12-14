package dev.connect.core

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.connect.core.config.Config
import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.Platform
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.node.Node
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.storage.SqlDriverFactory
import dev.connect.core.transport.Transport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix).also { it.toFile().deleteOnExit() }

/** SQLite files in [dir], one per database name — the same driver the desktop daemon uses. */
fun sqliteIn(dir: Path) = SqlDriverFactory { name -> JdbcSqliteDriver("jdbc:sqlite:${dir.resolve("$name.db")}") }

suspend fun eventually(timeoutMs: Long = 10_000, what: String = "condition", cond: suspend () -> Boolean) {
    try {
        withTimeout(timeoutMs) { while (!cond()) delay(20) }
    } catch (e: Exception) {
        throw AssertionError("timed out after ${timeoutMs}ms waiting for $what", e)
    }
}

/** A plugin that records what it receives — enough to prove routing, grants and delivery end to end. */
class ProbePlugin(
    id: String = "test.probe",
    val sendType: String = "test.probe.msg",
    val cap: String = "clip.write",
) : Plugin {
    override val decl = PluginDecl(id, 1, sends = listOf(sendType), receives = listOf(sendType))
    override val typeCaps = mapOf(sendType to cap)
    lateinit var ctx: PluginContext
    val received = Channel<Pair<String, Envelope>>(Channel.UNLIMITED)
    val ups = Channel<String>(Channel.UNLIMITED)
    override suspend fun onStart(ctx: PluginContext) { this.ctx = ctx }
    override suspend fun onPeerUp(peer: PeerHandle) { ups.send(peer.id) }
    override suspend fun onPeerDown(peer: String, reason: DownReason) {}
    override suspend fun handle(peer: PeerHandle, env: Envelope) { received.send(peer.id to env) }
    override suspend fun onStop() {}
}

fun testNode(
    name: String,
    transport: Transport,
    keys: KeyRing = KeyRing(InMemorySecretStore()),
    platform: Platform = Platform.WINDOWS,
    admin: Boolean = platform != Platform.ANDROID,
    plugins: List<Plugin> = emptyList(),
    dir: Path = tempDir("connect-$name"),
    config: String = "[node]\ndisplay_name = \"$name\"\n[discovery]\nmdns = false\n",
    log: dev.connect.core.plugin.Logger = ConsoleLogger.named(name),
) = Node(
    keys = keys, config = Config.parse(config), dbFactory = sqliteIn(dir), transport = transport, platform = platform,
    appVersion = "test", plugins = plugins, dataDir = dir, log = log, displayNameDefault = name,
    adminByDefault = admin,
)
