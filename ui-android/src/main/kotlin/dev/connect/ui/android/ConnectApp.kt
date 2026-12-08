package dev.connect.ui.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.connect.api.model.DeviceView
import dev.connect.api.model.PairingView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ActionPill
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.MotionRole
import dev.connect.ui.tokens.motionSpec
import dev.connect.ui.tokens.motionSpecOf
import kotlinx.coroutines.delay
import java.nio.file.Path

sealed interface Route {
    data object Home : Route
    data class Device(val id: String) : Route
    data object Transfers : Route
    data object Settings : Route
    data object AddDevice : Route
    data object Gallery : Route
}

/**
 * The Android app's whole UI. [home] is the daemon's home directory (api.port + api.token live there); everything
 * else arrives through the local API.
 */
@Composable
fun ConnectApp(home: () -> Path, platform: PlatformActions) {
    ConnectTheme(dark = isSystemInDarkTheme(), reducedMotion = platform.reducedMotion) {
        val scope = rememberCoroutineScope()
        val controller = remember { ConnectController(home, scope) }
        DisposableEffect(controller) { controller.start(); onDispose { controller.stop() } }
        LifecycleResumeEffect(platform) { platform.refresh(); onPauseOrDispose { } }

        val link by controller.link.collectAsStateWithLifecycle()
        val state by controller.state.collectAsStateWithLifecycle()
        val service by platform.service.collectAsStateWithLifecycle()

        Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink).safeDrawingPadding().imePadding()) {
            val snapshot = state
            if (link == Link.Up && snapshot != null) {
                Navigator(controller, snapshot, platform)
            } else {
                DaemonDown(link, service, platform)
            }
            Messages(controller, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun Navigator(controller: ConnectController, state: StateSnapshot, platform: PlatformActions) {
    val stack = remember { mutableStateListOf<Route>(Route.Home) }
    val route = stack.last()
    BackHandler(enabled = stack.size > 1) { stack.removeAt(stack.lastIndex) }
    val go: (Route) -> Unit = { stack += it }
    val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }

    // A pending pairing is modal: comparing the code is the one thing that matters until it is answered.
    val pairing = state.pairings.firstOrNull()
    val celebrate = rememberJustPaired(pairing, state)
    // Resolved here: they depend on the reduced-motion setting, which is read in composition.
    val slide = motionSpecOf<IntOffset>(MotionRole.EMPHASIS)
    val fade = motionSpec(MotionRole.STANDARD)
    AnimatedContent(
        targetState = pairing?.id ?: celebrate?.let { "$CONNECTED_PREFIX${it.id}" } ?: route,
        transitionSpec = {
            (slideInHorizontally(slide) { it / SLIDE_FRACTION } + fadeIn(fade)).togetherWith(fadeOut(fade))
        },
        label = "route",
    ) { target ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = ConnectTokens.Size.contentMax).fillMaxWidth()) {
                when (target) {
                    is String -> when {
                        target.startsWith(CONNECTED_PREFIX) && celebrate != null -> ConnectedScreen(celebrate)
                        pairing != null -> PairingScreen(pairing, controller)
                    }
                    is Route -> RouteScreen(target, state, controller, platform, go, back)
                }
            }
        }
    }
}

/** The daemon is not answering. Never a blank screen: say why and offer the one action that fixes it. */
@Composable
internal fun DaemonDown(link: Link, service: ServiceStatus, platform: PlatformActions) {
    Column(
        Modifier.fillMaxSize().padding(ConnectTokens.Space.l),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val (glyph, title, detail) = when {
            link is Link.Denied -> Triple(Glyphs.LOCK, "Can't reach CONNECT", link.reason)
            service == ServiceStatus.PAUSED -> Triple(Glyphs.PAUSE, "Paused", "Not discoverable and not connected until you resume.")
            service == ServiceStatus.FAILED -> Triple(Glyphs.ALERT, "CONNECT couldn't start", "Check the notification for the reason, then try again.")
            service == ServiceStatus.STARTING || link == Link.Connecting -> Triple(Glyphs.WIFI, "Starting", "Bringing CONNECT up…")
            else -> Triple(Glyphs.ALERT, "Daemon stopped", "CONNECT isn't running on this device.")
        }
        DotGlyph(
            glyph, dotSize = ConnectTokens.Size.glyphDotLarge,
            color = if (service == ServiceStatus.FAILED) ConnectTheme.palette.accent else ConnectTheme.palette.textPrimary,
        )
        Title(title)
        Body(detail, secondary = true, align = androidx.compose.ui.text.style.TextAlign.Center)
        when (service) {
            ServiceStatus.PAUSED -> ActionPill("Resume", platform::resumeService, glyph = Glyphs.PLAY)
            ServiceStatus.STARTING -> Unit
            else -> ActionPill("Start", platform::startService, glyph = Glyphs.PLAY)
        }
    }
}

/** One-line errors, shown for a few seconds above the bottom edge. */
@Composable
private fun Messages(controller: ConnectController, modifier: Modifier) {
    var text by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(controller) {
        controller.messages.collect { m -> text = m; delay(MESSAGE_MS); if (text == m) text = null }
    }
    AnimatedVisibility(
        visible = text != null,
        modifier = modifier.padding(ConnectTokens.Space.m),
        enter = slideInVertically(motionSpecOf<IntOffset>(MotionRole.STANDARD)) { it } + fadeIn(motionSpec()),
        exit = slideOutVertically(motionSpecOf<IntOffset>(MotionRole.STANDARD)) { it } + fadeOut(motionSpec()),
    ) {
        Card(Modifier.widthIn(max = ConnectTokens.Size.contentMax), alert = true) { Body(text ?: "") }
    }
}

@Composable
private fun RouteScreen(
    target: Route,
    state: StateSnapshot,
    controller: ConnectController,
    platform: PlatformActions,
    go: (Route) -> Unit,
    back: () -> Unit,
) = when (target) {
    Route.Home -> HomeScreen(state, controller, platform, go)
    is Route.Device -> DeviceScreen(target.id, state, controller, platform, back)
    Route.Transfers -> TransfersScreen(state, controller, back)
    Route.Settings -> SettingsScreen(state, platform, go, back)
    Route.AddDevice -> AddDeviceScreen(controller, back)
    Route.Gallery -> GalleryScreen(back)
}

private const val SLIDE_FRACTION = 6
private const val CONNECTED_PREFIX = "connected:"
private const val CONNECTED_MILLIS = 3_500L

/**
 * The device a pairing just produced, for [CONNECTED_MILLIS] once it is paired and connected: the pairing screen
 * hands over to [ConnectedScreen] instead of dropping straight back to Home, so both ends see the same moment.
 */
@Composable
private fun rememberJustPaired(pairing: PairingView?, state: StateSnapshot): DeviceView? {
    var waitingFor by remember { mutableStateOf<String?>(null) }
    var shown by remember { mutableStateOf<DeviceView?>(null) }
    LaunchedEffect(pairing?.id) { if (pairing != null) waitingFor = pairing.peer }
    LaunchedEffect(pairing, state.devices, waitingFor) {
        val peer = waitingFor ?: return@LaunchedEffect
        if (pairing != null) return@LaunchedEffect
        state.devices.firstOrNull { it.id == peer && it.paired && it.connected }?.let { shown = it; waitingFor = null }
    }
    LaunchedEffect(shown) { if (shown != null) { delay(CONNECTED_MILLIS); shown = null } }
    return shown
}
private const val MESSAGE_MS = 4_000L
