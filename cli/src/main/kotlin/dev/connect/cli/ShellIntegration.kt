package dev.connect.cli

import java.nio.file.Files
import java.nio.file.Path

/**
 * daemon-and-shell.md "Simplest acceptable v1": one entry per device in `%APPDATA%\Microsoft\Windows\SendTo` that
 * calls the CLI with the selected paths. Zero COM, works on Windows 10 and 11.
 */
object ShellIntegration {
    private fun sendToDir(): Path {
        val appData = System.getenv("APPDATA") ?: throw Fail(Exit.ERROR, "error: Send To integration is Windows-only (no %APPDATA%)")
        return Path.of(appData, "Microsoft", "Windows", "SendTo")
    }

    private fun cliPath(): String {
        System.getProperty("connect.appHome")?.takeIf { it.isNotBlank() }?.let { return Path.of(it, "bin", "connect.bat").toString() }
        return "connect"
    }

    suspend fun install(ctx: Ctx, only: String?) {
        val dir = sendToDir()
        Files.createDirectories(dir)
        val devices = ctx.api.devices().filter { it.paired }.filter { only == null || it.name.lowercase().startsWith(only.lowercase()) }
        if (devices.isEmpty()) throw Fail(Exit.ERROR, "error: no paired devices to add")
        for (d in devices) {
            val safe = d.name.replace(Regex("""[\\/:*?"<>|]"""), "_")
            val f = dir.resolve("CONNECT - $safe.cmd")
            // %* carries every selected path; `start /min` keeps the console out of the way.
            Files.writeString(f, "@echo off\r\n\"${cliPath()}\" send %* --to ${d.id}\r\nif errorlevel 1 pause\r\n")
            ctx.out.println("added Send To → CONNECT - $safe")
        }
    }

    fun uninstall(ctx: Ctx) {
        val dir = sendToDir()
        Files.list(dir).use { s ->
            s.filter { it.fileName.toString().startsWith("CONNECT - ") }.forEach { Files.delete(it); ctx.out.println("removed ${it.fileName}") }
        }
    }
}
