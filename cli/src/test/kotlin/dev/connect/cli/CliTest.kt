package dev.connect.cli

import dev.connect.api.client.ConnectClient
import dev.connect.api.model.ApiJson
import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.sqliteIn
import dev.connect.core.tempDir
import dev.connect.daemon.Daemon
import dev.connect.daemon.DaemonOptions
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.fleet.FleetState
import dev.connect.plugins.fleet.StaticFleetProbe
import dev.connect.plugins.ping.PingPlugin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import org.junit.AfterClass
import org.junit.BeforeClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** local-api-cli.md: "CLI exit codes — all six produced", "--json on every read command — enumerate and assert". */
class CliTest {
    class Run(val code: Int, val out: String, val err: String) {
        override fun toString() = "exit=$code\nstdout: $out\nstderr: $err"
    }

    private fun cli(home: Path, vararg args: String, interactive: Boolean = false, input: String? = null): Run {
        val o = ByteArrayOutputStream(); val e = ByteArrayOutputStream()
        val lines = input?.lines()?.iterator()
        val env = CliEnv(PrintStream(o, true), PrintStream(e, true), home, interactive) { lines?.takeIf { it.hasNext() }?.next() }
        val code = runCli(arrayOf(*args), env)
        return Run(code, o.toString(), e.toString())
    }

    companion object {
        private lateinit var pc: Daemon
        private lateinit var phone: Daemon
        private lateinit var recv: Path

        private fun daemon(name: String, platform: Platform, recv: Path): Daemon {
            val home = tempDir("cli-$name")
            Files.writeString(home.resolve("config.toml"), """
                [node]
                display_name = "$name"
                role = "${if (platform == Platform.ANDROID) "member" else "admin"}"
                [discovery]
                mdns = false
                [plugins.files]
                destination = "${recv.toString().replace("\\", "/")}"
            """.trimIndent())
            return Daemon(DaemonOptions(home, platform, InMemorySecretStore(), sqliteIn(home), "test", ConsoleLogger.named(name), name,
                plugins = { listOf(FilesPlugin(), PingPlugin(), FleetPlugin(StaticFleetProbe(FleetState(batteryPct = 15)))) },
                apiPort = 0, listenPort = 0))
        }

        @BeforeClass @JvmStatic fun up() = runBlocking {
            recv = tempDir("cli-recv")
            pc = daemon("laptop", Platform.WINDOWS, tempDir("cli-pc-recv"))
            phone = daemon("pixel", Platform.ANDROID, recv)
            pc.start(); phone.start()
            // Pair through the API, the way the phone UI and `connect pair` do.
            ConnectClient.fromHome(pc.options.home).use { a ->
                ConnectClient.fromHome(phone.options.home).use { b ->
                    val p = a.pair("127.0.0.1:${phone.transport.listenPort}")
                    eventually { b.pairings().isNotEmpty() }
                    val x = async(Dispatchers.IO) { a.confirm(p.id, p.sas) }
                    val y = async(Dispatchers.IO) { b.confirm("laptop", p.sas) }
                    x.await(); y.await()
                    eventually(15_000, "connected") { a.devices().any { it.connected } && b.devices().any { it.connected } }
                    eventually(what = "phone's grants") { b.caps().grants.isNotEmpty() }
                }
            }
        }

        @AfterClass @JvmStatic fun down() = runBlocking { pc.stop(); phone.stop() }
    }

    @Test
    fun `exit codes mean what the spec says`() {
        val home = pc.options.home
        assertEquals(Exit.OK, cli(home, "status").code)

        // 2: bad usage — unknown command, missing required option, destructive without --confirm, bad grant mode.
        assertEquals(Exit.USAGE, cli(home, "frobnicate").code)
        assertEquals(Exit.USAGE, cli(home, "send", "x.txt").code)
        assertEquals(Exit.USAGE, cli(home, "devices", "delete", "pixel").code)
        assertEquals(Exit.USAGE, cli(home, "caps", "panic").code)
        assertEquals(Exit.USAGE, cli(home, "status", "--wat").code)
        assertEquals(Exit.USAGE, cli(home, "caps", "grant", "pixel", "clip.read", "--mode", "sometimes").code)

        // 3: daemon unreachable — no port file, or a port nobody listens on.
        val empty = tempDir("nohome")
        val r3 = cli(empty, "status")
        assertEquals(Exit.UNREACHABLE, r3.code, r3.toString())
        assertTrue("connect daemon start" in r3.err)
        val dead = tempDir("deadhome")
        Files.writeString(dead.resolve("api.port"), ServerSocket(0).use { it.localPort }.toString())
        Files.writeString(dead.resolve("api.token"), "x")
        assertEquals(Exit.UNREACHABLE, cli(dead, "devices").code)

        // 4: permission denied — token unreadable, wrong token, or a member editing grants.
        val noToken = tempDir("notoken")
        Files.writeString(noToken.resolve("api.port"), pc.api.port.toString())
        val r4 = cli(noToken, "status")
        assertEquals(Exit.DENIED, r4.code)
        assertTrue("api.token" in r4.err, r4.err)
        val badToken = tempDir("badtoken")
        Files.writeString(badToken.resolve("api.port"), pc.api.port.toString())
        Files.writeString(badToken.resolve("api.token"), "0".repeat(64))
        assertEquals(Exit.DENIED, cli(badToken, "status").code)
        assertEquals(Exit.DENIED, cli(phone.options.home, "caps", "grant", "laptop", "clip.read", "--over", "self").code)

        // 1: an error — unknown device (404 lists known names), unsupported command.
        val r1 = cli(home, "ring", "toaster")
        assertEquals(Exit.ERROR, r1.code)
        assertTrue("pixel" in r1.err, r1.err)
        assertEquals(Exit.ERROR, cli(home, "pull", "pixel:DCIM", "./x").code)

        // Prefix resolution: `pixel` → the paired device; help is exit 0.
        assertEquals(Exit.OK, cli(home, "ring", "pix").code)
        assertEquals(Exit.OK, cli(home, "--help").code)
        assertEquals(Exit.OK, cli(home, "send", "--help").code)
    }

    @Test
    fun `every read command takes --json and prints valid JSON on stdout`() {
        val reads = COMMANDS.filter { it.read }
        assertTrue(reads.size >= 12, "read commands: ${reads.map { it.name }}")
        reads.forEach { assertTrue("json" in it.allFlags, "${it.name} lacks --json") }
        val needsArgs = mapOf(
            "diagnose" to listOf("pixel"),
            "latency" to listOf("--peer", "pixel", "--count", "3"),
        )
        // watch streams forever (tested below); clip needs the Phase 2 clipboard plugin.
        val skip = setOf("watch", "clip", "clip history")
        for (c in reads.filter { it.name !in skip }) {
            val r = cli(pc.options.home, *c.path.toTypedArray(), *(needsArgs[c.name] ?: emptyList()).toTypedArray(), "--json")
            assertEquals(Exit.OK, r.code, "${c.name}: $r")
            val parsed = runCatching { ApiJson.json.parseToJsonElement(r.out) }
            assertTrue(parsed.isSuccess, "${c.name} printed non-JSON: ${r.out.take(200)}")
        }
        // The agent-driving example: status --json | jq '.devices[] | select(.batteryPct < 20)'
        val status = ApiJson.json.parseToJsonElement(cli(pc.options.home, "status", "--json").out)
        val low = status.jsonObject["devices"]!!.jsonArray.filter { (it.jsonObject["batteryPct"]?.jsonPrimitive?.content?.toIntOrNull() ?: 100) < 20 }
        assertEquals(listOf("pixel"), low.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    @Test
    fun `send --json keeps stdout pure while progress goes to stderr`() {
        val f = tempDir("cli-src").resolve("build.apk")
        Files.write(f, Random(3).nextBytes(3 * 1024 * 1024))
        val r = cli(pc.options.home, "send", f.toString(), "--to", "pix", "--json", interactive = true)
        assertEquals(Exit.OK, r.code, r.toString())
        val arr = ApiJson.json.parseToJsonElement(r.out) as JsonArray
        assertEquals("COMPLETE", arr.single().jsonObject["state"]!!.jsonPrimitive.content)
        assertTrue(Files.exists(recv.resolve("build.apk")))
        assertEquals(Files.readAllBytes(f).toList(), Files.readAllBytes(recv.resolve("build.apk")).toList())

        // Human mode: a progress bar on stderr, a summary on stdout.
        val g = tempDir("cli-src2").resolve("notes.txt")
        Files.writeString(g, "hello ".repeat(100_000))
        val h = cli(pc.options.home, "send", g.toString(), "--to", "pixel", interactive = true)
        assertEquals(Exit.OK, h.code, h.toString())
        assertTrue(h.out.startsWith("sent notes.txt"), h.out)
        assertTrue("%" in h.err && "[" in h.err, "progress bar on stderr: ${h.err}")

        // --queue returns immediately with the transfer ids.
        val q = cli(pc.options.home, "send", g.toString(), "--to", "pixel", "--queue", "--json")
        assertEquals(Exit.OK, q.code)
        assertTrue((ApiJson.json.parseToJsonElement(q.out) as JsonArray).single().jsonObject.containsKey("transferId"))
    }

    @Test
    fun `watch --json streams one event per line`() = runBlocking {
        val o = ByteArrayOutputStream()
        val env = CliEnv(PrintStream(o, true), PrintStream(ByteArrayOutputStream(), true), pc.options.home, false)
        val t = Thread { runCli(arrayOf("watch", "fleet.*", "--json"), env) }.apply { isDaemon = true; start() }
        eventually(what = "watch subscribed") { pc.api.eventClients >= 1 }
        pc.node.events.emit("fleet.test", kotlinx.serialization.json.buildJsonObject { })
        pc.node.events.emit("files.ignored", kotlinx.serialization.json.buildJsonObject { })
        pc.node.events.emit("fleet.test2", kotlinx.serialization.json.buildJsonObject { })
        eventually(what = "two lines") { o.toString().lines().count { it.isNotBlank() } >= 2 }
        val lines = o.toString().lines().filter { it.isNotBlank() }.map { ApiJson.json.parseToJsonElement(it).jsonObject["topic"]!!.jsonPrimitive.content }
        assertEquals(listOf("fleet.test", "fleet.test2"), lines.take(2))
        t.interrupt()
        Unit
    }

    @Suppress("unused") private fun JsonElement.str(k: String) = jsonObject[k]?.jsonPrimitive?.content
}
