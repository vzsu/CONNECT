package dev.connect.daemon

import dev.connect.core.config.Config
import dev.connect.core.discovery.Discovery
import dev.connect.core.discovery.NoDiscovery
import dev.connect.core.envelope.Platform
import dev.connect.core.node.Node
import dev.connect.core.plugin.Logger
import dev.connect.core.plugin.NoPrivilege
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PrivilegeProvider
import dev.connect.core.session.crypto.KeyRing
import dev.connect.core.session.crypto.SecretStore
import dev.connect.core.storage.SqlDriverFactory
import dev.connect.core.time.WallClock
import dev.connect.core.transport.net.NetTransport
import dev.connect.daemon.api.ApiServer
import java.nio.file.Files
import java.nio.file.Path

/** Everything that differs between the desktop daemon and the Android foreground service. */
class DaemonOptions(
    /** `~/.connect` on the desktop, the app's private files dir on Android. Holds config.toml, api.token, api.port. */
    val home: Path,
    val platform: Platform,
    val secretStore: SecretStore,
    val dbFactory: SqlDriverFactory,
    val appVersion: String,
    val log: Logger,
    val displayNameDefault: String,
    /** Built after the Node exists — some plugins (fleet on Android) need platform services. */
    val plugins: () -> List<Plugin>,
    val discovery: (log: Logger) -> Discovery = { NoDiscovery() },
    val privilege: PrivilegeProvider = NoPrivilege(),
    /** Overrides `[node] api_port`; 0 = ephemeral (tests). */
    val apiPort: Int? = null,
    /** Overrides `[node] port`; 0 = ephemeral (tests). */
    val listenPort: Int? = null,
    val mac: String? = null,
    /** `POST /v1/node/shutdown`: the desktop exits the process; Android stops the foreground service. */
    val onShutdownRequest: () -> Unit = {},
)

/**
 * Composition root. Startup order is the one in overview.md: identity → config → SQLite migrations → local API +
 * token file → plugin host → transport → discovery → dial known peers → READY. It reaches READY with no network.
 */
class Daemon(val options: DaemonOptions) {
    val log = options.log
    val keys = KeyRing(options.secretStore)                      // 1. identity
    val config: Config = loadConfig()                            // 2. config
    val transport = NetTransport(
        keys.identity,
        preferredPort = options.listenPort ?: config.node.int("port", Node.DEFAULT_PORT),
        log = log,
    )
    val node = Node(                                             // 3. SQLite migrations happen in Node's init
        keys = keys, config = config, dbFactory = options.dbFactory, transport = transport, platform = options.platform,
        appVersion = options.appVersion, plugins = options.plugins(), dataDir = options.home.resolve("data"),
        discovery = options.discovery(log), privilege = options.privilege, log = log,
        displayNameDefault = options.displayNameDefault, mac = options.mac,
    )
    val api = ApiServer(this, options.home, options.apiPort ?: config.node.int("api_port", dev.connect.api.model.ApiPaths.DEFAULT_PORT))
    val startedAt = WallClock.nowMs()
    /** Daemon-level background work (not tied to a plugin or the node). */
    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    suspend fun start() {
        api.start()                                              // 4. local API + token file
        node.start()                                             // 5–9. plugins, transport, discovery, dial, READY
    }

    suspend fun stop() {
        runCatching { node.stop() }.onFailure { log.warn("node stop: ${it.message}") }
        api.stop()
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    private fun loadConfig(): Config {
        Files.createDirectories(options.home)
        val path = options.home.resolve("config.toml")
        if (!Files.exists(path)) {
            Files.write(path, Config.defaultText(options.displayNameDefault, admin = options.platform != Platform.ANDROID).toByteArray(Charsets.UTF_8))
        }
        return Config.load(path)
    }
}
