package dev.connect.daemon

import dev.connect.api.client.ApiException
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.ApiPaths
import dev.connect.api.model.EventDto
import dev.connect.core.envelope.Platform
import dev.connect.core.eventually
import dev.connect.core.plugin.ConsoleLogger
import dev.connect.core.session.crypto.InMemorySecretStore
import dev.connect.core.sqliteIn
import dev.connect.core.tempDir
import dev.connect.daemon.api.OwnerOnlyFiles
import dev.connect.daemon.desktop.JmdnsDiscovery
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.fleet.FleetState
import dev.connect.plugins.fleet.StaticFleetProbe
import dev.connect.plugins.ping.PingPlugin
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CompletionStage
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** local-api-cli.md §Testing, plus the whole phone↔PC flow driven only through the API. */
class DaemonApiTest {
    private val running = mutableListOf<Daemon>()
    private val clients = mutableListOf<ConnectClient>()

    @AfterTest fun tearDown() = runBlocking {
        clients.forEach { runCatching { it.close() } }
        running.forEach { runCatching { it.stop() } }
    }

    private fun daemon(
        name: String,
        platform: Platform = Platform.WINDOWS,
        apiPort: Int = 0,
        recv: Path? = null,
        injector: dev.connect.core.input.InputInjector? = null,
    ): Daemon {
        val home = tempDir("home-$name")
        if (recv != null) {
            Files.writeString(home.resolve("config.toml"), """
                [node]
                display_name = "$name"
                role = "${if (platform == Platform.ANDROID) "member" else "admin"}"
                [discovery]
                mdns = false
                [plugins.files]
                destination = "${recv.toString().replace("\\", "/")}"
            """.trimIndent())
        }
        val d = Daemon(DaemonOptions(
            home = home, platform = platform, secretStore = InMemorySecretStore(), dbFactory = sqliteIn(home),
            appVersion = "test", log = ConsoleLogger.named(name), displayNameDefault = name,
            plugins = {
                listOf(
                    FilesPlugin(), PingPlugin(), FleetPlugin(StaticFleetProbe(FleetState(batteryPct = 80, appVersion = "test"))),
                    dev.connect.plugins.input.InputPlugin(injector),
                )
            },
            apiPort = apiPort, listenPort = 0,
        ))
        running += d
        return d
    }

    private fun client(d: Daemon) = ConnectClient.fromHome(d.options.home).also { clients += it }

    private fun rawGet(port: Int, path: String, headers: Map<String, String>): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        headers.forEach { (k, v) -> b.header(k, v) }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `token required, token file owner-only, loopback only`() = runBlocking {
        val d = daemon("pc"); d.start()
        val port = d.api.port
        val none = rawGet(port, "/v1/health", emptyMap())
        assertEquals(401, none.statusCode())
        assertTrue(none.headers().firstValue("content-type").get().startsWith("application/problem+json"))
        assertEquals(401, rawGet(port, "/v1/health", mapOf("Authorization" to "Bearer nope")).statusCode())
        val token = Files.readString(d.api.tokenFile).trim()
        assertEquals(200, rawGet(port, "/v1/health", mapOf("Authorization" to "Bearer $token")).statusCode())
        // A browser tab (Origin header) is refused even if it somehow had the token.
        assertEquals(403, rawGet(port, "/v1/health", mapOf("Authorization" to "Bearer $token", "Origin" to "http://evil.example")).statusCode())
        assertTrue(OwnerOnlyFiles.isOwnerOnly(d.api.tokenFile), "token file must be user-only")
        assertEquals(64, token.length) // 32 random bytes

        // Loopback only: the same port on a LAN address must refuse the connection.
        // Windows retries a refused SYN twice (~2 s) before reporting it, so the timeout must outlast that or a
        // refusal shows up as SocketTimeoutException.
        val lan = JmdnsDiscovery.lanAddresses().firstOrNull()
        if (lan != null) {
            assertFailsWith<ConnectException> { Socket().use { it.connect(InetSocketAddress(lan, port), 5000) } }
        }
    }

    /** Records what a remote device made this one do. */
    private class RecordingInjector(@Volatile var on: Boolean = true) : dev.connect.core.input.InputInjector {
        val log: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override val ready get() = on
        override fun move(dx: Float, dy: Float) { log += "move $dx $dy" }
        override fun button(button: Int, down: Boolean) { log += "button $button $down" }
        override fun scroll(dx: Float, dy: Float) { log += "scroll $dx $dy" }
        override fun key(code: Int, down: Boolean) { log += "key $code $down" }
        override fun text(s: String) { log += "text $s" }
    }

    private suspend fun pairPcAndPhone(pc: Daemon, phone: Daemon) = kotlinx.coroutines.coroutineScope {
        val pcApi = client(pc); val phoneApi = client(phone)
        val outgoing = pcApi.pair("127.0.0.1:${phone.transport.listenPort}")
        eventually(what = "phone sees the request") { phoneApi.pairings().isNotEmpty() }
        val a = async(Dispatchers.IO) { pcApi.confirm("phone", sas = outgoing.sas) }
        val b = async(Dispatchers.IO) { phoneApi.confirm("pc", sas = outgoing.sas) }
        assertTrue(a.await().ok && b.await().ok)
        eventually(15_000, "connected both ways") {
            pcApi.devices().any { it.name == "phone" && it.connected } && phoneApi.devices().any { it.name == "pc" && it.connected }
        }
    }

    @Test
    fun `a phone drives the PC through the input pipe, and a dropped pipe releases held keys`() = runBlocking {
        val inj = RecordingInjector()
        val pc = daemon("pc", Platform.WINDOWS, injector = inj)
        val phone = daemon("phone", Platform.ANDROID)
        pc.start(); phone.start()
        pairPcAndPhone(pc, phone)
        client(phone).input("pc") {
            move(3f, -2f)
            scroll(0f, 1f)
            button(0, true); button(0, false)
            key(0xE0, true) // Ctrl held when the pipe closes
            text("hi there")
        }
        eventually(10_000, "PC applied every event") {
            inj.log.containsAll(listOf("move 3.0 -2.0", "scroll 0.0 1.0", "button 0 true", "button 0 false", "key 224 true", "text hi there", "key 224 false"))
        }
        // Order on the reliable stream is preserved: the release comes after the press.
        assertTrue(inj.log.indexOf("key 224 false") > inj.log.indexOf("key 224 true"))
    }

    @Test
    fun `a target that can't apply input says so, and says so again once it can`() = runBlocking {
        val inj = RecordingInjector(on = false)
        val pc = daemon("pc", Platform.WINDOWS, injector = inj)
        val phone = daemon("phone", Platform.ANDROID)
        pc.start(); phone.start()
        pairPcAndPhone(pc, phone)
        val pcId = client(pc).state().node.id // the status map is keyed by node id, as the UI asks for it
        fun ready() = runBlocking {
            val stats = client(phone).pluginCommand("input", "stats") as kotlinx.serialization.json.JsonObject
            (stats["peers"] as kotlinx.serialization.json.JsonObject)[pcId]?.toString()
        }
        client(phone).input("pc") { button(0, true); button(0, false) }
        eventually(10_000, "the phone learns the PC is not applying input") { ready() == "false" }
        assertTrue(inj.log.isEmpty(), "nothing is applied while not ready")
        inj.on = true
        client(phone).input("pc") { move(1f, 1f) }
        eventually(10_000, "the phone learns it is applied now") { ready() == "true" && inj.log.isNotEmpty() }
    }

    @Test
    fun `settings edit config toml in place and flag a restart`() = runBlocking {
        val d = daemon("pc"); d.start()
        val c = client(d)
        val before = c.settings()
        assertEquals("pc", before.name)
        assertFalse(before.restartNeeded)
        val dest = d.options.home.resolve("inbox").toAbsolutePath().toString()
        val after = c.updateSettings(dev.connect.api.model.SettingsUpdate(name = "Desk", autoAccept = false, destination = dest))
        assertEquals("Desk", after.name)
        assertFalse(after.autoAccept)
        assertEquals(dest, after.destination)
        assertTrue(after.restartNeeded)
        val text = Files.readString(d.options.home.resolve("config.toml"))
        assertTrue(text.contains("# FR-5.4"), "comments survive")
        val bad = assertFailsWith<ApiException> { c.updateSettings(dev.connect.api.model.SettingsUpdate(destination = "relative/dir")) }
        assertEquals(400, bad.problem.status)
        assertEquals("Desk", c.settings().name, "a refused change writes nothing")
    }

    @Test
    fun `port in use falls back to the next and the client finds it`() = runBlocking {
        val p = ServerSocket(0).use { it.localPort }
        ServerSocket().use { blocker ->
            blocker.bind(InetSocketAddress("127.0.0.1", p))
            val d = daemon("pc", apiPort = p); d.start()
            assertTrue(d.api.port in (p + 1)..(p + 10), "fell back from $p to ${d.api.port}")
            assertEquals(d.api.port.toString(), Files.readString(d.options.home.resolve(ApiPaths.PORT_FILE)).trim())
            assertEquals("ok", client(d).health().status)
        }
    }

    @Test
    fun `generated OpenAPI covers every registered route`() = runBlocking {
        val d = daemon("pc"); d.start()
        val spec = client(d).openApi()
        val documented = spec["paths"]!!.jsonObject.flatMap { (path, ops) -> ops.jsonObject.keys.map { "${it.uppercase()} $path" } }.toSet()
        val installed = d.api.installedRoutes().toSet()
        assertTrue(installed.size >= 30, "routes: $installed")
        assertEquals(installed, documented, "spec and routes differ")
        // Every listed endpoint from local-api-cli.md is present.
        for (r in listOf("GET /v1/state", "GET /v1/health", "GET /v1/devices", "GET /v1/devices/{id}", "POST /v1/devices/pair",
            "POST /v1/devices/{id}/confirm", "DELETE /v1/devices/{id}", "POST /v1/devices/{id}/ring", "GET /v1/caps",
            "PUT /v1/caps/{subject}/{object}/{cap}", "DELETE /v1/caps/{subject}/{object}/{cap}", "POST /v1/caps/panic",
            "GET /v1/transfers", "POST /v1/transfers", "POST /v1/transfers/{id}/pause", "POST /v1/transfers/{id}/resume",
            "POST /v1/transfers/{id}/cancel", "GET /v1/clipboard", "PUT /v1/clipboard", "GET /v1/clipboard/history",
            "POST /v1/input/cross", "GET /v1/input/layout", "PUT /v1/input/layout", "GET /v1/plugins", "POST /v1/plugins/{id}/restart",
            "GET /v1/stats/latency", "GET /v1/stats/transport", "GET /v1/audit", "GET /v1/events", "GET /v1/openapi.json")) {
            assertTrue(r in documented, "missing $r")
        }
        // Schemas come from the real DTOs.
        val schemas = spec["components"]!!.jsonObject["schemas"]!!.jsonObject
        assertTrue("StateSnapshot" in schemas && "DeviceView" in schemas && "Problem" in schemas)
    }

    @Test
    fun `events reach subscribers and topic filtering is server-side`() = runBlocking {
        val d = daemon("pc"); d.start()
        val c = client(d)
        val filtered = Collections.synchronizedList(mutableListOf<EventDto>())
        val all = Collections.synchronizedList(mutableListOf<EventDto>())
        val j1 = launch(Dispatchers.IO) { c.events("files.*").collect { filtered += it } }
        val j2 = launch(Dispatchers.IO) { c.events().collect { all += it } }
        eventually(what = "two subscribers") { d.api.eventClients == 2 }
        repeat(50) { i ->
            d.node.events.emit("files.progress", buildJsonObject { put("i", i) })
            d.node.events.emit("input.cross", buildJsonObject { put("i", i) })
        }
        eventually(what = "all events delivered") { filtered.size == 50 && all.count { it.topic.startsWith("files.") || it.topic.startsWith("input.") } == 100 }
        assertTrue(filtered.all { it.topic == "files.progress" }, "a files.* subscriber must receive no input.*")
        assertEquals((0 until 50).toList(), filtered.map { it.data.jsonObject["i"]!!.jsonPrimitive.content.toInt() })
        j1.cancel(); j2.cancel()
    }

    @Test
    fun `a client that stops reading is dropped as slow_consumer and memory stays flat`() = runBlocking {
        val d = daemon("pc"); d.start()
        val token = Files.readString(d.api.tokenFile).trim()
        // java.net.http's WebSocket delivers nothing until request(n) is called; we never call it after open.
        val ws = HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", "Bearer $token")
            .buildAsync(URI("ws://127.0.0.1:${d.api.port}/v1/events"), object : WebSocket.Listener {
                override fun onOpen(webSocket: WebSocket) {}
                override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? = null
            }).join()
        eventually(what = "subscriber attached") { d.api.eventClients == 1 }
        val rt = Runtime.getRuntime()
        System.gc(); val before = rt.totalMemory() - rt.freeMemory()
        val pad = "x".repeat(2048)
        var sent = 0
        while (d.api.eventClients > 0 && sent < 400_000) {
            repeat(200) { d.node.events.emit("files.progress", buildJsonObject { put("n", sent++); put("pad", pad) }) }
            delay(1)
        }
        eventually(what = "slow consumer dropped") { d.api.eventClients == 0 }
        System.gc(); val after = rt.totalMemory() - rt.freeMemory()
        println("slow consumer dropped after $sent events; heap delta ${(after - before) / 1024} KB")
        assertTrue(after - before < 64L * 1024 * 1024, "heap grew ${(after - before) / 1024 / 1024} MB")
        ws.abort()
    }

    @Test
    fun `phone and PC pair, transfer, ring and measure latency through the API only`() = runBlocking {
        val recv = tempDir("phone-recv")
        val pc = daemon("pc", Platform.WINDOWS, recv = tempDir("pc-recv"))
        val phone = daemon("phone", Platform.ANDROID, recv = recv)
        pc.start(); phone.start()
        val pcApi = client(pc); val phoneApi = client(phone)
        assertTrue(pcApi.node().admin); assertFalse(phoneApi.node().admin)

        val pairingEvent = phoneApi.events("pairing.*")
        val waitPairing = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { pairingEvent.first() } }
        eventually(what = "phone subscribed") { phone.api.eventClients == 1 }
        val outgoing = pcApi.pair("127.0.0.1:${phone.transport.listenPort}")
        val ev = waitPairing.await()
        assertEquals("pairing.request", ev.topic)
        val incoming = phoneApi.pairings().single()
        assertEquals(outgoing.sas, incoming.sas, "both screens show the same SAS")
        assertEquals(outgoing.sas, ev.data.jsonObject["sas"]!!.jsonPrimitive.content)

        // A typo'd SAS is refused without pairing anything.
        val wrong = (outgoing.sas.toInt() + 1).toString().padStart(6, '0').takeLast(6)
        val e = assertFailsWith<ApiException> { phoneApi.confirm("pc", sas = wrong) }
        assertEquals(409, e.problem.status)

        val a = async(Dispatchers.IO) { pcApi.confirm("phone", sas = outgoing.sas) }
        val b = async(Dispatchers.IO) { phoneApi.confirm("pc", sas = incoming.sas) }
        assertTrue(a.await().ok && b.await().ok)
        eventually(15_000, "connected both ways") {
            pcApi.devices().any { it.name == "phone" && it.connected } && phoneApi.devices().any { it.name == "pc" && it.connected }
        }

        // Members cannot edit grants: 403 → CLI exit code 4.
        val denied = assertFailsWith<ApiException> { phoneApi.grant("pc", "phone", "clip.read") }
        assertEquals(403, denied.problem.status)
        assertTrue(pcApi.caps().grants.any { it.cap == "file.recv" && it.valid })

        // Send a file; follow progress on the event stream; verify the bytes on the phone side.
        val src = tempDir("src").resolve("photo.bin")
        Files.write(src, Random(7).nextBytes(5 * 1024 * 1024 + 123))
        val done = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            withTimeout(60_000) { phoneApi.events("files.complete").first() }
        }
        eventually(what = "phone files subscriber") { phone.api.eventClients >= 1 }
        val key = "send-photo-1"
        val sent = pcApi.send(src.toString(), "pho", idempotencyKey = key)
        assertEquals(sent.transferId, pcApi.send(src.toString(), "pho", idempotencyKey = key).transferId, "Idempotency-Key replays")
        done.await()
        val received = recv.resolve("photo.bin")
        eventually(what = "file finalized") { Files.exists(received) }
        assertEquals(sha256(src), sha256(received))
        eventually(what = "sender sees COMPLETE") { pcApi.transfers().first { it.transferId == sent.transferId }.state == "COMPLETE" }

        // Ring the phone; it hears about it on its event stream.
        val ring = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { phoneApi.events("fleet.ring").first() } }
        eventually { phone.api.eventClients >= 1 }
        pcApi.ring("phone")
        assertEquals("fleet.ring", ring.await().topic)

        // Fleet state from the phone shows up in the PC's device list.
        eventually(what = "battery visible") { pcApi.devices().first { it.name == "phone" }.batteryPct == 80 }

        val lat = pcApi.latency("phone", 5)
        assertEquals(5, lat.samples)
        assertTrue(lat.p50Micros > 0)

        // Unknown device → 404 listing known names; full snapshot works.
        val nf = assertFailsWith<ApiException> { pcApi.device("tablet") }
        assertEquals(404, nf.problem.status)
        assertTrue(nf.problem.candidates!!.contains("phone"))
        val snap = pcApi.state()
        assertEquals(1, snap.devices.count { it.paired })
        assertTrue(snap.transfers.isNotEmpty())
    }

    private fun sha256(p: Path) = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }
}
