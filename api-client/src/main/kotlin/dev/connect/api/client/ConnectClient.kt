package dev.connect.api.client

import dev.connect.api.model.Ack
import dev.connect.api.model.ApiJson
import dev.connect.api.model.ApiPaths
import dev.connect.api.model.AuditView
import dev.connect.api.model.CapsMatrix
import dev.connect.api.model.ClipboardSet
import dev.connect.api.model.ClipboardView
import dev.connect.api.model.ConfirmRequest
import dev.connect.api.model.ConnectRequest
import dev.connect.api.model.CrossRequest
import dev.connect.api.model.DeviceView
import dev.connect.api.model.Diagnosis
import dev.connect.api.model.EventDto
import dev.connect.api.model.GrantRequest
import dev.connect.api.model.GrantView
import dev.connect.api.model.HealthView
import dev.connect.api.model.LatencyView
import dev.connect.api.model.MediaArt
import dev.connect.api.model.MediaView
import dev.connect.api.model.NodeInfo
import dev.connect.api.model.PairRequest
import dev.connect.api.model.PairingView
import dev.connect.api.model.PluginView
import dev.connect.api.model.Problem
import dev.connect.api.model.PromptAnswer
import dev.connect.api.model.PromptView
import dev.connect.api.model.RingRequest
import dev.connect.api.model.RoleRequest
import dev.connect.api.model.SendRequest
import dev.connect.api.model.SendResult
import dev.connect.api.model.SettingsUpdate
import dev.connect.api.model.SettingsView
import dev.connect.api.model.StateSnapshot
import dev.connect.api.model.TransferDto
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLPathPart
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.Closeable
import java.net.ConnectException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/** The daemon answered with an RFC 7807 problem. */
class ApiException(val problem: Problem) : Exception("${problem.title}${problem.detail?.let { ": $it" } ?: ""}")

/** Nothing listening — local-api-cli.md: the CLI exits 3. */
class DaemonUnreachable(msg: String, cause: Throwable? = null) : Exception(msg, cause)

/** Token file missing or unreadable — the CLI exits 4 with the expected path. */
class TokenUnavailable(val path: Path, cause: Throwable? = null) : Exception("cannot read API token at $path", cause)

/** The event stream was closed by the daemon because we read too slowly. */
class SlowConsumer : Exception("dropped by the daemon: slow_consumer")

/**
 * Client for the local API. The Island, the Android UI and the CLI all go through this — none of them may reach into
 * the daemon any other way (overview.md dependency rules).
 */
class ConnectClient(val port: Int, private val token: String, private val host: String = "127.0.0.1") : Closeable {
    private val http = HttpClient(CIO) {
        install(WebSockets)
        install(HttpTimeout) {
            connectTimeoutMillis = 2_000
            // Pairing confirmation waits for the other human (up to 120 s).
            requestTimeoutMillis = 150_000
            socketTimeoutMillis = 150_000
        }
        expectSuccess = false
    }
    private val base = "http://$host:$port"

    override fun close() = http.close()

    companion object {
        /** Reads `api.port` and `api.token` from [home] (default `~/.connect`). */
        fun fromHome(home: Path): ConnectClient {
            val tokenFile = home.resolve(ApiPaths.TOKEN_FILE)
            val portFile = home.resolve(ApiPaths.PORT_FILE)
            val port = runCatching { String(Files.readAllBytes(portFile), Charsets.UTF_8).trim().toInt() }.getOrNull()
                ?: throw DaemonUnreachable("daemon not running — `connect daemon start` (no $portFile)")
            val token = try { String(Files.readAllBytes(tokenFile), Charsets.UTF_8).trim() } catch (e: Exception) { throw TokenUnavailable(tokenFile, e) }
            if (token.isEmpty()) throw TokenUnavailable(tokenFile)
            return ConnectClient(port, token)
        }

        /** `-Dconnect.home` (or a launcher's `--home`), then `CONNECT_HOME`, then `~/.connect`. */
        fun defaultHome(): Path = (System.getProperty("connect.home") ?: System.getenv("CONNECT_HOME"))
            ?.let { java.nio.file.Paths.get(it) } ?: java.nio.file.Paths.get(System.getProperty("user.home"), ".connect")
    }

    // ------------------------------------------------------------------------------------------ transport

    suspend fun <T> call(method: HttpMethod, path: String, out: KSerializer<T>, body: String? = null, idempotencyKey: String? = null): T {
        val resp = try {
            http.request("$base$path") {
                this.method = method
                header("Authorization", "Bearer $token")
                idempotencyKey?.let { header("Idempotency-Key", it) }
                if (body != null) setBody(TextContent(body, ContentType.Application.Json))
            }
        } catch (e: ConnectException) {
            throw DaemonUnreachable("daemon not running on port $port — `connect daemon start`", e)
        } catch (e: java.nio.channels.UnresolvedAddressException) {
            throw DaemonUnreachable("daemon address unresolved", e)
        }
        val text = resp.bodyAsText()
        if (resp.status.value >= 400) {
            val p = runCatching { ApiJson.json.decodeFromString(Problem.serializer(), text) }
                .getOrElse { Problem(title = resp.status.description, status = resp.status.value, detail = text.take(500)) }
            throw ApiException(p)
        }
        return ApiJson.json.decodeFromString(out, text.ifBlank { "null" })
    }

    private inline fun <reified B> enc(b: B): String = ApiJson.json.encodeToString(kotlinx.serialization.serializer<B>(), b)
    private fun seg(s: String) = s.encodeURLPathPart()

    suspend fun raw(method: HttpMethod, path: String, body: JsonElement? = null): JsonElement =
        call(method, path, JsonElement.serializer(), body?.toString())

    // ------------------------------------------------------------------------------------------ state

    suspend fun state() = call(HttpMethod.Get, "/v1/state", StateSnapshot.serializer())
    suspend fun health() = call(HttpMethod.Get, "/v1/health", HealthView.serializer())
    suspend fun node() = call(HttpMethod.Get, "/v1/node", NodeInfo.serializer())
    suspend fun setRole(admin: Boolean) = call(HttpMethod.Put, "/v1/node/role", NodeInfo.serializer(), enc(RoleRequest(admin)))
    suspend fun shutdown() = call(HttpMethod.Post, "/v1/node/shutdown", Ack.serializer())
    suspend fun settings() = call(HttpMethod.Get, "/v1/settings", SettingsView.serializer())
    suspend fun updateSettings(change: SettingsUpdate) =
        call(HttpMethod.Put, "/v1/settings", SettingsView.serializer(), enc(change))
    suspend fun openApi() = call(HttpMethod.Get, "/v1/openapi.json", JsonObject.serializer())

    // ------------------------------------------------------------------------------------------ devices

    suspend fun devices() = call(HttpMethod.Get, "/v1/devices", ListSerializer(DeviceView.serializer()))
    suspend fun device(ref: String) = call(HttpMethod.Get, "/v1/devices/${seg(ref)}", DeviceView.serializer())
    suspend fun pair(address: String) = call(HttpMethod.Post, "/v1/devices/pair", PairingView.serializer(), enc(PairRequest(address)))
    suspend fun pairings() = call(HttpMethod.Get, "/v1/pairings", ListSerializer(PairingView.serializer()))
    suspend fun confirm(ref: String, sas: String? = null, accept: Boolean = true) =
        call(HttpMethod.Post, "/v1/devices/${seg(ref)}/confirm", Ack.serializer(), enc(ConfirmRequest(sas, accept)))
    suspend fun unpair(ref: String) = call(HttpMethod.Delete, "/v1/devices/${seg(ref)}", Ack.serializer())
    suspend fun ring(ref: String, stop: Boolean = false) =
        call(HttpMethod.Post, "/v1/devices/${seg(ref)}/ring", Ack.serializer(), enc(RingRequest(stop = stop)))
    suspend fun connect(address: String) = call(HttpMethod.Post, "/v1/devices/connect", Ack.serializer(), enc(ConnectRequest(address)))
    suspend fun diagnose(ref: String) = call(HttpMethod.Get, "/v1/devices/${seg(ref)}/diagnose", Diagnosis.serializer())

    // ------------------------------------------------------------------------------------------ caps

    suspend fun caps() = call(HttpMethod.Get, "/v1/caps", CapsMatrix.serializer())
    suspend fun grant(subject: String, obj: String, cap: String, mode: String = "PERSISTENT", expiresAt: Long? = null) =
        call(HttpMethod.Put, "/v1/caps/${seg(subject)}/${seg(obj)}/${seg(cap)}", GrantView.serializer(), enc(GrantRequest(mode, expiresAt)))
    suspend fun revoke(subject: String, obj: String, cap: String) =
        call(HttpMethod.Delete, "/v1/caps/${seg(subject)}/${seg(obj)}/${seg(cap)}", Ack.serializer())
    suspend fun panic() = call(HttpMethod.Post, "/v1/caps/panic", Ack.serializer())
    suspend fun prompts() = call(HttpMethod.Get, "/v1/prompts", ListSerializer(PromptView.serializer()))
    suspend fun answer(id: String, allow: Boolean) = call(HttpMethod.Post, "/v1/prompts/${seg(id)}", Ack.serializer(), enc(PromptAnswer(allow)))

    // ------------------------------------------------------------------------------------------ transfers

    suspend fun transfers() = call(HttpMethod.Get, "/v1/transfers", ListSerializer(TransferDto.serializer()))
    suspend fun send(path: String, to: String, idempotencyKey: String? = null) =
        call(HttpMethod.Post, "/v1/transfers", SendResult.serializer(), enc(SendRequest(path, to)), idempotencyKey)
    suspend fun transferAction(id: String, verb: String) = call(HttpMethod.Post, "/v1/transfers/${seg(id)}/$verb", Ack.serializer())

    // ------------------------------------------------------------------------------------------ clipboard & input

    suspend fun clipboard() = call(HttpMethod.Get, "/v1/clipboard", ClipboardView.serializer())
    suspend fun setClipboard(text: String, to: String? = null, sensitive: Boolean = false) =
        call(HttpMethod.Put, "/v1/clipboard", Ack.serializer(), enc(ClipboardSet(text, to, sensitive)))
    suspend fun clipboardHistory(limit: Int = 50) = call(HttpMethod.Get, "/v1/clipboard/history?limit=$limit", ListSerializer(ClipboardView.serializer()))
    suspend fun cross(device: String) = call(HttpMethod.Post, "/v1/input/cross", Ack.serializer(), enc(CrossRequest(device)))
    suspend fun layout() = call(HttpMethod.Get, "/v1/input/layout", JsonElement.serializer())
    suspend fun setLayout(layout: JsonObject) = call(HttpMethod.Put, "/v1/input/layout", JsonElement.serializer(), layout.toString())

    // ------------------------------------------------------------------------------------------ plugins, stats, audit

    suspend fun plugins() = call(HttpMethod.Get, "/v1/plugins", ListSerializer(PluginView.serializer()))
    suspend fun restartPlugin(id: String) = call(HttpMethod.Post, "/v1/plugins/${seg(id)}/restart", Ack.serializer())
    suspend fun pluginCommand(id: String, name: String, args: JsonObject = JsonObject(emptyMap())) =
        call(HttpMethod.Post, "/v1/plugins/${seg(id)}/commands/${seg(name)}", JsonElement.serializer(), args.toString())
    suspend fun transportStats() = call(HttpMethod.Get, "/v1/stats/transport", JsonElement.serializer())
    suspend fun latency(peer: String, count: Int = 20) =
        call(HttpMethod.Get, "/v1/stats/latency?peer=${seg(peer)}&count=$count", LatencyView.serializer())
    suspend fun audit(since: Long = 0, limit: Int = 100) = call(HttpMethod.Get, "/v1/audit?since=$since&limit=$limit", ListSerializer(AuditView.serializer()))

    // ------------------------------------------------------------------------------------------ media

    /** What plays everywhere this device may see — the same view `media.changed` events carry. */
    suspend fun media(): MediaView = MediaView.of(state())

    /**
     * Play, pause, toggle, next, prev, seek ([positionMs]) or volume ([volume], 0..1) on [device]'s session — ours when
     * [device] is null. False when the player refused; a [ApiException] (403) when we may not control that device.
     */
    suspend fun mediaControl(
        action: String,
        device: String? = null,
        sessionId: String? = null,
        positionMs: Long? = null,
        volume: Float? = null,
    ): Boolean {
        val args = buildJsonObject {
            put("action", action)
            device?.let { put("device", it) }
            sessionId?.let { put("sessionId", it) }
            positionMs?.let { put("positionMs", it) }
            volume?.let { put("volume", it) }
        }
        val r = pluginCommand(MediaView.PLUGIN, "control", args)
        return (r as? JsonObject)?.get("ok")?.jsonPrimitive?.booleanOrNull == true
    }

    /** The artwork for [hash] once the daemon holds it (`artworkReady`); null otherwise. */
    suspend fun mediaArt(hash: String): ByteArray? {
        val r = pluginCommand(MediaView.PLUGIN, "art", buildJsonObject { put("hash", hash) })
        if (r is JsonNull) return null
        val art = ApiJson.json.decodeFromJsonElement(MediaArt.serializer(), r)
        return runCatching { Base64.getDecoder().decode(art.data) }.getOrNull()
    }

    /** Admin only: [viewer] may (or may no longer) see what plays on [owner] — and, with [control], steer it. */
    suspend fun mediaAccess(viewer: String, owner: String, read: Boolean, control: Boolean = read) {
        if (read) grant(viewer, owner, MediaView.READ) else revoke(viewer, owner, MediaView.READ)
        if (read && control) grant(viewer, owner, MediaView.CONTROL) else revoke(viewer, owner, MediaView.CONTROL)
    }

    // ------------------------------------------------------------------------------------------ events

    /**
     * Opens the input pipe to device [to] (`/v1/input/stream`) and runs [block] with it; the pipe closes when [block]
     * returns, and the daemon then releases anything still held down on the target.
     */
    suspend fun input(to: String, block: suspend InputPipe.() -> Unit) {
        val q = java.net.URLEncoder.encode(to, "UTF-8")
        try {
            http.webSocket(urlString = "ws://$host:$port/v1/input/stream?to=$q", request = { header("Authorization", "Bearer $token") }) {
                InputPipe { line -> send(Frame.Text(line)) }.block()
            }
        } catch (e: ConnectException) {
            throw DaemonUnreachable("daemon not running on port $port", e)
        }
    }

    /**
     * The event stream, filtered server-side by [topics] (comma-separated globs). Snapshot first with [state], then
     * follow this — never poll. Completes when the daemon closes the stream; throws [SlowConsumer] if it dropped us.
     */
    fun events(topics: String? = null): Flow<EventDto> = channelFlow {
        val q = topics?.let { "?topics=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: ""
        try {
            http.webSocket(urlString = "ws://$host:$port/v1/events$q", request = { header("Authorization", "Bearer $token") }) {
                for (frame in incoming) {
                    if (frame is Frame.Text) send(ApiJson.json.decodeFromString(EventDto.serializer(), frame.readText()))
                }
                val reason = closeReason.await()
                if (reason?.code == ApiPaths.CLOSE_SLOW_CONSUMER) throw SlowConsumer()
                if (reason != null && reason.knownReason != CloseReason.Codes.NORMAL && reason.knownReason != CloseReason.Codes.GOING_AWAY) {
                    // Server ended the stream for another reason; complete normally.
                }
            }
        } catch (e: ConnectException) {
            throw DaemonUnreachable("daemon not running on port $port", e)
        }
    }
}

/** One input session's sender. Each call is one text frame; moves should already be coalesced per frame. */
class InputPipe internal constructor(private val sendLine: suspend (String) -> Unit) {
    suspend fun move(dx: Float, dy: Float) = sendLine("m $dx $dy")
    suspend fun scroll(dx: Float, dy: Float) = sendLine("s $dx $dy")
    suspend fun button(button: Int, down: Boolean) = sendLine("b $button ${if (down) 1 else 0}")
    suspend fun key(hidCode: Int, down: Boolean) = sendLine("k $hidCode ${if (down) 1 else 0}")
    suspend fun text(text: String) { if (text.isNotEmpty()) sendLine("t $text") }
}
