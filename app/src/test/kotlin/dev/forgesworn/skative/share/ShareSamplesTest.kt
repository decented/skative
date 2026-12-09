package dev.forgesworn.skative.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import java.io.File
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Draws the shareable things for real (Robolectric's native graphics mode rasterises) and writes
 * samples to `app/build/share-samples/` to look at: `bag-picture.png`, `paper-bag-page-N.png`
 * (each PDF page drawn onto a Bitmap, since Robolectric has no PdfDocument), `title-card-*.png`.
 *
 * It asserts only that the pictures are drawn and not blank. Whether they look right is for eyes.
 *
 * Opt-in: run with `SKATIVE_SHARE_SAMPLES=1 ./gradlew :app:testDebugUnitTest --tests '*ShareSamplesTest'`.
 * Native graphics can't share a test JVM with the legacy-graphics tests (the release variant's run failed
 * with `FileSystemAlreadyExistsException` and a Typeface `UnsatisfiedLinkError`), so it is skipped otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class ShareSamplesTest {

    @Before
    fun optIn() = Assume.assumeTrue(System.getenv("SKATIVE_SHARE_SAMPLES") != null)

    private val out = File(System.getProperty("user.dir"), "build/share-samples").also { it.mkdirs() }

    private fun sticker(seed: Int, file: File) {
        val bitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        val hue = (seed * 47 % 360).toFloat()
        val paint = Paint().apply {
            shader = LinearGradient(0f, 0f, 600f, 600f, Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.9f)), Color.HSVToColor(floatArrayOf((hue + 60) % 360, 0.8f, 0.4f)), Shader.TileMode.CLAMP)
        }
        Canvas(bitmap).drawRect(0f, 0f, 600f, 600f, paint)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
    }

    private fun nonBlank(bitmap: Bitmap): Boolean {
        val first = bitmap.getPixel(0, 0)
        for (x in 0 until bitmap.width step 7) for (y in 0 until bitmap.height step 7) if (bitmap.getPixel(x, y) != first) return true
        return false
    }

    @Test
    fun `the bag picture`() {
        val dir = File(out, "stickers").also { it.mkdirs() }
        val names = listOf("Kickflip", "Switch Backside Kickflip to fakie", "Ollie", "Heelflip", "Tic-tac", "Manual", "Boardslide", "Fakie Frontside Noseblunt Slide", "50-50", "Shove-it")
        val tiles = names.mapIndexed { i, name ->
            val file = File(dir, "$i.jpg")
            if (i != 4) sticker(i, file) // one tile has no sticker file
            BagImageTile(
                file.absolutePath, name, if (i % 2 == 0) "Switch · Flat ground" else "Ledge",
                if (i < 4) TileBadge(TileBadge.Kind.IN_THE_BAG, "In the bag") else TileBadge(TileBadge.Kind.LANDED, "Landed"),
            )
        }
        val picture = BagImageRenderer.render(BagImageContent("Sam's Skate bag", "4 in the bag · 6 landed", tiles, "+ 3 more in the app"))
        BagImageRenderer.writePng(picture, File(out, "bag-picture.png"))
        assertEquals(1080, picture.width)
        assertTrue(nonBlank(picture))
    }

    @Test
    fun `the paper bag pages`() {
        val families = listOf("Ollie", "Flip", "Grind", "Slide", "Manual", "Freestyle", "Spin", "Transition", "Slappy").mapIndexed { f, name ->
            PaperFamily(name, (1..19).map { PaperRow(if (it == 3) "Switch Backside Kickflip to fakie over the long gap" else "$name trick $it", it % 9 + 1, (it + f) % 6) })
        }
        val layout = PaperBagLayoutMaths.layout(
            families, 3, "Sam's Skate bag", "Printed 4 October 2026 · 4 in the bag · 6 landed",
            "Landed", "In the bag", "continued", PaperBagPdfWriter.measure,
        )
        layout.pages.forEach { page ->
            val bitmap = Bitmap.createBitmap((PaperBagLayoutMaths.PAGE_WIDTH * 2).toInt(), (PaperBagLayoutMaths.PAGE_HEIGHT * 2).toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE) // paper
            canvas.scale(2f, 2f)
            PaperBagPdfWriter.drawPage(canvas, layout, page, "Skative", "Page ${page.index + 1} of ${layout.pages.size}")
            PaperBagPdfWriter.drawPage(Canvas(Bitmap.createBitmap(420, 595, Bitmap.Config.ARGB_8888)), layout, page, "Skative", "x")
            BagImageRenderer.writePng(bitmap, File(out, "paper-bag-page-${page.index + 1}.png"))
            assertTrue(nonBlank(bitmap))
        }
    }

    @Test
    fun `title cards`() {
        val portrait = TitleCardRenderer.render(540, 960, "Switch Backside Kickflip to fakie", "Ledge · 4 Oct")
        val landscape = TitleCardRenderer.render(960, 540, "Kickflip", null)
        BagImageRenderer.writePng(portrait, File(out, "title-card-portrait.png"))
        BagImageRenderer.writePng(landscape, File(out, "title-card-landscape.png"))
        assertTrue(nonBlank(portrait) && nonBlank(landscape))
    }

    @Test
    fun `a lone tile`() {
        val bitmap = Bitmap.createBitmap(340, 460, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        val file = File(out, "stickers/solo.jpg").also { it.parentFile.mkdirs() }
        sticker(3, file)
        val sticker = BagImageRenderer.decodeSticker(file.absolutePath)
        StickerTileRenderer.draw(canvas, RectF(14f, 14f, 326f, 14f + ShareLayout.tileHeight(312f)), sticker, "Kickflip", "Ledge", TileBadge(TileBadge.Kind.IN_THE_BAG, "In the bag"))
        BagImageRenderer.writePng(bitmap, File(out, "tile.png"))
        assertTrue(sticker != null && sticker.width in 300..600)
    }
}
