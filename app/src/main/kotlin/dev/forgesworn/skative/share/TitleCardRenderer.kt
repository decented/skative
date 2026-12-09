package dev.forgesworn.skative.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF

/**
 * A title card (§37a): the trick's label centred on Ink in the sticker's type, under a short
 * Accent rule. The part editor (phase 1, step 3) draws one per clip at the export's output size
 * and hands it to Transformer as a 0.5 s image item.
 *
 * Built on the same Paint code and colours as [StickerTileRenderer]. Call it off the main thread.
 */
object TitleCardRenderer {

    private val measure = paintMeasure(ShareTypefaces.title)

    fun render(widthPx: Int, heightPx: Int, title: String, subtitle: String?): Bitmap {
        val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap), widthPx, heightPx, title, subtitle)
        return bitmap
    }

    /** The same card onto any [canvas] whose origin is the card's top-left. */
    fun draw(canvas: Canvas, widthPx: Int, heightPx: Int, title: String, subtitle: String?) {
        val layout = ShareLayout.titleCard(widthPx, heightPx, title, subtitle, measure)
        canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), fillPaint(ShareColours.ink))
        canvas.drawRect(RectF(layout.rule.left, layout.rule.top, layout.rule.right, layout.rule.bottom), fillPaint(ShareColours.accent))
        val titleSize = layout.lines.firstOrNull()?.sizePx
        layout.lines.forEach { line ->
            val isTitle = line.sizePx == titleSize
            val paint = textPaint(
                if (isTitle) ShareColours.bone else ShareColours.boneMuted,
                if (isTitle) ShareTypefaces.title else ShareTypefaces.body,
                Paint.Align.CENTER,
            ).apply { textSize = line.sizePx }
            canvas.drawText(line.text, line.x, line.baseline, paint)
        }
    }
}
