package dev.connect.daemon.api

import dev.connect.api.model.Ack
import dev.connect.api.model.ApiJson
import dev.connect.api.model.AuditView
import dev.connect.api.model.CapabilityInfo
import dev.connect.api.model.CapsMatrix
import dev.connect.api.model.ClipboardSet
import dev.connect.api.model.ClipboardView
import dev.connect.api.model.ConfirmRequest
import dev.connect.api.model.ConnectRequest
import dev.connect.api.model.CrossRequest
import dev.connect.api.model.DeviceView
import dev.connect.api.model.Diagnosis
import dev.connect.api.model.GrantRequest
import dev.connect.api.model.GrantView
import dev.connect.api.model.HealthView
import dev.connect.api.model.LatencyView
import dev.connect.api.model.NodeInfo
import dev.connect.api.model.PairRequest
import dev.connect.api.model.PairingView
import dev.connect.api.model.PluginView
import dev.connect.api.model.PromptAnswer
import dev.connect.api.model.PromptView
import dev.connect.api.model.RingRequest
import dev.connect.api.model.RoleRequest
import dev.connect.api.model.SendRequest
import dev.connect.api.model.SendResult
import dev.connect.api.model.SettingsUpdate
import dev.connect.api.model.SettingsView
import dev.connect.api.model.StageRow
import dev.connect.api.model.StateSnapshot
import dev.connect.api.model.TransferDto
import dev.connect.core.config.Config
import dev.connect.core.config.ConfigEdit
import dev.connect.core.envelope.NodeId
import dev.connect.core.plugin.PluginHealth
import dev.connect.core.session.caps.Capability
import dev.connect.core.session.caps.Decision
import dev.connect.core.session.caps.GrantMode
import dev.connect.core.time.WallClock
import dev.connect.core.transport.PairingAttempt
import dev.connect.core.transport.PeerAddress
import dev.connect.daemon.Daemon
import dev.connect.plugins.files.FilesPlugin
import dev.connect.plugins.fleet.FleetPlugin
import dev.connect.plugins.ping.PingPlugin
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.RoutingContext
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The REST surface of local-api-cli.md, plus the few extras the UIs need (pairings, prompts, role, connect, diagnose). */
private const val MAX_NAME = 64

class Routes(private val d: Daemon, private val server: ApiServer) {
    private val node get() = d.node
    private val files get() = node.host.plugin(FilesPlugin.ID) as? FilesPlugin
    private val fleet get() = node.host.plugin(FleetPlugin.ID) as? FleetPlugin
    private val ping get() = node.host.plugin(PingPlugin.ID) as? PingPlugin

    fun install(api: ApiRoutes) = with(api) {
        val get = HttpMethod.Get; val post = HttpMethod.Post; val put = HttpMethod.Put; val del = HttpMethod.Delete

        // ---------------------------------------------------------------- state & health
        op(get, "/v1/state", "Full snapshot — devices, transfers, caps, health. Then follow /v1/events.", "state",
            response = StateSnapshot.serializer()) { reply(snapshot()) }
        op(get, "/v1/health", "Daemon liveness and plugin health", "state", response = HealthView.serializer()) { reply(health()) }
        op(get, "/v1/node", "This node", "state", response = NodeInfo.serializer()) { reply(nodeInfo()) }
        op(post, "/v1/node/shutdown", "Stop the daemon (`connect daemon stop`)", "state", response = Ack.serializer()) {
            d.scope.launch { kotlinx.coroutines.delay(200); d.options.onShutdownRequest() }
            reply(Ack(true, "stopping"))
        }
        op(put, "/v1/node/role", "Make this node the fleet admin, or a member", "state",
            request = RoleRequest.serializer(), response = NodeInfo.serializer()) {
            node.setRole(body<RoleRequest>().admin); reply(nodeInfo())
        }

        op(get, "/v1/settings", "Owner settings from config.toml (name, auto-accept, receive folder, mDNS)", "state",
            response = SettingsView.serializer()) { reply(settings()) }
        op(put, "/v1/settings", "Change owner settings in config.toml, keeping its comments; applies on the next start", "state",
            request = SettingsUpdate.serializer(), response = SettingsView.serializer()) { reply(updateSettings(body())) }

        // ---------------------------------------------------------------- devices & pairing
        op(get, "/v1/devices", "Paired and discovered devices", "devices", response = ListSerializer(DeviceView.serializer())) { reply(devices()) }
        op(get, "/v1/devices/{id}", "One device (id, id prefix or name prefix)", "devices", response = DeviceView.serializer()) {
            val id = device(param("id"))
            reply(devices().first { it.id == id })
        }
        op(post, "/v1/devices/pair", "Start pairing with an address; returns the SAS to compare on both screens", "devices",
            request = PairRequest.serializer(), response = PairingView.serializer(), status = 201) {
            val addr = PeerAddress.parse(body<PairRequest>().address, dev.connect.core.node.Node.DEFAULT_PORT)
            val a = try { node.pair(addr) } catch (e: java.io.IOException) {
                throw ApiProblem(HttpStatusCode.BadGateway, "Device unreachable", "$addr: ${e.message}", ApiServer.TYPE + "unreachable")
            }
            reply(pairingView(a), HttpStatusCode.Created)
        }
        op(get, "/v1/pairings", "Pairings waiting for SAS confirmation (incoming and outgoing)", "devices",
            response = ListSerializer(PairingView.serializer())) { reply(node.pendingPairings().map(::pairingView)) }
        op(post, "/v1/devices/{id}/confirm", "Confirm (or reject) a pending pairing after comparing the SAS. Waits for the other side.",
            "devices", request = ConfirmRequest.serializer(), response = Ack.serializer()) {
            val req = body<ConfirmRequest>()
            val a = pendingPairing(param("id"))
            if (!req.accept) { node.rejectPairing(a.id); return@op reply(Ack(true, "rejected")) }
            if (req.sas != null && req.sas!!.filter(Char::isDigit) != a.sas) {
                throw ApiProblem(HttpStatusCode.Conflict, "SAS mismatch", "the code you entered is not the one this pairing shows — do not pair",
                    ApiServer.TYPE + "sas-mismatch")
            }
            if (node.confirmPairing(a.id)) reply(Ack(true, "paired with ${a.peer.displayName}"))
            else throw ApiProblem(HttpStatusCode.Conflict, "Pairing not completed", "the other device rejected or timed out", ApiServer.TYPE + "pairing-failed")
        }
        op(del, "/v1/devices/{id}", "Unpair a device (it must re-pair in person)", "devices", response = Ack.serializer()) {
            val id = device(param("id")); node.unpair(id); reply(Ack(true))
        }
        op(post, "/v1/devices/{id}/ring", "Ring a device (alarm stream, bypasses silent). {stop:true} stops it.", "devices",
            request = RingRequest.serializer(), response = Ack.serializer()) {
            val id = device(param("id"))
            val req = body<RingRequest>()
            val f = fleet ?: throw unavailable("fleet")
            requireConnected(id)
            if (req.stop) f.stopRing(id) else f.ring(id, req.durationMs.coerceIn(1000, FleetPlugin.MAX_RING_MS))
            reply(Ack(true))
        }
        op(post, "/v1/devices/connect", "Manual address entry for a paired device (the escape hatch)", "devices",
            request = ConnectRequest.serializer(), response = Ack.serializer()) {
            val addr = PeerAddress.parse(body<ConnectRequest>().address, dev.connect.core.node.Node.DEFAULT_PORT)
            node.connectTo(addr).getOrElse { throw ApiProblem(HttpStatusCode.BadGateway, "Could not connect", it.message, ApiServer.TYPE + "unreachable") }
            reply(Ack(true))
        }
        op(get, "/v1/devices/{id}/diagnose", "Explain why a device is unreachable (AP isolation, firewall, not found)", "devices",
            response = Diagnosis.serializer()) {
            val id = device(param("id"))
            val r = node.diagnose(id)
            reply(Diagnosis(id, r.name, r.message))
        }

        // ---------------------------------------------------------------- capabilities
        op(get, "/v1/caps", "The capability matrix", "caps", response = CapsMatrix.serializer()) { reply(caps()) }
        op(put, "/v1/caps/{subject}/{object}/{cap}", "Grant: subject may use cap over object", "caps",
            request = GrantRequest.serializer(), response = GrantView.serializer()) {
            requireAdmin()
            val req = body<GrantRequest>()
            val mode = runCatching { GrantMode.valueOf(req.mode.uppercase()) }
                .getOrElse { throw IllegalArgumentException("mode must be one of ${GrantMode.entries}") }
            val g = node.setGrant(device(param("subject")), device(param("object")), capParam(), mode, req.expiresAt)
            reply(grantView(g))
        }
        op(del, "/v1/caps/{subject}/{object}/{cap}", "Revoke a grant", "caps", response = Ack.serializer()) {
            requireAdmin()
            node.revokeGrant(device(param("subject")), device(param("object")), capParam())
            reply(Ack(true))
        }
        op(post, "/v1/caps/panic", "Revoke everything, rotate the admin key; every device must re-pair", "caps", response = Ack.serializer()) {
            requireAdmin(); node.panic(); reply(Ack(true, "all grants revoked; admin key rotated"))
        }
        op(get, "/v1/prompts", "Questions waiting for the local user (per-session grants, incoming files)", "caps",
            response = ListSerializer(PromptView.serializer())) {
            reply(node.pendingPrompts().map { PromptView(it.id, it.peer, it.peerName, it.cap, it.detail, it.createdAtMs) })
        }
        op(post, "/v1/prompts/{id}", "Answer a prompt", "caps", request = PromptAnswer.serializer(), response = Ack.serializer()) {
            val ok = node.answerPrompt(param("id"), body<PromptAnswer>().allow)
            if (!ok) throw NoSuchElementException("no pending prompt ${param("id")}")
            reply(Ack(true))
        }

        // ---------------------------------------------------------------- transfers
        op(get, "/v1/transfers", "All transfers, newest first", "transfers", response = ListSerializer(TransferDto.serializer())) { reply(transfers()) }
        op(post, "/v1/transfers", "Queue a file for a device; returns at once", "transfers",
            request = SendRequest.serializer(), response = SendResult.serializer(), status = 201) {
            val req = body<SendRequest>()
            val to = device(req.to)
            val f = files ?: throw unavailable("files")
            val v = try { f.send(req.path, to) } catch (e: IllegalArgumentException) {
                throw ApiProblem(HttpStatusCode.NotFound, "No such file", e.message, ApiServer.TYPE + "no-such-file")
            }
            val dto = ApiJson.json.decodeFromJsonElement<TransferDto>(Json.encodeToJsonElement(dev.connect.plugins.files.TransferView.serializer(), v))
            reply(SendResult(dto.transferId, dto), HttpStatusCode.Created)
        }
        for (verb in listOf("pause", "resume", "cancel")) {
            op(post, "/v1/transfers/{id}/$verb", "${verb.replaceFirstChar(Char::uppercase)} a transfer", "transfers", response = Ack.serializer()) {
                val id = param("id")
                if (transfers().none { it.transferId == id }) throw NoSuchElementException("no transfer $id")
                node.host.command(FilesPlugin.ID, verb, buildJsonObject { put("id", id) })
                reply(Ack(true))
            }
        }

        // ---------------------------------------------------------------- clipboard & input (Phase 2 plugins)
        op(get, "/v1/clipboard", "Current clipboard", "clipboard", response = ClipboardView.serializer()) {
            reply(pluginCall<ClipboardView>("clipboard", "get", JsonObject(emptyMap())))
        }
        op(put, "/v1/clipboard", "Set the clipboard; optionally send it to a device or all", "clipboard",
            request = ClipboardSet.serializer(), response = Ack.serializer()) {
            val req = body<ClipboardSet>()
            val to = req.to?.let { if (it == "all") "all" else device(it) }
            pluginCall<JsonElement>("clipboard", "set", buildJsonObject {
                put("text", req.text); to?.let { put("to", it) }; put("sensitive", req.sensitive)
            })
            reply(Ack(true))
        }
        op(get, "/v1/clipboard/history", "Clipboard history ring", "clipboard", query = listOf("limit"),
            response = ListSerializer(ClipboardView.serializer())) {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            reply(pluginCall<List<ClipboardView>>("clipboard", "history", buildJsonObject { put("limit", limit) }))
        }
        op(post, "/v1/input/cross", "Move the cursor to a device now", "input", request = CrossRequest.serializer(), response = Ack.serializer()) {
            val id = device(body<CrossRequest>().device)
            pluginCall<JsonElement>("input", "cross", buildJsonObject { put("device", id) })
            reply(Ack(true))
        }
        op(get, "/v1/input/layout", "Screen layout for edge crossing", "input", response = JsonElement.serializer()) {
            reply(pluginCall<JsonElement>("input", "layout", JsonObject(emptyMap())))
        }
        op(put, "/v1/input/layout", "Replace the screen layout", "input", request = JsonElement.serializer(), response = JsonElement.serializer()) {
            reply(pluginCall<JsonElement>("input", "setLayout", body<JsonObject>()))
        }

        // ---------------------------------------------------------------- plugins
        op(get, "/v1/plugins", "Plugins and their health", "plugins", response = ListSerializer(PluginView.serializer())) { reply(plugins()) }
        op(post, "/v1/plugins/{id}/restart", "Restart a plugin without restarting the daemon", "plugins", response = Ack.serializer()) {
            val id = param("id")
            if (node.host.plugin(id) == null) throw NoSuchElementException("no plugin $id")
            reply(Ack(node.host.restart(id)))
        }
        op(post, "/v1/plugins/{id}/commands/{name}", "Invoke a plugin command with JSON arguments", "plugins",
            request = JsonElement.serializer(), response = JsonElement.serializer()) {
            reply(pluginCall<JsonElement>(param("id"), param("name"), body<JsonObject>()))
        }

        // ---------------------------------------------------------------- stats & audit
        op(get, "/v1/stats/transport", "Per-peer transport statistics", "stats", response = dev.connect.core.transport.TransportStats.serializer()) {
            reply(node.transport.stats())
        }
        op(get, "/v1/stats/latency", "Measured round trips and the per-stage table this build can measure", "stats",
            query = listOf("peer", "count"), response = LatencyView.serializer()) {
            val peer = device(call.request.queryParameters["peer"] ?: throw IllegalArgumentException("peer required"))
            requireConnected(peer)
            val count = call.request.queryParameters["count"]?.toIntOrNull()?.coerceIn(1, 1000) ?: 20
            reply(latency(peer, count))
        }
        op(get, "/v1/audit", "Audit log, newest first", "stats", query = listOf("since", "limit"), response = ListSerializer(AuditView.serializer())) {
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
            val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 10_000) ?: 100
            reply(node.audit.recent(limit, since).map { AuditView(it.ts, it.peer, it.type, it.cap, it.decision, it.detail, it.count) })
        }
    }

    // ------------------------------------------------------------------------------------------ views

    private fun configFile() = d.config.path ?: throw ApiProblem(HttpStatusCode.Conflict, "No config file", "this daemon runs without config.toml",
        ApiServer.TYPE + "no-config")

    private fun settingsOf(c: Config) = SettingsView(
        name = c.node.string("display_name", node.displayName),
        autoAccept = c.plugin(FilesPlugin.ID).bool("auto_accept", true),
        destination = c.plugin(FilesPlugin.ID).string("destination", ""),
        mdns = c.section("discovery").bool("mdns", true),
    )

    fun settings(): SettingsView {
        val onDisk = settingsOf(Config.load(configFile()))
        return onDisk.copy(restartNeeded = onDisk != settingsOf(d.config))
    }

    @Synchronized
    fun updateSettings(u: SettingsUpdate): SettingsView {
        val file = configFile()
        u.name?.let {
            if (it.isBlank() || it.length > MAX_NAME || it.any(Char::isISOControl)) {
                throw ApiProblem(HttpStatusCode.BadRequest, "Bad name", "1-$MAX_NAME printable characters", ApiServer.TYPE + "bad-request")
            }
        }
        u.destination?.let {
            if (it.isNotEmpty() && !java.nio.file.Paths.get(it).isAbsolute) {
                throw ApiProblem(HttpStatusCode.BadRequest, "Bad folder", "the receive folder must be an absolute path, or empty for the default",
                    ApiServer.TYPE + "bad-request")
            }
        }
        var text = String(java.nio.file.Files.readAllBytes(file), Charsets.UTF_8) // readString is not in Android 26
        u.name?.let { text = ConfigEdit.set(text, "node", "display_name", it.trim()) }
        u.autoAccept?.let { text = ConfigEdit.set(text, "plugins.${FilesPlugin.ID}", "auto_accept", it) }
        u.destination?.let { text = ConfigEdit.set(text, "plugins.${FilesPlugin.ID}", "destination", it) }
        u.mdns?.let { text = ConfigEdit.set(text, "discovery", "mdns", it) }
        Config.parse(text) // never write a file the next start cannot read
        val tmp = file.resolveSibling("config.toml.tmp")
        java.nio.file.Files.write(tmp, text.toByteArray(Charsets.UTF_8))
        java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        return settings()
    }

    fun nodeInfo() = NodeInfo(
        id = node.selfId, name = node.displayName, platform = node.platform.name, admin = node.isAdmin,
        version = node.appVersion, ready = node.ready.value, listenPort = d.transport.listenPort, apiPort = server.port,
        keyStore = d.options.secretStore.mechanism, privilege = node.privilege.level.value.name,
        uptimeMs = WallClock.nowMs() - d.startedAt,
    )

    fun devices(): List<DeviceView> {
        val found = node.discovered()
        val stats = node.transport.stats().peers
        val paired = node.peers.all().map { r ->
            val disc = found[r.nodeId]
            val st = stats[r.nodeId]
            val fs = fleet?.stateOf(r.nodeId)
            DeviceView(
                id = r.nodeId, name = r.displayName, platform = r.platform.name, paired = true,
                connected = node.isConnected(r.nodeId), discovered = disc != null, admin = r.isAdmin,
                address = (disc?.address ?: r.lastAddress)?.toString(), lastSeen = r.lastSeen, pairedAt = r.pairedAt,
                needsRepair = r.needsRepair, rttMicros = st?.rttMicros ?: 0, path = st?.path ?: "",
                privilege = node.peerHello(r.nodeId)?.privilege?.name ?: "NONE",
                batteryPct = fs?.batteryPct, charging = fs?.charging, via = disc?.via?.name,
            )
        }
        val pairedIds = paired.map { it.id }.toSet()
        val discovered = found.values.filter { it.nodeId !in pairedIds && it.nodeId != node.selfId }.map { p ->
            DeviceView(id = p.nodeId, name = p.displayName, platform = p.platform.name, paired = false, connected = false,
                discovered = true, address = p.address.toString(), lastSeen = p.seenAtMs, via = p.via.name)
        }
        return paired + discovered.sortedBy { it.name }
    }

    fun transfers(): List<TransferDto> {
        val st = files?.state() as? JsonObject ?: return emptyList()
        return st["transfers"]?.jsonArray?.map { ApiJson.json.decodeFromJsonElement<TransferDto>(it) } ?: emptyList()
    }

    private fun grantView(g: dev.connect.core.session.caps.Grant) = GrantView(
        g.id, g.subject, g.obj, g.cap, g.mode.name, g.issuedAt, g.expiresAt, g.issuedBy,
        valid = node.checker.check(g.subject, g.obj, g.cap) !is Decision.Deny,
    )

    fun caps() = CapsMatrix(
        capabilities = Capability.grantable.map { CapabilityInfo(it.wire, it.defaultMode.name, it.risk.name, it.defaultOn, it.description) },
        grants = node.matrix().map(::grantView),
        canEdit = node.isAdmin,
    )

    fun plugins() = node.host.plugins.map { p ->
        val h = node.host.health(p.decl.id) ?: PluginHealth.Ok
        PluginView(p.decl.id, p.decl.version, h.label, h.detail)
    }

    fun health(): HealthView {
        val ps = plugins()
        val status = when {
            !node.ready.value -> "starting"
            ps.any { it.health != "ok" } -> "degraded"
            else -> "ok"
        }
        return HealthView(status, node.ready.value, WallClock.nowMs() - d.startedAt, ps)
    }

    fun snapshot(): StateSnapshot {
        val clip = runCatching {
            node.host.plugin("clipboard")?.let { p -> (p.state() as? JsonObject)?.get("current")?.takeIf { it !is JsonNull } }
                ?.let { ApiJson.json.decodeFromJsonElement<ClipboardView>(it) }
        }.getOrNull()
        return StateSnapshot(
            node = nodeInfo(), devices = devices(), transfers = transfers(), caps = caps(),
            pairings = node.pendingPairings().map(::pairingView),
            prompts = node.pendingPrompts().map { PromptView(it.id, it.peer, it.peerName, it.cap, it.detail, it.createdAtMs) },
            plugins = plugins(), clipboard = clip,
            pluginState = node.host.stateOf().filterValues { it != null }.mapValues { it.value!! },
        )
    }

    private fun pairingView(a: PairingAttempt) =
        PairingView(a.id, a.sas, a.peer.nodeId, a.peer.displayName, a.peer.platform.name, a.initiator, a.address.toString())

    private suspend fun latency(peer: NodeId, count: Int): LatencyView {
        val p = ping ?: throw unavailable("ping")
        val r = p.measure(peer, count, intervalMs = 50)
        val st = node.transport.stats().peers[peer]
        val clock = node.clock.status(peer)
        val stages = buildList {
            add(StageRow("application round trip (CONTROL)", r.p50Micros, r.p99Micros))
            st?.let {
                add(StageRow("transport RTT (probe)", it.rttMicros, it.rttMicros, "smoothed; baseline ${it.baselineRttMicros} µs"))
                add(StageRow("network one-way (est.)", it.rttMicros / 2, r.p99Micros / 2, "half the RTT"))
            }
            add(StageRow("clock sync error", clock.errorMicros, clock.errorMicros, if (clock.synced) "synced" else "not synced"))
        }
        return LatencyView(peer, r.samples, r.lost, r.p50Micros, r.p95Micros, r.p99Micros, r.maxMicros, r.minMicros, stages)
    }

    // ------------------------------------------------------------------------------------------ helpers

    private fun RoutingContext.param(name: String): String =
        call.parameters[name] ?: throw IllegalArgumentException("missing $name")

    private fun RoutingContext.capParam(): String {
        val cap = param("cap")
        if (!Capability.isKnown(cap)) {
            throw ApiProblem(HttpStatusCode.NotFound, "Unknown capability", cap, candidates = Capability.grantable.map { it.wire })
        }
        return cap
    }

    /** Device reference → node id. Accepts `self`, a full id, an id prefix, or an unambiguous name prefix. */
    fun device(ref: String): NodeId {
        if (ref in SELF_ALIASES || ref == node.selfId) return node.selfId
        val paired = node.peers.resolve(ref)
        if (paired.size == 1) return paired[0].nodeId
        if (paired.size > 1) {
            throw ApiProblem(HttpStatusCode.BadRequest, "Ambiguous device", "'$ref' matches ${paired.size} devices",
                ApiServer.TYPE + "ambiguous-device", paired.map { "${it.displayName} (${it.nodeId})" })
        }
        val q = ref.lowercase()
        val disc = node.discovered().values.filter { it.nodeId.lowercase().startsWith(q) || it.displayName.lowercase().startsWith(q) }
        if (disc.size == 1) return disc[0].nodeId
        if (disc.size > 1) {
            throw ApiProblem(HttpStatusCode.BadRequest, "Ambiguous device", "'$ref' matches ${disc.size} devices",
                ApiServer.TYPE + "ambiguous-device", disc.map { "${it.displayName} (${it.nodeId})" })
        }
        throw ApiProblem(HttpStatusCode.NotFound, "No such device", "no device matches '$ref'", ApiServer.TYPE + "no-such-device",
            node.peers.all().map { it.displayName } + node.discovered().values.map { it.displayName })
    }

    private fun pendingPairing(ref: String): PairingAttempt {
        val all = node.pendingPairings()
        val q = ref.lowercase()
        val m = all.filter { it.id == ref || it.peer.nodeId.lowercase().startsWith(q) || it.peer.displayName.lowercase().startsWith(q) }
        return when (m.size) {
            1 -> m[0]
            0 -> throw ApiProblem(HttpStatusCode.NotFound, "No pending pairing", "nothing waiting to be confirmed matches '$ref'",
                ApiServer.TYPE + "no-such-pairing", all.map { "${it.peer.displayName} (${it.sas})" })
            else -> throw ApiProblem(HttpStatusCode.BadRequest, "Ambiguous pairing", ref, ApiServer.TYPE + "ambiguous-device",
                m.map { "${it.peer.displayName} (${it.id})" })
        }
    }

    private fun requireAdmin() {
        if (!node.isAdmin) {
            throw ApiProblem(HttpStatusCode.Forbidden, "Admin only", "only the fleet admin can change grants; this node is a member",
                ApiServer.TYPE + "permission-denied")
        }
    }

    private fun requireConnected(id: NodeId) {
        if (!node.isConnected(id)) {
            throw ApiProblem(HttpStatusCode.Conflict, "Device offline", "${node.peers.get(id)?.displayName ?: id} is not connected",
                ApiServer.TYPE + "offline")
        }
    }

    private fun unavailable(plugin: String) =
        ApiProblem(
            HttpStatusCode.ServiceUnavailable, "Plugin unavailable", "the $plugin plugin is not running on this node",
            ApiServer.TYPE + "plugin-unavailable",
        )

    private suspend inline fun <reified T> pluginCall(plugin: String, name: String, args: JsonObject): T {
        if (node.host.plugin(plugin) == null) throw unavailable(plugin)
        val r = try { node.host.command(plugin, name, args) } catch (e: IllegalStateException) {
            throw ApiProblem(HttpStatusCode.BadRequest, "Command failed", e.message)
        } ?: JsonNull
        return ApiJson.json.decodeFromJsonElement(r)
    }

    companion object {
        val SELF_ALIASES = setOf("self", "this", "local", "me")
    }
}
