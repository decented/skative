@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.import

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * The trim step's range bar, with the playhead drawn **on the track itself**.
 *
 * The owner's first observation in §25l: there was a playhead, but it was on
 * the filmstrip above, not on the bar the rider is actually holding, so the
 * two never read as one control. This draws the same position -- a fraction of
 * [TrimWindow] -- inside the slider's own track slot.
 *
 * The track slot is the right place rather than an overlay guessed at from
 * outside: Material lays the slot out over exactly the span the thumb centres
 * travel (inset by half a thumb at each end), so a fraction of the slot's
 * width is a fraction of the value range, to the pixel, without this file
 * knowing what a thumb is or how wide it is.
 */
@Composable
internal fun TrimTrack(
    range: ClosedFloatingPointRange<Float>,
    valueRange: ClosedFloatingPointRange<Float>,
    playheadFraction: Float,
    onValueChange: (ClosedFloatingPointRange<Float>) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    RangeSlider(
        value = range,
        onValueChange = onValueChange,
        valueRange = valueRange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        track = { sliderState ->
            Box(Modifier.fillMaxWidth()) {
                SliderDefaults.Track(rangeSliderState = sliderState, modifier = Modifier.fillMaxWidth())
                // matchParentSize, so the marker is measured against the track
                // that has just been laid out rather than against whatever
                // constraints came in -- the track is the thing it has to line
                // up with.
                BoxWithConstraints(Modifier.matchParentSize()) {
                    val across = if (playheadFraction.isFinite()) playheadFraction.coerceIn(0f, 1f) else 0f
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .offset(x = maxWidth * across - PLAYHEAD_WIDTH / 2)
                            .width(PLAYHEAD_WIDTH)
                            // required, and taller than the track: a marker
                            // that crosses the bar and pokes out either side
                            // is readable over the active half and the
                            // inactive half both, which no single fill of the
                            // track's own height is.
                            .requiredHeight(PLAYHEAD_HEIGHT)
                            .background(
                                MaterialTheme.colorScheme.onSurface,
                                RoundedCornerShape(PLAYHEAD_WIDTH / 2),
                            ),
                    )
                }
            }
        },
    )
}

/**
 * The timeline's own gestures, for the filmstrip: pinch to zoom the window,
 * one finger to pan it when zoomed in, one finger to scrub when it is not.
 *
 * Written out rather than assembled from `detectTransformGestures` and
 * `detectHorizontalDragGestures` for two reasons. The stock transform detector
 * has no "the fingers have gone" callback, and this timeline needs one: that
 * is when the filmstrip is re-extracted for the window and when the scrub
 * settles on an exact frame. And the two stock detectors on one node would
 * both claim the first finger of a pinch, so a pinch would arrive as a scrub.
 * Past that, the slop and centroid handling here is the platform's own.
 *
 * [zoomed] is read per event rather than captured, so a pinch that zooms in
 * and a drag that then pans can be the same gesture. Fractions, not pixels,
 * cross this boundary in both directions: the node's width is the only thing
 * here that knows about pixels.
 */
internal fun Modifier.timelineGestures(
    key: Any?,
    zoomed: () -> Boolean,
    onZoom: (focusFraction: Float, factor: Float) -> Unit,
    onPan: (deltaFraction: Float) -> Unit,
    onScrub: (fraction: Float) -> Unit,
    onSettled: () -> Unit,
): Modifier = this.pointerInput(key) {
    awaitEachGesture {
        val width = size.width.toFloat().coerceAtLeast(1f)
        val slop = viewConfiguration.touchSlop
        var zoomSoFar = 1f
        var panSoFar = Offset.Zero
        var pastSlop = false
        var moved = false

        awaitFirstDown(requireUnconsumed = false)
        var event: PointerEvent
        do {
            event = awaitPointerEvent()
            // Somebody else -- a parent's scroll, most likely -- has taken
            // this gesture; leave the frames where they are.
            if (event.changes.any { it.isConsumed }) break

            val zoomChange = event.calculateZoom()
            val panChange = event.calculatePan()

            if (!pastSlop) {
                zoomSoFar *= zoomChange
                panSoFar += panChange
                val centroidSize = event.calculateCentroidSize(useCurrent = false)
                val zoomMotion = abs(1 - zoomSoFar) * centroidSize
                if (event.changes.count { it.pressed } > 1) {
                    if (zoomMotion > slop || panSoFar.getDistance() > slop) pastSlop = true
                } else if (abs(panSoFar.x) > slop) {
                    // One finger is ours once it has travelled a slop
                    // *sideways* -- the axis the old horizontal drag detector
                    // watched, and the one this bar is.
                    pastSlop = true
                } else if (abs(panSoFar.y) > slop) {
                    // A slop down the screen with no sideways travel to show
                    // for it belongs to the stepper's vertical scroll; give it
                    // up unconsumed. Tested on the axes, not on the diagonal:
                    // a near-diagonal start crosses neither threshold at
                    // first, so it is left undecided rather than killed, and
                    // whichever way it commits gets it.
                    break
                }
            }

            if (pastSlop) {
                moved = true
                val pointers = event.changes.count { it.pressed }
                if (pointers > 1) {
                    // Two fingers: the pinch, about where they are pinching,
                    // and whatever sideways travel the pair also made.
                    if (zoomChange != 1f) {
                        onZoom(event.calculateCentroid(useCurrent = false).x / width, zoomChange)
                    }
                    if (panChange.x != 0f) onPan(-panChange.x / width)
                } else if (zoomed()) {
                    if (panChange.x != 0f) onPan(-panChange.x / width)
                } else {
                    onScrub(event.calculateCentroid(useCurrent = true).x / width)
                }
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })

        // A gesture that never passed the slop was a tap, and the tap detector
        // beside this one is the one that wants it. One that was cancelled
        // still settles: a scrub left mid-gesture would otherwise leave the
        // player paused in scrubbing mode with nobody to take it out.
        if (moved) onSettled()
    }
}

/**
 * Pinch-to-zoom on the trim bar itself -- the `RangeSlider` with the two
 * handles, which is where the rider's fingers are (§43).
 *
 * [timelineGestures] cannot simply be put on the slider as well: Material's
 * own press-and-drag detector is on the same node and claims the first finger
 * the moment it lands, so a pinch arrived as a handle drag and the second
 * finger went nowhere. That is the whole of the §43 bug -- the zoom maths was
 * never reached from the bar. So this listens on the *Initial* pass, which
 * runs before the slider's own, leaves one finger entirely alone (a handle
 * drag is exactly as it was), and takes the gesture only once a second
 * finger is down: from then on every change is consumed before the slider
 * sees it, which ends the slider's drag.
 *
 * Ending it has one side effect that has to be undone. A slider that has not
 * yet seen its finger travel a slop treats the cancellation as a tap and jumps
 * the nearest handle to where the first finger landed -- so a pinch would
 * quietly move the cut. [onHold] fires on the frame the second finger lands,
 * *before* the slider has jumped, for the caller to note the cut; [onRelease]
 * fires on the next frame, after it has, for the caller to put the cut back.
 * A handle the rider had already been dragging before the second finger came
 * down keeps where it got to: that was a drag, not a tap.
 */
internal fun Modifier.trimBarPinch(
    key: Any?,
    onHold: () -> Unit,
    onRelease: () -> Unit,
    onZoom: (focusFraction: Float, factor: Float) -> Unit,
    onPan: (deltaFraction: Float) -> Unit,
    onSettled: () -> Unit,
): Modifier = this.pointerInput(key) {
    awaitEachGesture {
        val width = size.width.toFloat().coerceAtLeast(1f)
        val claim = PinchClaim()
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var event: PointerEvent
        do {
            event = awaitPointerEvent(PointerEventPass.Initial)
            when (claim.next(event.changes.count { it.pressed })) {
                PinchClaim.Step.PASS -> Unit
                PinchClaim.Step.HOLD -> onHold()
                PinchClaim.Step.RELEASE, PinchClaim.Step.PINCH -> {
                    if (claim.step == PinchClaim.Step.RELEASE) onRelease()
                    // Only with two fingers still down: a pinch that has lost
                    // a finger stays ours until the last one lifts (handing a
                    // lone finger back to the slider mid-gesture would drag a
                    // handle), but one finger has no zoom to give.
                    if (event.changes.count { it.pressed } > 1) {
                        val zoomChange = event.calculateZoom()
                        if (zoomChange != 1f) {
                            onZoom(event.calculateCentroid(useCurrent = false).x / width, zoomChange)
                        }
                        val panChange = event.calculatePan()
                        if (panChange.x != 0f) onPan(-panChange.x / width)
                    }
                }
            }
            if (claim.claimed) event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
        if (claim.claimed) onSettled()
    }
}

/**
 * The decision behind [trimBarPinch], one pointer event at a time, kept apart
 * from the pointer plumbing so it can be tested without a screen.
 *
 * One finger is never claimed; the first frame with two is [Step.HOLD]; the
 * frame after that is [Step.RELEASE]; every frame after is [Step.PINCH], until
 * the gesture ends -- including frames where one of the two has lifted.
 */
internal class PinchClaim {
    enum class Step { PASS, HOLD, RELEASE, PINCH }

    var claimed = false
        private set

    /** The step [next] last returned. */
    var step = Step.PASS
        private set

    fun next(pressedPointers: Int): Step {
        step = when {
            !claimed && pressedPointers > 1 -> {
                claimed = true
                Step.HOLD
            }
            !claimed -> Step.PASS
            step == Step.HOLD -> Step.RELEASE
            else -> Step.PINCH
        }
        return step
    }
}

/**
 * How far in from each edge Material's slider track -- and so the playhead
 * drawn on it -- begins: half of Material 3's 4dp handle (Material 1.3+), which is the inset
 * the slider gives its track slot so the thumbs have somewhere to sit at the
 * extremes.
 *
 * Exported because the filmstrip above the bar spans the full width and has to
 * inset its own playhead by the same amount, or the two markers are the same
 * fraction of two different widths.
 */
internal val TRIM_TRACK_INSET = 2.dp

private val PLAYHEAD_WIDTH = 2.dp

/** Taller than Material's 16dp track, so the marker crosses it rather than hiding in it. */
private val PLAYHEAD_HEIGHT = 26.dp
