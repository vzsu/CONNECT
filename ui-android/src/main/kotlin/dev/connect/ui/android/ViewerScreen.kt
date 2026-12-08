package dev.connect.ui.android

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.viewinterop.AndroidView
import dev.connect.api.model.StateSnapshot
import dev.connect.ui.tokens.ConnectTheme
import dev.connect.ui.tokens.ConnectTokens
import dev.connect.ui.tokens.DotGlyph
import dev.connect.ui.tokens.FileKind
import dev.connect.ui.tokens.FileTileModel
import dev.connect.ui.tokens.Glyphs
import dev.connect.ui.tokens.ProgressPill
import kotlinx.coroutines.delay
import java.io.File

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f
private const val POSITION_POLL_MILLIS = 250L

/**
 * app-shell.md "Files → viewer": photos and videos open here, not in another app. Swipe between them; pinch or
 * double-tap to zoom a photo; a video plays in place with our own controls. "Open with" hands off when wanted.
 */
@Composable
fun ViewerScreen(id: String, state: StateSnapshot, platform: PlatformActions, back: () -> Unit) {
    val items = remember(state.transfers) { state.fileTiles().filter { it.isMedia() && it.location != null } }
    val start = items.indexOfFirst { it.id == id }.coerceAtLeast(0)
    if (items.isEmpty()) { back(); return }
    val pager = rememberPagerState(initialPage = start) { items.size }
    var chrome by remember { mutableStateOf(true) }
    Box(Modifier.fillMaxSize().background(ConnectTheme.palette.ink)) {
        HorizontalPager(
            pager,
            Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            // One photo per swipe, however hard the fling.
            flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(1)),
        ) { page ->
            val item = items[page]
            when (item.kind) {
                FileKind.VIDEO -> VideoPage(item, active = page == pager.currentPage) { chrome = !chrome }
                else -> PhotoPage(item, platform) { chrome = !chrome }
            }
        }
        if (chrome) ViewerBar(items[pager.currentPage], "${pager.currentPage + 1} / ${items.size}", platform, back)
    }
}

internal fun FileTileModel.isMedia() = kind == FileKind.PHOTO || kind == FileKind.VIDEO

@Composable
private fun ViewerBar(item: FileTileModel, position: String, platform: PlatformActions, back: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(ConnectTheme.palette.surface).padding(ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Back", onClick = back)) { DotGlyph(Glyphs.CHEVRON_LEFT, contentDescription = "Back") }
        Column(Modifier.weight(1f)) {
            Body(item.name)
            Label("${item.date} · ${item.size} · $position")
        }
        Box(Modifier.clickable(role = Role.Button, onClickLabel = "Open with another app") { item.location?.let(platform::open) }) {
            DotGlyph(Glyphs.SEND, contentDescription = "Open with")
        }
    }
}

@Composable
private fun PhotoPage(item: FileTileModel, platform: PlatformActions, toggleChrome: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // Decoded at screen size (subsampled), never at camera size: a 50 MP photo must not cost 200 MB.
        val px = with(LocalDensity.current) { maxOf(maxWidth, maxHeight).roundToPx() }
        val image by produceState<ImageBitmap?>(null, item.location) { value = item.location?.let { platform.image(it, px) } }
        var scale by remember { mutableFloatStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }
        val zoom = rememberTransformableState { z, pan, _ ->
            scale = (scale * z).coerceIn(1f, MAX_ZOOM)
            offset = if (scale == 1f) Offset.Zero else offset + pan
        }
        val img = image
        if (img == null) {
            DotGlyph(Glyphs.FILE, dotSize = ConnectTokens.Size.glyphDotLarge)
        } else {
            Image(
                img,
                contentDescription = item.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { toggleChrome() },
                            onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = DOUBLE_TAP_ZOOM },
                        )
                    }
                    // Pinch always zooms; panning only while zoomed, so at 1× the pager keeps horizontal swipes.
                    .transformable(zoom, canPan = { scale > 1f })
                    .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
            )
        }
    }
}

@Composable
private fun VideoPage(item: FileTileModel, active: Boolean, toggleChrome: () -> Unit) {
    val loc = item.location ?: return
    var view by remember { mutableStateOf<VideoView?>(null) }
    var playing by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(active, view) {
        val v = view ?: return@LaunchedEffect
        if (active) v.start() else v.pause()
        while (active) {
            playing = v.isPlaying
            fraction = if (v.duration > 0) v.currentPosition.toFloat() / v.duration else 0f
            delay(POSITION_POLL_MILLIS)
        }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoURI(if (loc.startsWith("content:") || loc.startsWith("file:")) Uri.parse(loc) else Uri.fromFile(File(loc)))
                    setOnPreparedListener { it.isLooping = false }
                    view = this
                }
            },
            modifier = Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { toggleChrome() }) },
            onRelease = { it.stopPlayback() },
        )
        VideoControls(view, playing, fraction, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun VideoControls(view: VideoView?, playing: Boolean, fraction: Float, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().padding(ConnectTokens.Space.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        Box(
            Modifier.size(ConnectTokens.Size.control).clickable(role = Role.Button, onClickLabel = if (playing) "Pause" else "Play") {
                view?.let { if (it.isPlaying) it.pause() else it.start() }
            },
            contentAlignment = Alignment.Center,
        ) { DotGlyph(if (playing) Glyphs.PAUSE else Glyphs.PLAY, contentDescription = if (playing) "Pause" else "Play") }
        Box(
            Modifier.weight(1f).size(ConnectTokens.Size.control).pointerInput(view) {
                detectTapGestures { o -> view?.let { v -> if (v.duration > 0) v.seekTo((o.x / size.width * v.duration).toInt()) } }
            },
            contentAlignment = Alignment.Center,
        ) { ProgressPill(fraction, contentDescription = "Seek") }
    }
}
