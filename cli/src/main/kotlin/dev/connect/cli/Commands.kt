package dev.connect.cli

import dev.connect.api.model.ApiJson
import dev.connect.api.model.DeviceView
import dev.connect.api.model.EventDto
import dev.connect.api.model.TransferDto
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.takeWhile
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val pretty get() = ApiJson.pretty

private fun <T> Ctx.emit(json: Boolean, ser: KSerializer<T>, value: T, human: () -> Unit) {
    if (json) out.println(pretty.encodeToString(ser, value)) else human()
}

fun human(bytes: Long): String {
    val u = listOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble(); var i = 0
    while (v >= 1024 && i < u.size - 1) { v /= 1024; i++ }
    return if (i == 0) "$bytes B" else "%.1f %s".format(v, u[i])
}

private fun ago(ms: Long?): String {
    if (ms == null || ms == 0L) return "never"
    val s = (System.currentTimeMillis() - ms) / 1000
    return when {
        s < 60 -> "just now"; s < 3600 -> "${s / 60} min ago"; s < 86400 -> "${s / 3600} h ago"; else -> "${s / 86400} d ago"
    }
}

private fun table(header: List<String>, rows: List<List<String>>): String {
    val all = listOf(header) + rows
    val w = header.indices.map { c -> all.maxOf { it.getOrElse(c) { "" }.length } }
    return all.joinToString("\n") { r -> r.indices.joinToString("  ") { r[it].padEnd(w[it]) }.trimEnd() }
}

private fun dot(d: DeviceView) = when {
    d.connected -> "●"; d.paired -> "○"; else -> "·"
}

private fun parseDuration(s: String): Long {
    val m = Regex("""^(\d+)(ms|s|m|h|d)?$""").matchEntire(s.trim()) ?: usage("bad duration '$s' (e.g. 30s, 10m, 2h)")
    val n = m.groupValues[1].toLong()
    return when (m.groupValues[2]) { "ms" -> n; "", "s" -> n * 1000; "m" -> n * 60_000; "h" -> n * 3_600_000; else -> n * 86_400_000 }
}

private fun Ctx.confirmPrompt(question: String, yes: Boolean): Boolean {
    if (yes) return true
    err.print("$question [y/N] "); err.flush()
    val a = env.readLine()?.trim()?.lowercase() ?: return false
    return a == "y" || a == "yes"
}

private fun spaced(sas: String) = if (sas.length == 6) sas.substring(0, 3) + " " + sas.substring(3) else sas

val COMMANDS: List<Command> = listOf(
    // ------------------------------------------------------------------------------------------ status & devices
    Command(listOf("status"), "status [--json]", "Fleet at a glance.", read = true) { a ->
        val s = api.state()
        emit(a.json, dev.connect.api.model.StateSnapshot.serializer(), s) {
            out.println("${s.node.name}  ${s.node.platform.lowercase()}  ${if (s.node.admin) "admin" else "member"}  v${s.node.version}  " +
                "${if (s.node.ready) "ready" else "starting"}  port ${s.node.listenPort}")
            out.println("keys: ${s.node.keyStore}")
            if (s.devices.isEmpty()) out.println("\nno devices yet — `connect pair <address>`")
            else {
                out.println()
                s.devices.forEach { d ->
                    val extra = listOfNotNull(
                        d.batteryPct?.let { "$it%${if (d.charging == true) "+" else ""}" },
                        if (d.connected && d.rttMicros > 0) "%.1f ms".format(d.rttMicros / 1000.0) else null,
                        if (!d.connected && d.paired) "seen ${ago(d.lastSeen)}" else null,
                        if (!d.paired) "not paired" else null,
                        if (d.needsRepair) "re-pair required" else null,
                    )
                    out.println("  ${dot(d)} ${d.name.padEnd(20)} ${d.platform.lowercase().padEnd(8)} ${extra.joinToString("  ")}")
                }
            }
            val active = s.transfers.filter { !it.done }
            if (active.isNotEmpty()) {
                out.println("\ntransfers:")
                active.forEach { t ->
                    out.println("  ${if (t.direction == "OUT") "↑" else "↓"} ${t.name}  ${human(t.bytes)}/${human(t.size)}  ${t.state.lowercase()}")
                }
            }
            if (s.pairings.isNotEmpty()) {
                out.println("\npairing waiting: " + s.pairings.joinToString { "${it.name} (${spaced(it.sas)})" } + " — `connect pair accept`")
            }
            if (s.prompts.isNotEmpty()) out.println("questions waiting: ${s.prompts.size} — `connect prompts`")
        }
    },
    Command(listOf("devices"), "devices [--json]", "Paired and discovered devices.", read = true) { a ->
        val list = api.devices()
        emit(a.json, ListSerializer(DeviceView.serializer()), list) {
            if (list.isEmpty()) { out.println("no devices — `connect pair <address>`"); return@emit }
            out.println(table(listOf("", "NAME", "ID", "PLATFORM", "STATE", "ADDRESS"), list.map { d ->
                listOf(dot(d), d.name, d.id, d.platform.lowercase(),
                    when { d.needsRepair -> "re-pair"; d.connected -> "connected"; d.paired -> "offline"; else -> "discovered" },
                    d.address ?: "")
            }))
        }
    },
    Command(listOf("devices", "delete"), "devices delete <device> --confirm", "Unpair a device. It must re-pair in person.",
        flags = setOf("confirm"), args = 1..1) { a ->
        if (!a.flag("confirm")) usage("`devices delete` is destructive — add --confirm")
        api.unpair(a.arg(0)); out.println("unpaired ${a.arg(0)}")
    },
    Command(listOf("devices", "connect"), "devices connect <address>", "Connect to a paired device by address (manual entry).", args = 1..1) { a ->
        api.connect(a.arg(0)); out.println("connected to ${a.arg(0)}")
    },
    Command(listOf("diagnose"), "diagnose <device> [--json]", "Explain why a device is unreachable.", read = true, args = 1..1) { a ->
        val r = api.diagnose(a.arg(0))
        emit(a.json, dev.connect.api.model.Diagnosis.serializer(), r) { out.println(r.message) }
    },

    // ------------------------------------------------------------------------------------------ pairing
    Command(listOf("pair"), "pair <address> [--yes] [--json]",
        "Pair with the device at <address>. Prints the six-digit code; confirm it matches the other screen.",
        flags = setOf("yes", "json"), args = 1..1) { a ->
        val p = api.pair(a.arg(0))
        if (!a.json) {
            err.println("\n  ${spaced(p.sas)}\n")
            err.println("Check that ${p.name} shows the same code, and accept there too.")
        }
        if (!confirmPrompt("Does ${p.name} show ${spaced(p.sas)}?", a.flag("yes") || a.json)) {
            api.confirm(p.id, accept = false); throw Fail(Exit.ERROR, "pairing cancelled")
        }
        if (!a.json) err.println("waiting for ${p.name} to confirm…")
        api.confirm(p.id, sas = p.sas)
        if (a.json) out.println(pretty.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("paired", true); put("device", p.peer); put("name", p.name); put("sas", p.sas)
        })) else out.println("paired with ${p.name}")
    },
    Command(listOf("pair", "accept"), "pair accept [device] [--sas CODE] [--yes]",
        "Accept an incoming pairing after comparing the code.", flags = setOf("yes"), options = setOf("sas"), args = 0..1) { a ->
        val pending = api.pairings().filter { !it.initiator }
        val p = when {
            a.positionals.isNotEmpty() -> pending.firstOrNull { it.name.lowercase().startsWith(a.arg(0).lowercase()) || it.peer.startsWith(a.arg(0)) }
                ?: throw Fail(Exit.ERROR, "no incoming pairing from ${a.arg(0)}")
            pending.size == 1 -> pending[0]
            pending.isEmpty() -> throw Fail(Exit.ERROR, "no incoming pairing — start one from the other device")
            else -> usage("several pairings waiting: ${pending.joinToString { it.name }} — name one")
        }
        val sas = a.opt("sas")
        if (sas == null && !confirmPrompt("${p.name} wants to pair. Does it show ${spaced(p.sas)}?", a.flag("yes"))) {
            api.confirm(p.id, accept = false); throw Fail(Exit.ERROR, "pairing rejected")
        }
        api.confirm(p.id, sas = sas ?: p.sas)
        out.println("paired with ${p.name}")
    },
    Command(listOf("pair", "reject"), "pair reject [device]", "Reject an incoming pairing.", args = 0..1) { a ->
        val pending = api.pairings()
        val p = pending.firstOrNull { a.positionals.isEmpty() || it.name.lowercase().startsWith(a.arg(0).lowercase()) }
            ?: throw Fail(Exit.ERROR, "no pairing waiting")
        api.confirm(p.id, accept = false); out.println("rejected ${p.name}")
    },
    Command(listOf("pairings"), "pairings [--json]", "Pairings waiting for confirmation.", read = true) { a ->
        val list = api.pairings()
        emit(a.json, ListSerializer(dev.connect.api.model.PairingView.serializer()), list) {
            if (list.isEmpty()) out.println("nothing waiting")
            list.forEach { out.println("${if (it.initiator) "→" else "←"} ${it.name}  ${spaced(it.sas)}  ${it.address}") }
        }
    },

    // ------------------------------------------------------------------------------------------ files
    Command(listOf("send"), "send <file...> --to <device> [--queue] [--json]",
        "Send files. Progress on stderr, results on stdout. --queue returns immediately.",
        flags = setOf("queue", "json"), options = setOf("to"), args = 1..Int.MAX_VALUE) { a ->
        val to = a.opt("to") ?: usage("--to <device> is required")
        val files = a.positionals.map { Path.of(it).toAbsolutePath().normalize() }
        files.firstOrNull { !Files.isRegularFile(it) }?.let { throw Fail(Exit.ERROR, "error: no such file: $it") }
        sendFiles(files, to, a.flag("queue"), a.json)
    },
    Command(listOf("transfers"), "transfers [--json]", "Transfers, newest first.", read = true) { a ->
        val list = api.transfers()
        emit(a.json, ListSerializer(TransferDto.serializer()), list) {
            if (list.isEmpty()) out.println("no transfers")
            else out.println(table(listOf("ID", "DIR", "NAME", "SIZE", "STATE", "PEER"), list.map {
                listOf(it.transferId, if (it.direction == "OUT") "↑" else "↓", it.name, human(it.size), it.state.lowercase(), it.peer)
            }))
        }
    },
    *listOf("pause", "resume", "cancel").map { verb ->
        Command(listOf("transfers", verb), "transfers $verb <id>", "${verb.replaceFirstChar(Char::uppercase)} a transfer.", args = 1..1) { a ->
            api.transferAction(a.arg(0), verb); out.println("${mapOf("pause" to "paused", "resume" to "resumed", "cancel" to "cancelled")[verb]} ${a.arg(0)}")
        }
    }.toTypedArray(),
    Command(listOf("pull"), "pull <device>:<path> <dir>", "Fetch files from a device (not in this build).", args = 0..2) {
        throw Fail(Exit.ERROR, "error: `connect pull` needs remote browsing, which is not implemented yet — send from the device instead")
    },

    // ------------------------------------------------------------------------------------------ clipboard & input
    Command(listOf("clip"), "clip [--set TEXT [--to DEVICE|all] [--sensitive]] [--json]", "Print or set the clipboard.",
        read = true, flags = setOf("sensitive"), options = setOf("set", "to")) { a ->
        val set = a.opt("set")
        if (set != null) {
            api.setClipboard(set, a.opt("to"), a.flag("sensitive"))
            if (a.json) out.println("""{"ok":true}""") else out.println("clipboard set${a.opt("to")?.let { " and sent to $it" } ?: ""}")
        } else {
            val c = api.clipboard()
            emit(a.json, dev.connect.api.model.ClipboardView.serializer(), c) { out.println(c.text ?: "") }
        }
    },
    Command(listOf("clip", "history"), "clip history [--limit N] [--json]", "Clipboard history.", read = true, options = setOf("limit")) { a ->
        val h = api.clipboardHistory(a.opt("limit")?.toIntOrNull() ?: 20)
        emit(a.json, ListSerializer(dev.connect.api.model.ClipboardView.serializer()), h) {
            h.forEach { out.println("${ago(it.at).padEnd(12)} ${it.source ?: "local"}  ${(it.text ?: "").replace("\n", "⏎").take(80)}") }
        }
    },
    Command(listOf("cross"), "cross <device>", "Jump the cursor to a device now.", args = 1..1) { a ->
        api.cross(a.arg(0)); out.println("cursor on ${a.arg(0)}")
    },

    // ------------------------------------------------------------------------------------------ capabilities
    Command(listOf("caps"), "caps [--json]", "The capability matrix.", read = true) { a ->
        val m = api.caps()
        val names = if (a.json) emptyMap() else api.devices().associate { it.id to it.name } + (api.node().let { mapOf(it.id to "${it.name} (this)") })
        emit(a.json, dev.connect.api.model.CapsMatrix.serializer(), m) {
            val rows = m.grants.sortedWith(compareBy({ it.subject }, { it.obj }, { it.cap })).map {
                listOf(names[it.subject] ?: it.subject, "→", names[it.obj] ?: it.obj, it.cap, it.mode.lowercase(),
                    it.expiresAt?.let { e -> Instant.ofEpochMilli(e).toString() } ?: "")
            }
            if (m.grants.isEmpty()) out.println("no grants")
            else out.println(table(listOf("SUBJECT", "", "OBJECT", "CAP", "MODE", "EXPIRES"), rows))
            if (!m.canEdit) out.println("\n(read-only: this node is a member; change grants on the admin)")
        }
    },
    Command(listOf("caps", "grant"), "caps grant <device> <cap> [--over DEVICE] [--mode persistent|per_session|ask_once] [--expires 2h]",
        "Let <device> use <cap> over this device (or --over another).", options = setOf("over", "mode", "expires"), args = 2..2) { a ->
        val exp = a.opt("expires")?.let { System.currentTimeMillis() + parseDuration(it) }
        val g = api.grant(a.arg(0), a.opt("over") ?: "self", a.arg(1), (a.opt("mode") ?: "persistent").uppercase(), exp)
        out.println("granted ${g.cap} (${g.mode.lowercase()})")
    },
    Command(listOf("caps", "revoke"), "caps revoke <device> <cap> [--over DEVICE]", "Revoke a grant.", options = setOf("over"), args = 2..2) { a ->
        api.revoke(a.arg(0), a.opt("over") ?: "self", a.arg(1)); out.println("revoked ${a.arg(1)}")
    },
    Command(listOf("caps", "panic"), "caps panic --confirm", "Revoke everything and rotate the admin key. Every device must re-pair.",
        flags = setOf("confirm")) { a ->
        if (!a.flag("confirm")) usage("`caps panic` revokes everything — add --confirm")
        api.panic(); out.println("all grants revoked; admin key rotated. Re-pair each device in person.")
    },
    Command(listOf("prompts"), "prompts [--json]", "Questions waiting for you (file offers, per-session grants).", read = true) { a ->
        val list = api.prompts()
        emit(a.json, ListSerializer(dev.connect.api.model.PromptView.serializer()), list) {
            if (list.isEmpty()) out.println("nothing waiting")
            list.forEach { out.println("${it.id}  ${it.peerName.ifEmpty { it.peer }}  ${it.cap}  ${it.detail ?: ""}") }
        }
    },
    Command(listOf("prompts", "allow"), "prompts allow <id>", "Answer yes.", args = 1..1) { a -> api.answer(a.arg(0), true); out.println("allowed") },
    Command(listOf("prompts", "deny"), "prompts deny <id>", "Answer no.", args = 1..1) { a -> api.answer(a.arg(0), false); out.println("denied") },
    Command(listOf("role"), "role admin|member", "Set this node's role in the fleet.", args = 1..1) { a ->
        val admin = when (a.arg(0)) { "admin" -> true; "member" -> false; else -> usage("role is admin or member") }
        val n = api.setRole(admin); out.println("${n.name} is now ${if (n.admin) "the admin" else "a member"}")
    },

    // ------------------------------------------------------------------------------------------ diagnostics
    Command(listOf("latency"), "latency --peer <device> [--count N | --duration 60s] [--json]",
        "Measure round trips and show the per-stage table.", read = true, options = setOf("peer", "count", "duration")) { a ->
        val peer = a.opt("peer") ?: usage("--peer <device> is required")
        val count = a.opt("count")?.toIntOrNull() ?: a.opt("duration")?.let { (parseDuration(it) / 50).toInt().coerceIn(1, 1000) } ?: 20
        val r = api.latency(peer, count)
        emit(a.json, dev.connect.api.model.LatencyView.serializer(), r) {
            fun ms(u: Long) = "%.2f ms".format(u / 1000.0)
            out.println("${r.samples} samples, ${r.lost} lost — p50 ${ms(r.p50Micros)}  p95 ${ms(r.p95Micros)}  p99 ${ms(r.p99Micros)}  max ${ms(r.maxMicros)}")
            out.println()
            out.println(table(listOf("STAGE", "P50", "P99", "NOTE"), r.stages.map { listOf(it.stage, ms(it.p50Micros), ms(it.p99Micros), it.note ?: "") }))
        }
    },
    Command(listOf("ring"), "ring <device> [--stop]", "Ring a device at full volume (bypasses silent).", flags = setOf("stop"), args = 1..1) { a ->
        api.ring(a.arg(0), a.flag("stop")); out.println(if (a.flag("stop")) "stopped" else "ringing ${a.arg(0)}")
    },
    Command(listOf("watch"), "watch [topic-glob...] [--json]", "Tail the event stream (server-side filtered).", read = true,
        args = 0..Int.MAX_VALUE) { a ->
        val topics = a.positionals.joinToString(",").ifEmpty { null }
        val fmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        api.events(topics).collect { e ->
            if (a.json) out.println(ApiJson.json.encodeToString(EventDto.serializer(), e))
            else out.println("${fmt.format(Instant.ofEpochMilli(e.ts / 1000))} ${e.topic.padEnd(18)} ${e.data}")
            out.flush()
        }
    },
    Command(listOf("plugins"), "plugins [--json]", "Plugins and their health.", read = true) { a ->
        val list = api.plugins()
        emit(a.json, ListSerializer(dev.connect.api.model.PluginView.serializer()), list) {
            out.println(table(listOf("PLUGIN", "VERSION", "HEALTH", "DETAIL"), list.map { listOf(it.id, "v${it.version}", it.health, it.detail ?: "") }))
        }
    },
    Command(listOf("plugins", "restart"), "plugins restart <id>", "Restart one plugin.", args = 1..1) { a ->
        val r = api.restartPlugin(a.arg(0))
        if (!r.ok) throw Fail(Exit.ERROR, "error: ${a.arg(0)} failed to restart — see `connect plugins`")
        out.println("restarted ${a.arg(0)}")
    },
    Command(listOf("audit"), "audit [--limit N] [--since EPOCH_MS] [--json]", "Recent audit log.", read = true, options = setOf("limit", "since")) { a ->
        val list = api.audit(a.opt("since")?.toLongOrNull() ?: 0, a.opt("limit")?.toIntOrNull() ?: 50)
        emit(a.json, ListSerializer(dev.connect.api.model.AuditView.serializer()), list) {
            list.forEach {
                val times = if (it.count > 1) " ×${it.count}" else ""
                out.println("${Instant.ofEpochMilli(it.ts)}  ${it.decision.padEnd(8)} ${it.cap.padEnd(14)} ${it.type}  ${it.peer}$times")
            }
        }
    },
    Command(listOf("rules"), "rules [--list] [--dry-run]", "Automation rules (arrives with the rules engine).", flags = setOf("list", "dry-run")) {
        throw Fail(Exit.ERROR, "error: the rules engine is not part of this build yet")
    },

    // ------------------------------------------------------------------------------------------ daemon & shell
    Command(listOf("daemon", "status"), "daemon status [--json]", "Is the daemon running?", read = true) { a ->
        val h = api.health()
        emit(a.json, dev.connect.api.model.HealthView.serializer(), h) {
            out.println("running — ${h.status}, up ${h.uptimeMs / 1000}s, plugins: ${h.plugins.joinToString { "${it.id} ${it.health}" }}")
        }
    },
    Command(listOf("daemon", "start"), "daemon start", "Start the daemon in the background.") { DaemonControl.start(this) },
    Command(listOf("daemon", "stop"), "daemon stop", "Stop the daemon.") {
        runCatching { api.shutdown() }
            .onFailure { if (it is dev.connect.api.client.DaemonUnreachable) { out.println("not running"); return@Command } else throw it }
        out.println("stopping")
    },
    Command(listOf("shell", "install"), "shell install [--to DEVICE...]",
        "Add “Send to → CONNECT” entries (Windows SendTo folder), one per paired device unless --to is given.",
        options = setOf("to")) { a -> ShellIntegration.install(this, a.opt("to")) },
    Command(listOf("shell", "uninstall"), "shell uninstall", "Remove the Send To entries.") { ShellIntegration.uninstall(this) },
)

/** Send with a progress bar on stderr and results on stdout (`connect send x --json | jq` works). */
private suspend fun Ctx.sendFiles(files: List<Path>, to: String, queue: Boolean, json: Boolean) = coroutineScope {
    if (queue) {
        val results = files.map { api.send(it.toString(), to) }
        if (json) out.println(pretty.encodeToString(ListSerializer(dev.connect.api.model.SendResult.serializer()), results))
        else results.forEach { out.println("queued ${it.transfer.name} (${it.transferId})") }
        return@coroutineScope
    }
    val state = java.util.concurrent.ConcurrentHashMap<String, TransferDto>()
    val ids = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    fun finished() = ids.isNotEmpty() && ids.all { state[it]?.done == true }
    // Subscribe before sending so no event can slip past.
    val follower = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        api.events("files.*").takeWhile { e ->
            val d = e.data as? JsonObject ?: return@takeWhile true
            val id = d["transferId"]?.jsonPrimitive?.contentOrNull ?: return@takeWhile true
            if (id !in ids) return@takeWhile true
            val cur = state[id] ?: return@takeWhile true
            state[id] = when (e.topic) {
                "files.progress" -> cur.copy(
                    bytes = d["bytes"]?.jsonPrimitive?.longOrNull ?: cur.bytes, rateBps = d["rate"]?.jsonPrimitive?.longOrNull ?: cur.rateBps,
                    state = if (cur.state == "QUEUED" || cur.state == "OFFERED") "ACTIVE" else cur.state)
                "files.complete" -> cur.copy(bytes = cur.size, state = "COMPLETE")
                "files.failed" -> cur.copy(state = "FAILED", error = d["error"]?.jsonPrimitive?.contentOrNull)
                "files.state" -> runCatching { ApiJson.json.decodeFromJsonElement(TransferDto.serializer(), d) }.getOrNull()?.let {
                    if (cur.done) cur else it
                } ?: cur
                else -> cur
            }
            !finished()
        }.collect { }
    }
    delay(150) // let the WebSocket attach
    for (f in files) {
        val r = api.send(f.toString(), to)
        state[r.transferId] = r.transfer
        ids += r.transferId
    }
    val bar = if (env.interactive && !json) ProgressBar(err) else null
    // Repaint while waiting; also re-read the list now and then in case the stream was interrupted.
    var ticks = 0
    while (!finished()) {
        bar?.draw(ids.mapNotNull { state[it] })
        delay(250)
        if (follower.isCompleted || ++ticks % 40 == 0) api.transfers().filter { it.transferId in ids && it.done }.forEach { state[it.transferId] = it }
    }
    follower.cancel()
    bar?.finish(ids.mapNotNull { state[it] })
    val results = ids.mapNotNull { state[it] }
    if (json) out.println(pretty.encodeToString(ListSerializer(TransferDto.serializer()), results))
    else results.forEach { t ->
        if (t.state == "COMPLETE") out.println("sent ${t.name} (${human(t.size)})")
        else out.println("${t.state.lowercase()}: ${t.name}${t.error?.let { " — $it" } ?: ""}")
    }
    if (results.any { it.state != "COMPLETE" }) throw Fail(Exit.ERROR, "")
}

class ProgressBar(private val err: java.io.PrintStream) {
    private var last = 0L
    fun draw(ts: List<TransferDto>) {
        val now = System.currentTimeMillis()
        if (now - last < 200) return
        last = now
        val total = ts.sumOf { it.size }.coerceAtLeast(1)
        val bytes = ts.sumOf { it.bytes }
        val rate = ts.sumOf { it.rateBps }
        val pct = (bytes * 100 / total).toInt()
        val width = 30
        val filled = pct * width / 100
        val name = if (ts.size == 1) ts[0].name else "${ts.count { it.done }}/${ts.size} files"
        val bar = "#".repeat(filled) + ".".repeat(width - filled)
        err.print("\r[$bar] %3d%%  %s/%s  %s/s  %s   ".format(pct, human(bytes), human(total), human(rate), name.take(32)))
        err.flush()
    }
    fun finish(ts: List<TransferDto>) { last = 0; draw(ts); err.println() }
}
