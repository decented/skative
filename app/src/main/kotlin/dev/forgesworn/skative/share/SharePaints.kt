package dev.forgesworn.skative.share

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.graphics.toArgb
import dev.forgesworn.skative.ui.theme.Accent
import dev.forgesworn.skative.ui.theme.Bone
import dev.forgesworn.skative.ui.theme.BoneMuted
import dev.forgesworn.skative.ui.theme.Ink
import dev.forgesworn.skative.ui.theme.InkElevated
import dev.forgesworn.skative.ui.theme.Slate

/**
 * The one set of colours and type for everything Skative draws to share (§25b, §25f, §37a).
 * The brand palette from `ui/theme/Color.kt`, and nothing else; the system's own sans-serif
 * (the app has no custom font), medium for titles.
 */
internal object ShareColours {
    val ink = Ink.toArgb()
    val bone = Bone.toArgb()
    val boneMuted = BoneMuted.toArgb()
    val slate = Slate.toArgb()
    val accent = Accent.toArgb()
    val inkElevated = InkElevated.toArgb()
}

internal object ShareTypefaces {
    val title: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val bold: Typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    val body: Typeface = Typeface.DEFAULT
}

internal fun textPaint(colour: Int, typeface: Typeface, align: Paint.Align = Paint.Align.LEFT): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = colour
        this.typeface = typeface
        this.textAlign = align
    }

internal fun fillPaint(colour: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    this.color = colour
}

internal fun strokePaint(colour: Int, width: Float): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    this.color = colour
    strokeWidth = width
}

/** A [TextMeasure] backed by a real Paint in [typeface]. */
internal fun paintMeasure(typeface: Typeface): TextMeasure {
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.typeface = typeface }
    // One Paint per measure, and its size is set then read: two renders measuring at once must not interleave.
    return { text, size ->
        synchronized(paint) {
            paint.textSize = size
            paint.measureText(text)
        }
    }
}
