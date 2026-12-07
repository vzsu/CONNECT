package dev.connect.cli

import dev.connect.api.client.ConnectClient
import kotlinx.coroutines.delay
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** `connect daemon start`: find `connectd`, launch it detached, wait until the API answers. */
object DaemonControl {
    private val windows = System.getProperty("os.name").lowercase().contains("win")

    fun locate(): Path? {
        val exe = if (windows) "connectd.bat" else "connectd"
        System.getenv("CONNECT_DAEMON")?.let { Path.of(it) }?.takeIf { Files.isRegularFile(it) }?.let { return it }
        System.getProperty("connect.appHome")?.takeIf { it.isNotBlank() }?.let { home ->
            Path.of(home, "bin", exe).takeIf { Files.isRegularFile(it) }?.let { return it }
        }
        return System.getenv("PATH").orEmpty().split(File.pathSeparator).filter { it.isNotBlank() }
            .map { Path.of(it, exe) }.firstOrNull { Files.isRegularFile(it) }
    }

    suspend fun start(ctx: Ctx) {
        val home = ctx.env.home
        runCatching { ConnectClient.fromHome(home).use { it.health() } }.onSuccess { ctx.out.println("already running"); return }
        val bin = locate() ?: throw Fail(Exit.ERROR, "error: cannot find connectd — set CONNECT_DAEMON or put it on PATH")
        Files.createDirectories(home)
        val cmd = if (windows) listOf("cmd", "/c", "start", "\"CONNECT\"", "/b", bin.toString(), "--home", home.toString())
            else listOf(bin.toString(), "--home", home.toString())
        ProcessBuilder(cmd).redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(home.resolve("daemon.log").toFile()))
            .start()
        repeat(100) {
            delay(200)
            val up = runCatching { ConnectClient.fromHome(home).use { it.health() } }.getOrNull()
            if (up != null) { ctx.out.println("daemon running (log: ${home.resolve("daemon.log")})"); return }
        }
        throw Fail(Exit.ERROR, "error: daemon did not come up — see ${home.resolve("daemon.log")}")
    }
}
