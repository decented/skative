package dev.forgesworn.skative.share

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF

/**
 * The Bag's sticker card, drawn (§25b): an InkElevated tile, the sticker with rounded top
 * corners (a Slate block when there is no image), the trick name in Bone with its context
 * in BoneMuted, and a pill badge top-right.
 *
 * Plain `android.graphics`, so one drawing path serves the PNG, the title cards and, in
 * later phases, anything else that wants a tile. The layout is [ShareLayout.tile].
 */
object StickerTileRenderer {

    private val measure = paintMeasure(ShareTypefaces.title)

    /** Draws a tile filling [rect] on [canvas]. [rect]'s height should be [ShareLayout.tileHeight] of its width. */
    fun draw(canvas: Canvas, rect: RectF, sticker: Bitmap?, title: String, subtitle: String?, badge: TileBadge?) {
        val layout = ShareLayout.tile(
            ShareRect(rect.left, rect.top, rect.right, rect.bottom),
            title, subtitle, badge?.label, measure,
        )
        val s = rect.width() / 312f

        canvas.drawRoundRect(rect, layout.outerCorner, layout.outerCorner, fillPaint(ShareColours.inkElevated))

        val image = RectF(layout.image.left, layout.image.top, layout.image.right, layout.image.bottom)
        val saved = canvas.save()
        canvas.clipPath(topRounded(image, layout.cornerRadius))
        if (sticker != null) {
            canvas.drawBitmap(sticker, centreSquare(sticker), image, null)
        } else {
            canvas.drawRect(image, fillPaint(ShareColours.slate))
        }
        canvas.restoreToCount(saved)

        canvas.drawText(
            layout.title.text, layout.title.x, layout.title.baseline,
            textPaint(ShareColours.bone, ShareTypefaces.title).apply { textSize = layout.title.sizePx },
        )
        layout.subtitle?.let {
            canvas.drawText(
                it.text, it.x, it.baseline,
                textPaint(ShareColours.boneMuted, ShareTypefaces.body).apply { textSize = it.sizePx },
            )
        }

        if (badge != null && layout.badge != null) {
            val pill = layout.badge.pill.let { RectF(it.left, it.top, it.right, it.bottom) }
            val textColour: Int
            when (badge.kind) {
                TileBadge.Kind.IN_THE_BAG -> {
                    canvas.drawRoundRect(pill, layout.badge.cornerRadius, layout.badge.cornerRadius, fillPaint(ShareColours.accent))
                    textColour = ShareColours.ink
                }
                TileBadge.Kind.LANDED -> {
                    canvas.drawRoundRect(pill, layout.badge.cornerRadius, layout.badge.cornerRadius, fillPaint(ShareColours.slate))
                    canvas.drawRoundRect(pill, layout.badge.cornerRadius, layout.badge.cornerRadius, strokePaint(ShareColours.bone, 2f * s))
                    textColour = ShareColours.bone
                }
            }
            canvas.drawText(
                layout.badge.label, layout.badge.textX, layout.badge.textBaseline,
                textPaint(textColour, ShareTypefaces.title).apply { textSize = layout.badge.textSize },
            )
        }
    }

    private fun topRounded(rect: RectF, radius: Float): Path = Path().apply {
        val radii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        addRoundRect(rect, radii, Path.Direction.CW)
    }

    /** The largest centred square of [bitmap], so a sticker that is not square is cropped, not squashed. */
    private fun centreSquare(bitmap: Bitmap): Rect {
        val side = minOf(bitmap.width, bitmap.height)
        val left = (bitmap.width - side) / 2
        val top = (bitmap.height - side) / 2
        return Rect(left, top, left + side, top + side)
    }
}
