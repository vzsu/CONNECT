package dev.connect.ui.tokens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow

/** What kind of file, from its name: decides grid (photo, video) or list (the rest). */
enum class FileKind(val label: String) {
    PHOTO("Photos"), VIDEO("Videos"), DOCUMENT("Documents"), OTHER("Other");

    companion object {
        private val photo = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp")
        private val video = setOf("mp4", "mkv", "mov", "webm", "avi", "3gp", "m4v")
        private val document = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv", "rtf", "odt")

        fun of(name: String): FileKind = when (name.substringAfterLast('.', "").lowercase()) {
            in photo -> PHOTO
            in video -> VIDEO
            in document -> DOCUMENT
            else -> OTHER
        }
    }
}

/** One file in the gallery (app-shell.md "Files"); [location] is what the platform's loader and opener understand. */
data class FileTileModel(
    val id: String,
    val name: String,
    val date: String,
    val size: String,
    val from: String,
    val location: String?,
    val kind: FileKind = FileKind.of(name),
)

/**
 * app-shell.md "Files": filter pills, a grid of thumbnails for photos and videos, then a list of everything else.
 * Thumbnails come from [thumbnail], called off the UI thread by the platform; nothing is fetched over the network.
 */
@Composable
fun FilesGallery(
    items: List<FileTileModel>,
    thumbnail: suspend (FileTileModel) -> ImageBitmap?,
    onOpen: (FileTileModel) -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
) {
    var filter by remember { mutableStateOf<FileKind?>(null) }
    val shown = items.filter { filter == null || it.kind == filter }
    val media = shown.filter { it.kind == FileKind.PHOTO || it.kind == FileKind.VIDEO }
    val rest = shown - media.toSet()
    LazyVerticalGrid(
        GridCells.Adaptive(ConnectTokens.Size.tile),
        modifier.fillMaxSize(),
        contentPadding = PaddingValues(ConnectTokens.Space.m),
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.s),
    ) {
        item("header", span = { GridItemSpan(maxLineSpan) }) { header() }
        item("filters", span = { GridItemSpan(maxLineSpan) }) { FilterRow(filter) { filter = it } }
        if (shown.isEmpty()) {
            item("empty", span = { GridItemSpan(maxLineSpan) }) {
                val style = ConnectTheme.type.body.copy(color = ConnectTheme.palette.textSecondary)
                BasicText("Nothing here yet. Files you send or receive show up here.", style = style)
            }
        }
        items(media, key = { it.id }) { MediaTile(it, thumbnail, onOpen) }
        items(rest, key = { it.id }, span = { GridItemSpan(maxLineSpan) }) { FileRow(it, onOpen) }
    }
}

@Composable
private fun FilterRow(selected: FileKind?, onSelect: (FileKind?) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs)) {
        FilterPill("All", selected == null) { onSelect(null) }
        FileKind.entries.forEach { k -> FilterPill(k.label, selected == k) { onSelect(k) } }
    }
}

/** A selectable pill: surfaceHigh fill when selected, hairline outline otherwise. */
@Composable
fun FilterPill(text: String, selected: Boolean, onClick: () -> Unit) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.pill)
    Box(
        Modifier.height(ConnectTokens.Size.controlSmall).clip(shape)
            .background(if (selected) p.surfaceHigh else p.ink)
            .border(ConnectTokens.Stroke.hairline, if (selected) p.textSecondary else p.stroke, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = ConnectTokens.Space.m),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(text.uppercase(), style = ConnectTheme.type.label.copy(color = if (selected) p.textPrimary else p.textSecondary))
    }
}

@Composable
private fun MediaTile(f: FileTileModel, thumbnail: suspend (FileTileModel) -> ImageBitmap?, onOpen: (FileTileModel) -> Unit) {
    val p = ConnectTheme.palette
    val shape = RoundedCornerShape(ConnectTokens.Radius.tight)
    val image by produceState<ImageBitmap?>(null, f.id) { value = runCatching { thumbnail(f) }.getOrNull() }
    Column(
        Modifier.clickable(role = Role.Button, onClickLabel = "Open ${f.name}") { onOpen(f) },
        verticalArrangement = Arrangement.spacedBy(ConnectTokens.Space.xs),
    ) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(p.surface).border(ConnectTokens.Stroke.hairline, p.stroke, shape),
            contentAlignment = Alignment.Center,
        ) {
            val img = image
            if (img != null) {
                Image(img, contentDescription = f.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                DotGlyph(Glyphs.FILE, dotSize = ConnectTokens.Size.glyphDotLarge, color = p.textTertiary)
            }
            if (f.kind == FileKind.VIDEO) {
                Box(Modifier.align(Alignment.BottomStart).padding(ConnectTokens.Space.xs)) { DotGlyph(Glyphs.PLAY, color = p.textPrimary) }
            }
        }
        BasicText(f.name, style = ConnectTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
        BasicText("${f.date} · ${f.size}", style = ConnectTheme.type.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FileRow(f: FileTileModel, onOpen: (FileTileModel) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(ConnectTokens.Radius.tight))
            .clickable(role = Role.Button, onClickLabel = "Open ${f.name}") { onOpen(f) }
            .padding(vertical = ConnectTokens.Space.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ConnectTokens.Space.m),
    ) {
        DotGlyph(Glyphs.FILE, color = ConnectTheme.palette.textSecondary)
        Column(Modifier.weight(1f)) {
            BasicText(f.name, style = ConnectTheme.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText("FROM ${f.from.uppercase()}", style = ConnectTheme.type.label, maxLines = 1)
        }
        BasicText("${f.date} · ${f.size}", style = ConnectTheme.type.label.copy(textAlign = TextAlign.End), maxLines = 1)
    }
}
