package dev.connect.plugins.input

import dev.connect.core.envelope.NodeId
import dev.connect.core.envelope.StreamClass
import dev.connect.core.envelope.Wire
import java.util.concurrent.ConcurrentHashMap

/** Source side: frames the local UI's events for a target and remembers what it holds down there. */
class InputSource(private val out: suspend (NodeId, String, StreamClass, ByteArray) -> Unit) {
    private val sentHeld = ConcurrentHashMap<NodeId, MutableSet<Int>>()
    @Volatile private var seq = 0L

    suspend fun move(to: NodeId, dx: Float, dy: Float) = out(to, InputPlugin.MOVE, StreamClass.REALTIME, Wire.body(MoveBody(dx, dy, ++seq)))
    suspend fun scroll(to: NodeId, dx: Float, dy: Float) = out(to, InputPlugin.SCROLL, StreamClass.REALTIME, Wire.body(ScrollBody(dx, dy, ++seq)))

    suspend fun button(to: NodeId, button: Int, down: Boolean) {
        note(to, InputPlugin.BUTTON_BASE + button, down)
        out(to, InputPlugin.BUTTON, StreamClass.CONTROL, Wire.body(ButtonBody(button, down)))
    }

    suspend fun key(to: NodeId, code: Int, down: Boolean) {
        note(to, code, down)
        out(to, InputPlugin.KEY, StreamClass.CONTROL, Wire.body(KeyBody(code, down)))
    }

    suspend fun text(to: NodeId, text: String) = out(to, InputPlugin.TEXT, StreamClass.CONTROL, Wire.body(TextBody(text.take(InputPlugin.MAX_TEXT))))

    /** The local UI's session ended: send explicit ups for anything it left held down on the target. */
    suspend fun releaseFrom(to: NodeId) {
        sentHeld.remove(to)?.forEach { code ->
            if (code >= InputPlugin.BUTTON_BASE) button(to, code - InputPlugin.BUTTON_BASE, false) else key(to, code, false)
        }
    }

    private fun note(to: NodeId, code: Int, down: Boolean) {
        val set = sentHeld.getOrPut(to) { ConcurrentHashMap.newKeySet() }
        if (down) set += code else set -= code
    }
}
