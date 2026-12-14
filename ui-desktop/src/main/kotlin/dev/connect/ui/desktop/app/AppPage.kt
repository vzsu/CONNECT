package dev.connect.ui.desktop.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import dev.connect.api.client.ConnectClient
import dev.connect.api.model.AuditView
import dev.connect.api.model.DeviceView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.desktop.island.chip
import dev.connect.ui.desktop.video.LibVlc
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.AppsMatrix
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.FileKind
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.FilesGallery
import dev.connect.ui.tokens.Glyphs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val TIME = DateTimeFormatter.ofPattern("d MMM HH:mm:ss")
private const val THUMB_PX = 320
private const val AUDIT_SHOWN = 50

/** What the window shows: one of the four shared destinations, or the PC's own Settings and Admin. */
enum class AppPage { HOME, CONTROLS, APPS, FILES, SETTINGS, ADMIN }

/** The PC window's side windows: a video, or a device to drive. */
internal class Openers(val video: (String) -> Unit, val drive: (DeviceView) -> Unit, val photo: (List<FileTileModel>, Int) -> Unit)

/** One destination's content (app-shell.md "The PC window"). */
@Composable
internal fun PageContent(page: AppPage, state: StateSnapshot, data: AppData, actions: Actions, notice: String?, open: Openers) {
    when (page) {
        AppPage.FILES -> FilesPage(state, notice, open)
        AppPage.HOME -> Page("Home", state.node.name) {
            notice?.let { Body(it, alert = it.contains("FAILED") || it.contains("COULDN'T")) }
            state.pairings.forEach { PendingPairing(it, actions) }
            DevicesSection(state, actions)
        }
        AppPage.CONTROLS -> ControlsPage(state, open.drive)
        AppPage.APPS -> Page("Apps", "What works where") { Card { AppsMatrix() } }
        AppPage.SETTINGS -> Page("Settings", state.node.name) {
            notice?.let { Body(it, alert = it.contains("FAILED") || it.contains("COULDN'T")) }
            data.settings?.let { SettingsSections(state.node, it, actions) }
            AboutSection(state.node)
        }
        AppPage.ADMIN -> AdminPage(actions)
    }
}

/** The PC's default view: every file that came or went, as a gallery. */
@Composable
private fun FilesPage(state: StateSnapshot, notice: String?, open: Openers) {
    val tiles = state.fileTiles()
    FilesGallery(
        items = tiles,
        thumbnail = { t -> t.location?.let { PcThumbnails.load(it, THUMB_PX) } },
        // Photos open in the built-in viewer, videos in the VLC-backed player when VLC is installed; the rest in their app.
        onOpen = { t ->
            val photos = tiles.filter { it.kind == FileKind.PHOTO && it.location != null }
            when {
                t.location == null -> Unit
                t.kind == FileKind.PHOTO -> open.photo(photos, photos.indexOf(t))
                t.kind == FileKind.VIDEO && LibVlc.available -> open.video(t.location!!)
                else -> PcThumbnails.open(t.location!!)
            }
        },
        modifier = Modifier.fillMaxSize().padding(ConnectTokens.Space.l),
    ) {
        Column(Modifier.padding(bottom = ConnectTokens.Space.m)) {
            Label("Files")
            Title("Received and sent")
            notice?.let { Body(it) }
        }
    }
}

@Composable
private fun ControlsPage(state: StateSnapshot, drive: (DeviceView) -> Unit) {
    val connected = state.devices.filter { it.paired && it.connected }
    Page("Controls", "Drive another device") {
        if (connected.isEmpty()) Body("No devices connected.", secondary = true)
        connected.forEach { d ->
            Card {
                DeviceChip(d.chip(), expanded = true)
                ActionPill("Use this PC's mouse and keyboard", { drive(d) }, glyph = Glyphs.CURSOR, compact = true)
            }
        }
        Body(
            "A phone shows a cursor and takes taps, swipes, Back, Home and typing once CONNECT control is on there " +
                "(its Controls tab → Allow control of this phone). Seeing the phone's screen here comes with mirroring.",
            secondary = true,
        )
    }
}

/** app-shell.md "Admin": the panic switch and the audit trail of capability decisions. */
@Composable
private fun AdminPage(actions: Actions) {
    val audit by produceState(emptyList<AuditView>()) {
        value = withContext(Dispatchers.IO) {
            runCatching { ConnectClient.fromHome(ConnectClient.defaultHome()).use { it.audit(limit = AUDIT_SHOWN) } }.getOrDefault(emptyList())
        }
    }
    Page("Admin", "Capabilities and audit") {
        Card(alert = true) {
            Body("Panic revokes every capability granted to every device, at once. Pairings stay; grants must be given again.")
            ActionPill(
                "Revoke everything",
                { actions.run("COULDN'T REVOKE", "Every capability revoked") { it.panic() } },
                destructive = true,
                glyph = Glyphs.LOCK,
            )
        }
        Section("Audit") {
            Card {
                if (audit.isEmpty()) Body("No capability decisions recorded.", secondary = true)
                Column(verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
                    audit.forEach { a ->
                        val time = TIME.format(Instant.ofEpochMilli(a.ts).atZone(ZoneId.systemDefault()))
                        Mono("$time  ${a.decision.padEnd(DECISION_PAD)} ${a.cap}  ${a.type}${if (a.count > 1) " ×${a.count}" else ""}")
                    }
                }
            }
        }
    }
}

private const val DECISION_PAD = 6
