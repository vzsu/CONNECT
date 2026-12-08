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
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.desktop.island.chip
import dev.connect.ui.desktop.video.LibVlc
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.AppsMatrix
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DeviceChip
import dev.connect.ui.tokens.FileKind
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

/** One destination's content (app-shell.md "The PC window"). */
@Composable
internal fun PageContent(page: AppPage, state: StateSnapshot, data: AppData, actions: Actions, notice: String?, play: (String) -> Unit) {
    when (page) {
        AppPage.FILES -> FilesPage(state, notice, play)
        AppPage.HOME -> Page("Home", state.node.name) {
            notice?.let { Body(it, alert = it.contains("FAILED") || it.contains("COULDN'T")) }
            state.pairings.forEach { PendingPairing(it, actions) }
            DevicesSection(state, actions)
        }
        AppPage.CONTROLS -> ControlsPage(state)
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
private fun FilesPage(state: StateSnapshot, notice: String?, play: (String) -> Unit) {
    FilesGallery(
        items = state.fileTiles(),
        thumbnail = { t -> t.location?.let { PcThumbnails.load(it, THUMB_PX) } },
        // Videos play in our own VLC-backed window when VLC is installed; everything else opens in its default app.
        onOpen = { t -> t.location?.let { if (t.kind == FileKind.VIDEO && LibVlc.available) play(it) else PcThumbnails.open(it) } },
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
private fun ControlsPage(state: StateSnapshot) {
    val connected = state.devices.filter { it.paired && it.connected }
    Page("Controls", "Drive another device") {
        Card {
            Body(
                "Controlling a phone from this PC's mouse and keyboard needs the phone to accept input, which arrives " +
                    "with Shizuku (app-shell.md \"Controls\"). Until then, drive this PC from a phone: Controls → this PC.",
                secondary = true,
            )
        }
        connected.forEach { DeviceChip(it.chip(), expanded = true) }
        if (connected.isEmpty()) Body("No devices connected.", secondary = true)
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
