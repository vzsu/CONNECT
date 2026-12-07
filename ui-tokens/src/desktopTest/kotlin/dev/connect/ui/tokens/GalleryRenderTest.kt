package dev.connect.ui.tokens

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the preview gallery in both themes to `build/gallery/{dark,light}.png` — the "every component renders
 * correctly in both themes, shown in a preview gallery" acceptance item, reviewable without a display.
 */
class GalleryRenderTest {
    private fun render(dark: Boolean): File {
        val out = File("build/gallery/${if (dark) "dark" else "light"}.png").apply { parentFile.mkdirs() }
        ImageComposeScene(width = 1000, height = 2700, density = Density(1.5f)) { ThemedGallery(dark) }.use { scene ->
            // A few frames so fonts load and the islands settle at their target sizes.
            var t = 0L
            repeat(120) { scene.render(t); t += 16_000_000L }
            val png = scene.render(t).encodeToData(EncodedImageFormat.PNG) ?: error("encode failed")
            out.writeBytes(png.bytes)
        }
        return out
    }

    @Test fun `gallery renders in both themes`() {
        listOf(true, false).forEach { dark ->
            val f = render(dark)
            assertTrue(f.length() > 10_000, "${f.name} looks empty (${f.length()} bytes)")
        }
    }
}
