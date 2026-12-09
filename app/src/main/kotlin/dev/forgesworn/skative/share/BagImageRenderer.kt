package dev.forgesworn.skative.share

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.RectF
import java.io.File

/** One tile of the bag picture: where its sticker is, and the words under it. */
data class BagImageTile(val stickerPath: String, val title: String, val subtitle: String?, val badge: TileBadge)

/** Everything the bag picture says (§25b); the caller has already chosen and counted the tiles. */
data class BagImageContent(
    val title: String,
    val subtitle: String,
    val tiles: List<BagImageTile>,
    /** "+ 6 more in the app" when tiles were left out, else null. */
    val moreLine: String?,
)

/**
 * The bag as a picture (§25b): 1080 px wide, as tall as it needs, Ink background, a header and
 * three columns of [StickerTileRenderer] tiles. No logo or wordmark.
 *
 * Decoding and drawing both cost real time: call [render] off the main thread.
 */
object BagImageRenderer {

    /** Stickers are stored at 600 px and drawn at about 312, so 300 is as small as is worth decoding. */
    const val STICKER_DECODE_PX = 300

    private val titleMeasure = paintMeasure(ShareTypefaces.title)

    fun render(content: BagImageContent, decode: (String) -> Bitmap? = ::decodeSticker): Bitmap {
        val layout = ShareLayout.bagImage(content.title, content.subtitle, content.tiles.size, content.moreLine, titleMeasure)
        val bitmap = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(ShareColours.ink)

        canvas.drawText(
            layout.title.text, layout.title.x, layout.title.baseline,
            textPaint(ShareColours.bone, ShareTypefaces.title).apply { textSize = layout.title.sizePx },
        )
        canvas.drawText(
            layout.subtitle.text, layout.subtitle.x, layout.subtitle.baseline,
            textPaint(ShareColours.boneMuted, ShareTypefaces.body).apply { textSize = layout.subtitle.sizePx },
        )
        content.tiles.forEachIndexed { index, tile ->
            val rect = layout.tiles[index].let { RectF(it.left, it.top, it.right, it.bottom) }
            val sticker = decode(tile.stickerPath)
            try {
                StickerTileRenderer.draw(canvas, rect, sticker, tile.title, tile.subtitle, tile.badge)
            } finally {
                sticker?.recycle()
            }
        }
        layout.overflow?.let {
            canvas.drawText(
                it.text, it.x, it.baseline,
                textPaint(ShareColours.boneMuted, ShareTypefaces.body).apply { textSize = it.sizePx },
            )
        }
        return bitmap
    }

    /** Writes [bitmap] to [file] as a PNG. */
    fun writePng(bitmap: Bitmap, file: File) {
        file.outputStream().use { out -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG encode failed" } }
    }

    /** A sticker file decoded at about [STICKER_DECODE_PX], or null if it is missing or unreadable. */
    fun decodeSticker(path: String): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ShareText.sampleSize(bounds.outWidth, bounds.outHeight, STICKER_DECODE_PX)
        }
        return BitmapFactory.decodeFile(path, options)
    }
}
