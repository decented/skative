package dev.forgesworn.skative.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import dev.forgesworn.skative.media.TextStyle
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** A text overlay laid out: its lines, their size, and the bitmap they need. */
data class OverlayTextLayout(val lines: List<String>, val sizePx: Float, val padPx: Float, val width: Int, val height: Int)

/** The part editor's overlay maths (§37a.2, §37a.3), pure so it can be tested. */
object PartTextLayout {

    /**
     * A text overlay for a frame [frameWidth] by [frameHeight]: up to two lines across at most
     * 84% of the frame, at 6% of its short side (down to 70% of that before cutting), padded for
     * the sticker's label.
     */
    fun text(text: String, frameWidth: Int, frameHeight: Int, measure: TextMeasure): OverlayTextLayout {
        val short = min(frameWidth, frameHeight).toFloat()
        val start = short * 0.06f
        val maxWidth = frameWidth * 0.84f
        var size = start
        var lines = ShareText.wrap(text, maxWidth, size, 2, measure)
        while (size > start * 0.7f && lines.isNotEmpty() && lines.last().endsWith(ShareText.ELLIPSIS)) {
            size *= 0.92f
            lines = ShareText.wrap(text, maxWidth, size, 2, measure)
        }
        val pad = size * 0.45f
        val widest = lines.maxOfOrNull { measure(it, size) } ?: 0f
        return OverlayTextLayout(
            lines = lines,
            sizePx = size,
            padPx = pad,
            width = even(ceil(widest + pad * 2).toInt()),
            height = even(ceil(lines.size * size * 1.2f + pad * 2).toInt()),
        )
    }

    /** The camcorder date at 4.5% of the frame's short side, with room for its glow. */
    fun dateStamp(stamp: String, frameWidth: Int, frameHeight: Int, measure: TextMeasure): OverlayTextLayout {
        val size = min(frameWidth, frameHeight) * 0.045f
        val pad = size * 0.3f
        return OverlayTextLayout(
            lines = listOf(stamp),
            sizePx = size,
            padPx = pad,
            width = even(ceil(measure(stamp, size) + pad * 2).toInt()),
            height = even(ceil(size * 1.2f + pad * 2).toInt()),
        )
    }

    private fun even(value: Int): Int = max(2, if (value % 2 == 0) value else value + 1)
}

/**
 * Draws the part editor's overlays (§37a.2, §37a.3) as tight bitmaps, at the scale of the frame
 * they go on: Media3 keeps an overlay's pixel size. Built on the same Paint code and colours as
 * [TitleCardRenderer]. Call it off the main thread.
 */
object PartTextRenderer {

    private val titleMeasure = paintMeasure(ShareTypefaces.title)
    private val stampTypeface: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val stampMeasure = paintMeasure(stampTypeface)

    /** The camcorder's orange-white, and the orange it glows. */
    private val stampFill = Color.rgb(0xFF, 0xEC, 0xCF)
    private val stampGlow = Color.rgb(0xFF, 0x8A, 0x1E)

    fun text(text: String, style: TextStyle, frameWidth: Int, frameHeight: Int): Bitmap {
        val layout = PartTextLayout.text(text, frameWidth, frameHeight, titleMeasure)
        val bitmap = createBitmap(layout.width, layout.height)
        val canvas = Canvas(bitmap)
        val paint = textPaint(ShareColours.bone, ShareTypefaces.title, Paint.Align.CENTER).apply { textSize = layout.sizePx }
        when (style) {
            TextStyle.STICKER -> {
                val radius = layout.sizePx * 0.35f
                canvas.drawRoundRect(0f, 0f, layout.width.toFloat(), layout.height.toFloat(), radius, radius, fillPaint(ShareColours.bone))
                paint.color = ShareColours.ink
            }
            TextStyle.PLAIN -> paint.setShadowLayer(layout.sizePx * 0.12f, 0f, layout.sizePx * 0.06f, Color.argb(200, 0, 0, 0))
        }
        layout.lines.forEachIndexed { index, line ->
            val baseline = layout.padPx + layout.sizePx * (index * 1.2f + 0.95f)
            canvas.drawText(line, layout.width / 2f, baseline, paint)
        }
        return bitmap
    }

    fun dateStamp(stamp: String, frameWidth: Int, frameHeight: Int): Bitmap {
        val layout = PartTextLayout.dateStamp(stamp, frameWidth, frameHeight, stampMeasure)
        val bitmap = createBitmap(layout.width, layout.height)
        val paint = textPaint(stampFill, stampTypeface).apply {
            textSize = layout.sizePx
            setShadowLayer(layout.sizePx * 0.18f, 0f, 0f, stampGlow)
        }
        Canvas(bitmap).drawText(stamp, layout.padPx, layout.padPx + layout.sizePx * 0.95f, paint)
        return bitmap
    }
}
