// dragAndDropTarget / dragData are experimental in Compose 1.9 desktop; the Island is their only user.
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.connect.ui.desktop.island

import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.DeviceView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.awt.MouseInfo
import java.net.URI
import java.nio.file.Path

/**
 * island-window.md "Drag and drop onto the Island": a file drag expands the Island and each connected device's card
 * becomes a drop zone. The cards report where they are; the drop goes to the card under the cursor, or to the only
 * connected device when there is just one.
 */
internal class DropZones {
    private val bounds = HashMap<String, Rect>()

    fun place(deviceId: String, rect: Rect) { bounds[deviceId] = rect }

    fun deviceAt(point: Offset): String? = bounds.entries.firstOrNull { it.value.contains(point) }?.key
}

/** Records a device card's bounds (window pixels) as its drop zone. */
internal fun Modifier.dropZone(zones: DropZones, deviceId: String) =
    onGloballyPositioned { zones.place(deviceId, it.boundsInWindow()) }

/** `CONNECT_ISLAND_DEBUG=1` traces the drag-and-drop and hit-testing path to stdout. */
internal val islandDebug = System.getenv("CONNECT_ISLAND_DEBUG") == "1"

internal fun debug(msg: String) { if (islandDebug) println("island: $msg") }

/** What a finished drop asks for: these files to that device. */
internal data class DropRequest(val files: List<Path>, val device: DeviceView)

@Composable
internal fun Modifier.islandDropTarget(
    window: java.awt.Window,
    zones: DropZones,
    devices: () -> List<DeviceView>?,
    onDragging: (Boolean) -> Unit,
    onDrop: (DropRequest?) -> Unit,
): Modifier {
    val density = LocalDensity.current.density
    val target = remember(window, zones) {
        object : DragAndDropTarget {
            override fun onStarted(event: DragAndDropEvent) = debug("drag started")
            override fun onEntered(event: DragAndDropEvent) { debug("drag entered"); onDragging(true) }
            override fun onExited(event: DragAndDropEvent) { debug("drag exited"); onDragging(false) }
            override fun onEnded(event: DragAndDropEvent) { debug("drag ended"); onDragging(false) }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = (event.dragData() as? DragData.FilesList)?.readFiles().orEmpty().map { Path.of(URI(it)) }
                val connected = devices().orEmpty().filter { it.connected }
                // The cursor in window pixels: AWT reports screen user-space units, Compose lays out in pixels.
                val p = MouseInfo.getPointerInfo()?.location
                val here = p?.let { Offset((it.x - window.x) * density, (it.y - window.y) * density) }
                val id = here?.let(zones::deviceAt)
                val device = connected.firstOrNull { it.id == id } ?: connected.singleOrNull()
                debug("drop: ${files.size} file(s) at $here -> ${device?.name}")
                onDrop(if (files.isNotEmpty() && device != null) DropRequest(files, device) else null)
                return files.isNotEmpty() && device != null
            }
        }
    }
    return dragAndDropTarget(shouldStartDragAndDrop = { it.dragData() is DragData.FilesList }, target = target)
}

/** Sends through the local API, off the UI thread, and reports one line for the Island to show. */
internal fun CoroutineScope.send(request: DropRequest, report: (String) -> Unit) = launch(Dispatchers.IO) {
    val n = request.files.size
    val line = runCatching {
        ConnectClient.fromHome(ConnectClient.defaultHome()).use { c -> request.files.forEach { c.send(it.toString(), request.device.id) } }
    }.fold(
        onSuccess = { "SENDING ${if (n == 1) request.files.single().fileName else "$n FILES"} TO ${request.device.name.uppercase()}" },
        onFailure = { "SEND FAILED: ${it.message ?: it::class.simpleName}" },
    )
    report(line)
}
