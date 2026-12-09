package dev.forgesworn.skative.ui.import

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.media.MediaGeometry

/**
 * A video preview box that is shaped by the video rather than fixed: tall for
 * a portrait clip, short for a landscape one, capped so whatever sits below it
 * -- the pick step's fields, the trim step's slider and filmstrip -- stays
 * reachable.
 *
 * Pulled out of the trim step, which measured its own box this way already:
 * a naive `fillMaxSize` on a view the rotate button turns is either a sliver
 * of a portrait clip or a shrunk-down third of a landscape one. The pick step
 * had never measured at all -- its candidate preview was a full-width,
 * fixed-height box regardless of shape -- which is the "portrait video shown
 * as a sliver" field report this composable fixes.
 *
 * [rotatedSize] is the video's width and height *as it will be shown*: the
 * file's own dimensions with its rotation metadata already applied
 * ([MediaGeometry.orientedSize]), and, for the trim step, the rider's own
 * quarter turn on top of that. Null while the shape is not known yet, which
 * gets the box [maxHeight] outright so it does not resize out from under the
 * player the moment metadata arrives.
 *
 * [content] is handed the width and height the video should be drawn at to
 * fit the box preserving its aspect -- not a ready-made `Modifier`, because
 * the trim step's rotate button turns the *drawn* picture with `graphicsLayer`
 * without turning what was laid out, so a quarter turn needs those two
 * swapped before the caller applies its own `requiredWidth`/`requiredHeight`.
 * The pick step, which never rotates, uses them as they come.
 *
 * [shrinkToFit] is the two callers' one real disagreement. The pick step
 * wants the box itself to be the video's shape -- that is the whole point of
 * this file, the "tall for portrait, short for landscape" the field report
 * asked for -- so it passes `true` and the box height is
 * [MediaGeometry.boxHeightForAspect], capped at [maxHeight]. The trim step
 * sits above a slider and a filmstrip that are laid out to a fixed row height
 * below it; those must not move when the rider switches to a wide clip, so it
 * passes `false` and the box is [maxHeight] outright, exactly as it was
 * before this composable existed -- the video is still fitted and centred
 * inside it, just never asked to shrink the box around itself.
 */
@Composable
internal fun MeasuredVideoBox(
    rotatedSize: Pair<Int, Int>?,
    maxHeight: Dp,
    shrinkToFit: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.(width: Dp, height: Dp) -> Unit,
) {
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val boxHeight = if (shrinkToFit) {
            rotatedSize?.let { (width, height) ->
                MediaGeometry.boxHeightForAspect(width, height, maxWidth.value, maxHeight.value).dp
            } ?: maxHeight
        } else {
            maxHeight
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(boxHeight)
                .background(MaterialTheme.colorScheme.scrim),
            contentAlignment = Alignment.Center,
        ) {
            if (rotatedSize == null) {
                content(maxWidth, maxHeight)
            } else {
                val (videoWidth, videoHeight) = rotatedSize
                val aspect = videoWidth.toFloat() / videoHeight.toFloat()
                val shownWidth = minOf(maxWidth, maxHeight * aspect)
                val shownHeight = shownWidth / aspect
                content(shownWidth, shownHeight)
            }
        }
    }
}

/**
 * The size [MeasuredVideoBox] worked out for its content, applied plainly.
 *
 * `required*`, not `width`/`height`: the ordinary size modifiers are clamped
 * by the parent's constraints, which is exactly what shrank the pick step's
 * portrait preview before this file existed. A caller that does not rotate
 * its content -- the pick step, unlike the trim step -- has nothing more to
 * decide and can use this as-is.
 */
internal fun Modifier.fitVideoBox(width: Dp, height: Dp): Modifier =
    this.requiredWidth(width).requiredHeight(height)
