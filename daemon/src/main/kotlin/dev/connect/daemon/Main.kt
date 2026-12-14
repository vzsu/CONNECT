package dev.connect.daemon

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.connect.core.envelope.Platform
import dev.connect.core.input.InputInjectorProvider
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.storage.SqlDriverFactory
import dev.connect.daemon.desktop.JmdnsDiscovery
import dev.connect.daemon.desktop.SecretStores
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.fleet.FleetState
import dev.connect.plugins.fleet.StaticFleetProbe
import dev.connect.plugins.input.InputPlugin
import dev.connect.plugins.media.MediaPlugin
import dev.connect.plugins.media.MediaSource
import dev.connect.plugins.media.MediaSourceProvider
import dev.connect.plugins.media.NoMediaSource
import dev.connect.plugins.ping.PingPlugin
import kotlinx.coroutines.runBlocking
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.system.exitProcess

const val VERSION = "0.1.0"

/** `connectd` — the headless desktop daemon. `connect daemon start` launches this. */
fun main(args: Array<String>) {
    val opts = parseArgs(args)
    val home = opts["home"]?.let { Path.of(it) } ?: defaultHome()
    Files.createDirectories(home)

    // One daemon per user: a second one would fight over the port, the token file and the databases.
    val lock = FileChannel.open(home.resolve("daemon.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).tryLock()
    if (lock == null) {
        System.err.println("connectd: already running for $home")
        exitProcess(1)
    }

    val log = ConsoleLogger.named("connectd", debug = opts.containsKey("debug"))
    val platform = desktopPlatform()
    val dataDir = home.resolve("data").also { Files.createDirectories(it) }
    val daemon = Daemon(
        DaemonOptions(
            home = home,
            platform = platform,
            secretStore = SecretStores.forDesktop(home),
            dbFactory = SqlDriverFactory { name -> JdbcSqliteDriver("jdbc:sqlite:${dataDir.resolve("$name.db")}") },
            appVersion = VERSION,
            log = log,
            displayNameDefault = opts["name"] ?: hostName(),
            plugins = {
                listOf(
                    FilesPlugin(), PingPlugin(), FleetPlugin(desktopFleet(home)), InputPlugin(InputInjectorProvider.best()),
                    MediaPlugin(desktopMedia(dataDir, log)),
                )
            },
            discovery = { JmdnsDiscovery(it) },
            apiPort = opts["api-port"]?.toInt(),
            listenPort = opts["port"]?.toInt(),
            onShutdownRequest = { exitProcess(0) },
        ),
    )
    Runtime.getRuntime().addShutdownHook(Thread { runBlocking { daemon.stop() } })
    runBlocking {
        daemon.start()
        log.info("key store: ${daemon.options.secretStore.mechanism}")
        // Block forever; the shutdown hook stops cleanly on Ctrl-C / service stop.
        kotlinx.coroutines.awaitCancellation()
    }
}

fun defaultHome(): Path = System.getenv("CONNECT_HOME")?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"), ".connect")

private fun desktopPlatform(): Platform {
    val os = System.getProperty("os.name").lowercase()
    return when {
        os.contains("win") -> Platform.WINDOWS
        os.contains("mac") -> Platform.MACOS
        else -> Platform.LINUX
    }
}

/** Windows: SMTC via platform-windows (found with ServiceLoader). Elsewhere, for now, none — other devices' media still shows. */
private fun desktopMedia(dataDir: Path, log: dev.connect.core.plugin.Logger): MediaSource =
    java.util.ServiceLoader.load(MediaSourceProvider::class.java).firstOrNull { it.available() }?.create(dataDir, log) ?: NoMediaSource()

private fun hostName(): String = System.getenv("COMPUTERNAME") ?: runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("PC")

private fun desktopFleet(home: Path): StaticFleetProbe {
    val store = Files.getFileStore(home)
    return StaticFleetProbe(
        FleetState(
            storageFreeBytes = store.usableSpace, storageTotalBytes = store.totalSpace,
            uptimeMs = ManagementFactory.getRuntimeMXBean().uptime, appVersion = VERSION,
        ),
    )
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val out = HashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        require(a.startsWith("--")) { "unexpected argument $a" }
        val key = a.removePrefix("--")
        if (key == "debug") { out[key] = "true"; i++; continue }
        out[key] = args.getOrNull(i + 1) ?: error("missing value for $a")
        i += 2
    }
    return out
}
