package dev.connect.plugins.input

import dev.connect.core.envelope.Envelope
import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.PluginDecl
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import dev.connect.core.input.InputInjector
import dev.connect.core.plugin.DownReason
import dev.connect.core.plugin.PeerHandle
import dev.connect.core.plugin.Plugin
import dev.connect.core.plugin.PluginContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Pointer motion, relative. [seq] orders datagrams: an older one than the last applied is dropped (latest-wins). */
@Serializable data class MoveBody(val dx: Float, val dy: Float, val seq: Long)

@Serializable data class ScrollBody(val dx: Float, val dy: Float, val seq: Long)

@Serializable data class ButtonBody(val button: Int, val down: Boolean)

@Serializable data class KeyBody(val code: Int, val down: Boolean)

@Serializable data class TextBody(val text: String)

/**
 * Remote mouse and keyboard (app-shell.md "Controls", input-edge-crossing.md message types).
 *
 * Source side ([source]): the local UI streams events in through the daemon's `/v1/input/stream`.
 * Target side: [injector] applies them; a node without one (Android until Shizuku lands) cannot be driven.
 *
 * Latency choices: moves and scroll ride REALTIME datagrams — unreliable, newest-wins, guarded by a per-peer sequence
 * ([InputGate]) so a late packet never drags the pointer backwards. Buttons, keys and text ride CONTROL (reliable,
 * ordered): a lost key-up is a stuck key, and a lost click is a lie. Everything held is released when the source goes.
 */
class InputPlugin(private val injector: InputInjector?) : Plugin {
    override val decl = PluginDecl(id = ID, version = 1, sends = TYPES, receives = TYPES)
    override val typeCaps = TYPES.associateWith { CAP }

    private lateinit var ctx: PluginContext
    private val gate = InputGate()

    /** The sending half, used by the local API's input stream. */
    val source = InputSource { to, type, cls, payload -> ctx.send(to, ctx.envelope(type, CAP, cls, payload, to, null)) }

    override suspend fun onStart(ctx: PluginContext) { this.ctx = ctx }
    override suspend fun onPeerUp(peer: PeerHandle) = Unit
    override suspend fun onPeerDown(peer: NodeId, reason: DownReason) = release(peer)
    override suspend fun onCapsChanged(peer: PeerHandle) { if (CAP !in peer.caps) release(peer.id) }
    override suspend fun onStop() = gate.peers().forEach { release(it) }

    override suspend fun handle(peer: PeerHandle, env: Envelope) {
        val inj = injector ?: return
        when (env.type) {
            MOVE -> Wire.read<MoveBody>(env.payload).let { if (gate.freshMove(peer.id, it.seq)) inj.move(it.dx, it.dy) }
            SCROLL -> Wire.read<ScrollBody>(env.payload).let { if (gate.freshScroll(peer.id, it.seq)) inj.scroll(it.dx, it.dy) }
            BUTTON -> Wire.read<ButtonBody>(env.payload).let { gate.track(peer.id, BUTTON_BASE + it.button, it.down); inj.button(it.button, it.down) }
            KEY -> Wire.read<KeyBody>(env.payload).let { gate.track(peer.id, it.code, it.down); inj.key(it.code, it.down) }
            TEXT -> inj.text(Wire.read<TextBody>(env.payload).text)
        }
    }

    private fun release(peer: NodeId) {
        val inj = injector ?: return
        gate.forget(peer).forEach { code -> if (code >= BUTTON_BASE) inj.button(code - BUTTON_BASE, false) else inj.key(code, false) }
    }

    override fun state(): JsonElement = buildJsonObject {
        put("target", injector != null); put("applied", gate.applied); put("dropped", gate.dropped)
    }

    override suspend fun command(name: String, args: JsonObject): JsonElement? = when (name) {
        "stats" -> state()
        else -> error("unknown command $name")
    }

    companion object {
        const val ID = "input"
        const val CAP = "input.inject"
        const val MOVE = "input.move"
        const val SCROLL = "input.scroll"
        const val BUTTON = "input.button"
        const val KEY = "input.key"
        const val TEXT = "input.text"
        val TYPES = listOf(MOVE, SCROLL, BUTTON, KEY, TEXT)
        internal const val BUTTON_BASE = 0x1000
        internal const val MAX_TEXT = 4096
    }
}
