package dev.connect.daemon.api

import dev.connect.api.model.ApiJson
import dev.connect.api.model.ApiPaths
import dev.connect.api.model.EventDto
import dev.connect.api.model.Problem
import dev.connect.daemon.Daemon
import dev.connect.plugins.input.InputPlugin
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** An error the handler wants reported as an RFC 7807 problem. */
class ApiProblem(
    val status: HttpStatusCode,
    val title: String,
    val detail: String? = null,
    val kind: String = "about:blank",
    val candidates: List<String>? = null,
) : Exception(detail ?: title)

/** A finished response. Handlers return these so the idempotency cache can replay them byte-for-byte. */
class Reply(val status: HttpStatusCode, val text: String, val contentType: ContentType = ContentType.Application.Json)

inline fun <reified T> reply(value: T, status: HttpStatusCode = HttpStatusCode.OK) =
    Reply(status, ApiJson.json.encodeToString(kotlinx.serialization.serializer<T>(), value))

/**
 * The local API: loopback-only Ktor server, bearer token from a user-only file, REST + one WebSocket, a generated
 * OpenAPI document. local-api-cli.md.
 */
class ApiServer(private val daemon: Daemon, private val home: Path, private val preferredPort: Int) {
    private val log = daemon.log
    private var server: EmbeddedServer<*, *>? = null
    @Volatile var port: Int = 0; private set
    val token: String = newToken()
    val operations = mutableListOf<Operation>()
    private val idempotency = IdempotencyCache()
    private val clientCount = AtomicInteger()
    val eventClients: Int get() = clientCount.get()

    val tokenFile: Path get() = home.resolve(ApiPaths.TOKEN_FILE)
    val portFile: Path get() = home.resolve(ApiPaths.PORT_FILE)

    fun start() {
        Files.createDirectories(home)
        OwnerOnlyFiles.write(tokenFile, token.toByteArray())
        // 47600 → 47601…47610 (local-api-cli.md); the same ten-port window above any configured port.
        val candidates = if (preferredPort == 0) listOf(0) else (preferredPort..preferredPort + FALLBACK_SPAN).toList()
        var last: Throwable? = null
        for (p in candidates) {
            // Probe first: CIO reports bind failures asynchronously on some platforms.
            if (p != 0 && !portFree(p)) { log.info("api port $p in use, trying next"); continue }
            try {
                val s = embeddedServer(CIO, port = p, host = LOOPBACK) { module() }
                s.start(wait = false)
                server = s
                port = if (p == 0) kotlinx.coroutines.runBlocking { s.engine.resolvedConnectors().first().port } else p
                OwnerOnlyFiles.write(portFile, port.toString().toByteArray())
                log.info("local API on http://$LOOPBACK:$port (token in $tokenFile)")
                return
            } catch (e: BindException) {
                last = e
            } catch (e: Exception) {
                if (e.cause is BindException) last = e else throw e
            }
        }
        throw IllegalStateException("no free local API port in $preferredPort..${preferredPort + FALLBACK_SPAN}", last)
    }

    /** Every route Ktor actually serves, as "METHOD /path" — the OpenAPI coverage test compares this with [operations]. */
    fun installedRoutes(): List<String> {
        val app = server?.application ?: return emptyList()
        val root = app.pluginOrNull(io.ktor.server.routing.RoutingRoot) ?: return emptyList()
        return root.getAllRoutes().mapNotNull { r ->
            val s = r.toString()
            val method = Regex("\\(method:(\\w+)\\)").find(s)?.groupValues?.get(1) ?: return@mapNotNull null
            val path = s.split('/').filter { it.isNotEmpty() && !it.startsWith("(") }.joinToString("/", prefix = "/")
            "$method $path"
        }.distinct()
    }

    fun stop() {
        server?.stop(200, 1000)
        server = null
        runCatching { Files.deleteIfExists(portFile) }
    }

    private fun portFree(p: Int): Boolean = runCatching {
        ServerSocket().use { it.reuseAddress = false; it.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), p)) }
    }.isSuccess

    // ------------------------------------------------------------------------------------------ Ktor module

    private fun Application.module() {
        install(ContentNegotiation) { json(ApiJson.json) }
        install(WebSockets) {
            pingPeriod = 15.seconds
            timeout = 45.seconds
            maxFrameSize = 1L shl 20
        }
        // Every request, including the WebSocket upgrade, needs the token. A browser tab can reach loopback; it
        // cannot read a 0600 file. Requests carrying an Origin header come from a browser and are refused outright.
        intercept(ApplicationCallPipeline.Plugins) {
            val auth = call.request.header("Authorization")
            val ok = auth != null && auth.startsWith("Bearer ") &&
                MessageDigest.isEqual(auth.removePrefix("Bearer ").trim().toByteArray(), token.toByteArray())
            when {
                call.request.header("Origin") != null -> {
                    respondProblem(call, Problem(title = "Forbidden", status = 403, detail = "browser origins are not allowed", type = TYPE + "forbidden"))
                    finish()
                }
                !ok -> {
                    respondProblem(call, Problem(title = "Unauthorized", status = 401,
                        detail = "send Authorization: Bearer <token from $tokenFile>", type = TYPE + "unauthorized"))
                    finish()
                }
            }
        }
        routing {
            val api = ApiRoutes(this, operations, idempotency)
            Routes(daemon, this@ApiServer).install(api)
            api.op(HttpMethod.Get, "/v1/openapi.json", "This document, generated from the registered routes", "meta",
                response = JsonObject.serializer()) {
                reply(OpenApi.document(operations, daemon.options.appVersion))
            }
            eventStream()
            inputStream()
        }
    }

    /** `GET /v1/events?topics=files.*,input.*` — server-side glob filtering, bounded per-client buffer. */
    private fun Route.eventStream() {
        operations += Operation("GET", "/v1/events", "WebSocket event stream (upgrade). Optional ?topics= glob list",
            "events", null, EventDto.serializer(), listOf("topics"), 101)
        webSocket("/v1/events") {
            val filter = TopicFilter.parse(call.request.queryParameters["topics"])
            val buffer = Channel<EventDto>(CLIENT_BUFFER)
            clientCount.incrementAndGet()
            var slow = false
            val collector = launch {
                daemon.node.events.events.collect { e ->
                    if (!filter.matches(e.topic)) return@collect
                    if (buffer.trySend(EventDto(e.topic, e.ts, e.data)).isFailure) {
                        // Never grow without bound: drop the client (local-api-cli.md "slow consumer").
                        slow = true
                        buffer.close()
                        this@webSocket.outgoing.trySend(Frame.Close(CloseReason(ApiPaths.CLOSE_SLOW_CONSUMER, ApiPaths.SLOW_CONSUMER)))
                        this@webSocket.cancel()
                    }
                }
            }
            try {
                for (e in buffer) outgoing.send(Frame.Text(ApiJson.json.encodeToString(EventDto.serializer(), e)))
                if (slow) close(CloseReason(ApiPaths.CLOSE_SLOW_CONSUMER, ApiPaths.SLOW_CONSUMER))
            } finally {
                collector.cancel()
                clientCount.decrementAndGet()
                if (slow) log.warn("event client dropped: slow_consumer")
            }
        }
    }

    /**
     * `GET /v1/input/stream?to=<device>` — the UI's input pipe (app-shell.md "Controls"). One WebSocket for the
     * session instead of an HTTP request per event: text frames, one event each, space-separated —
     * `m dx dy` · `s dx dy` · `b button 1|0` · `k hidcode 1|0` · `t text…`. Parsing is a split, no JSON.
     */
    private fun Route.inputStream() {
        operations += Operation("GET", "/v1/input/stream", "WebSocket input pipe to a connected device (upgrade). ?to= device",
            "input", null, null, listOf("to"), 101)
        webSocket("/v1/input/stream") {
            val input = daemon.node.host.plugin(InputPlugin.ID) as? InputPlugin
            val to = call.request.queryParameters["to"]?.let { ref -> daemon.node.peers.resolve(ref).singleOrNull()?.nodeId }
            if (input == null || to == null) {
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, if (input == null) "no input plugin" else "unknown device"))
                return@webSocket
            }
            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                runCatching { dispatchInput(input, to, frame.readText()) }.onFailure { log.debug("input frame: ${it.message}") }
            }
            input.source.releaseFrom(to)
        }
    }

    private suspend fun dispatchInput(input: InputPlugin, to: String, line: String) {
        val p = line.split(' ', limit = 3)
        when (p[0]) {
            "m" -> input.source.move(to, p[1].toFloat(), p[2].toFloat())
            "s" -> input.source.scroll(to, p[1].toFloat(), p[2].toFloat())
            "b" -> input.source.button(to, p[1].toInt(), p[2] == "1")
            "k" -> input.source.key(to, p[1].toInt(), p[2] == "1")
            "t" -> input.source.text(to, line.substring(2))
        }
    }

    companion object {
        const val LOOPBACK = "127.0.0.1"
        const val CLIENT_BUFFER = 512
        const val FALLBACK_SPAN = ApiPaths.PORT_FALLBACK_LAST - ApiPaths.DEFAULT_PORT
        const val TYPE = "https://connect.local/problems/"

        private fun newToken(): String {
            val b = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return b.joinToString("") { "%02x".format(it) }
        }

        suspend fun respondProblem(call: io.ktor.server.application.ApplicationCall, p: Problem) {
            call.respondText(ApiJson.json.encodeToString(Problem.serializer(), p), PROBLEM_JSON, HttpStatusCode.fromValue(p.status))
        }

        val PROBLEM_JSON = ContentType("application", "problem+json")
    }
}

/** Server-side topic filter: comma-separated globs where `*` matches any run of characters. */
class TopicFilter private constructor(private val patterns: List<Regex>?) {
    fun matches(topic: String) = patterns == null || patterns.any { it.matches(topic) }

    companion object {
        fun parse(spec: String?): TopicFilter {
            val globs = spec?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            if (globs.isNullOrEmpty()) return TopicFilter(null)
            return TopicFilter(globs.map { g -> Regex(g.split('*').joinToString(".*") { Regex.escape(it) }) })
        }
    }
}

/**
 * Remembers the reply to a mutating request by its `Idempotency-Key` for ten minutes, so a retry replays it.
 * Ages are monotonic: a wall clock stepping forward an hour must not expire every key and re-run a retried send.
 */
class IdempotencyCache(private val ttlMs: Long = 10 * 60_000, private val max: Int = 1000) {
    private class Entry(val reply: Reply, val at: Long)
    private val map = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > max
    }

    @Synchronized fun get(key: String): Reply? {
        val e = map[key] ?: return null
        if ((System.nanoTime() - e.at) / 1_000_000 > ttlMs) { map.remove(key); return null }
        return e.reply
    }

    @Synchronized fun put(key: String, r: Reply) { map[key] = Entry(r, System.nanoTime()) }
}

/**
 * Route registration that records every operation for the OpenAPI document as it installs the Ktor route,
 * converts [ApiProblem]s to RFC 7807, and applies `Idempotency-Key` to mutating methods.
 */
class ApiRoutes(private val root: Route, private val ops: MutableList<Operation>, private val cache: IdempotencyCache) {
    fun op(
        method: HttpMethod,
        path: String,
        summary: String,
        tag: String,
        request: KSerializer<*>? = null,
        response: KSerializer<*>? = null,
        query: List<String> = emptyList(),
        status: Int = 200,
        handler: suspend RoutingContext.() -> Reply,
    ) {
        ops += Operation(method.value, path, summary, tag, request, response, query, status)
        root.route(path, method) {
            handle {
                val key = call.request.header("Idempotency-Key")?.takeIf { method != HttpMethod.Get }
                    ?.let { "${call.request.httpMethod.value} ${call.request.path()} $it" }
                key?.let { cache.get(it) }?.let { r -> call.respondText(r.text, r.contentType, r.status); return@handle }
                val r = try {
                    handler()
                } catch (p: ApiProblem) {
                    Reply(p.status, ApiJson.json.encodeToString(Problem.serializer(),
                        Problem(p.kind, p.title, p.status.value, p.detail, call.request.path(), p.candidates)), ApiServer.PROBLEM_JSON)
                } catch (e: kotlinx.serialization.SerializationException) {
                    problemReply(HttpStatusCode.BadRequest, "Bad request body", e.message, call.request.path())
                } catch (e: IllegalArgumentException) {
                    problemReply(HttpStatusCode.BadRequest, "Bad request", e.message, call.request.path())
                } catch (e: NoSuchElementException) {
                    problemReply(HttpStatusCode.NotFound, "Not found", e.message, call.request.path())
                } catch (e: dev.connect.core.plugin.CapabilityDenied) {
                    problemReply(HttpStatusCode.Forbidden, "Capability denied", e.message, call.request.path(), ApiServer.TYPE + "permission-denied")
                } catch (e: IllegalStateException) {
                    problemReply(HttpStatusCode.Conflict, "Not possible now", e.message, call.request.path())
                }
                if (key != null && r.status.value < 500) cache.put(key, r)
                call.respondText(r.text, r.contentType, r.status)
            }
        }
    }

    private fun problemReply(s: HttpStatusCode, title: String, detail: String?, path: String, kind: String = "about:blank") =
        Reply(s, ApiJson.json.encodeToString(Problem.serializer(), Problem(kind, title, s.value, detail, path)), ApiServer.PROBLEM_JSON)
}

/** Read and decode a JSON body with the API's lenient settings. */
suspend inline fun <reified T> RoutingContext.body(): T {
    val text = call.receiveText()
    return ApiJson.json.decodeFromString(kotlinx.serialization.serializer<T>(), text.ifBlank { "{}" })
}
