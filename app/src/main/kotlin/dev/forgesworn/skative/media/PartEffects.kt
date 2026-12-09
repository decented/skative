package dev.forgesworn.skative.media

import android.graphics.Bitmap
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.StaticOverlaySettings
import kotlin.math.abs

/**
 * An item's own clock, from the presentation times Media3 hands its effects.
 *
 * Media3 1.8.0 registers each item of a sequence with the item's offset in the sequence
 * (`VideoGraphInput.onMediaItemChanged` passes `mediaItemOffsetUs` to `registerInputStream`), so
 * an item's effects see the part's timeline, and [itemStartUs] is subtracted. The first frame
 * is checked against that once: if it is nowhere near [itemStartUs] but near zero, the times are
 * the item's own; anything else is taken as the item's start. Either way the ramps and overlays
 * land on the item, not a frame off a guess.
 */
internal class ItemClock(private val itemStartUs: Long, private val label: String) {
    private var baseUs: Long? = null

    fun localMs(presentationTimeUs: Long): Double {
        val base = baseUs ?: baseFor(presentationTimeUs, itemStartUs).also {
            baseUs = it
            // Once per effect per item: what the timing rests on, for a device log.
            Log.d(TAG, "$label: first frame at ${presentationTimeUs}us, item starts at ${itemStartUs}us, base ${it}us")
        }
        return (presentationTimeUs - base) / 1_000.0
    }

    companion object {
        private const val TAG = "PartExport"

        /** How far a first frame may sit from where it was expected. */
        private const val TOLERANCE_US = 100_000L

        internal fun baseFor(firstUs: Long, itemStartUs: Long): Long = when {
            abs(firstUs - itemStartUs) <= TOLERANCE_US -> itemStartUs
            firstUs in 0L..TOLERANCE_US -> 0L
            else -> firstUs
        }
    }
}

/**
 * The dip to black (§37a.2): the picture scaled down to nothing over the item's first [inMs]
 * and last [outMs] ([PartPlan.rampLevel]), keyed on presentation time. One matrix, no second
 * sequence.
 */
@OptIn(UnstableApi::class)
internal class DipFade(
    private val durationMs: Long,
    private val inMs: Long,
    private val outMs: Long,
    private val clock: ItemClock,
) : RgbMatrix {
    private val matrix = FloatArray(16)

    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        val level = PartPlan.rampLevel(clock.localMs(presentationTimeUs), durationMs, inMs, outMs)
        matrix.fill(0f)
        matrix[0] = level
        matrix[5] = level
        matrix[10] = level
        matrix[15] = 1f
        return matrix
    }
}

/**
 * A clip's sound through a transition: [gain] throughout, ramped in over the first [inMs] and
 * out over the last [outMs] of its [durationMs], so it fades with the picture. Sample positions
 * count from the item's first sample (each item has its own processor).
 */
@OptIn(UnstableApi::class)
internal class FadeGain(
    private val gain: Float,
    private val durationMs: Long,
    private val inMs: Long,
    private val outMs: Long,
) : GainProcessor.GainProvider {

    override fun getGainFactorAtSamplePosition(samplePosition: Long, sampleRate: Int): Float =
        gain * PartPlan.rampLevel(samplePosition * 1_000.0 / sampleRate, durationMs, inMs, outMs)

    /**
     * Media3's contract: wherever [getGainFactorAtSamplePosition] is exactly 1 this must give the
     * end of that run (exclusive), and [C.TIME_UNSET] only where it is not 1.
     */
    override fun isUnityUntil(samplePosition: Long, sampleRate: Int): Long {
        if (getGainFactorAtSamplePosition(samplePosition, sampleRate) != 1f) return C.TIME_UNSET
        if (outMs <= 0) return C.TIME_END_OF_SOURCE
        // Unity runs while (duration - t) / out >= 1, that is to the last sample at or before the fade-out.
        val lastUnity = (durationMs - outMs) * sampleRate / 1_000L
        return maxOf(lastUnity + 1, samplePosition + 1)
    }
}

/**
 * Where an overlay sits in the frame, as Media3's anchors: the point on the frame
 * (`backgroundFrameAnchor`, -1 to 1 each way, y up) and the point on the overlay pinned to it.
 */
internal data class OverlayAnchor(val frameX: Float, val frameY: Float, val overlayX: Float, val overlayY: Float)

internal object OverlayAnchors {
    /**
     * Text: centred across, near the top, in the middle, or near the bottom. With ANALOG's date
     * stamp in the part ([clearOfStamp]) bottom text sits higher, so the two never overlap; it
     * sits there on every item, cards too, so it does not jump between them.
     */
    fun forText(position: TextPosition, clearOfStamp: Boolean = false): OverlayAnchor = when (position) {
        TextPosition.TOP -> OverlayAnchor(0f, 0.86f, 0f, 1f)
        TextPosition.MIDDLE -> OverlayAnchor(0f, 0f, 0f, 0f)
        TextPosition.BOTTOM -> OverlayAnchor(0f, if (clearOfStamp) -0.68f else -0.86f, 0f, -1f)
    }

    /** The camcorder date: tucked into the bottom-right corner. */
    val dateStamp = OverlayAnchor(0.9f, -0.9f, 1f, -1f)

    @OptIn(UnstableApi::class)
    fun settings(anchor: OverlayAnchor, alpha: Float = 1f): StaticOverlaySettings = StaticOverlaySettings.Builder()
        .setBackgroundFrameAnchor(anchor.frameX, anchor.frameY)
        .setOverlayFrameAnchor(anchor.overlayX, anchor.overlayY)
        .setAlphaScale(alpha)
        .build()
}

/**
 * A text overlay on one item, shown only through [windowsMs] of the item's own time: the
 * overlay's settings carry alpha 0 outside them. Media3 1.8.0 asks a [BitmapOverlay] for its
 * settings every frame (`TextureOverlay.getOverlaySettings(presentationTimeUs)`), which is the
 * time gate; no split of the clip is needed. Overlays keep their pixel size
 * (`OverlayMatrixProvider` scales by overlay over frame), so [bitmap] is drawn at the frame's
 * own scale.
 */
@OptIn(UnstableApi::class)
internal class TimedBitmapOverlay(
    private val bitmap: Bitmap,
    private val windowsMs: List<Pair<Long, Long>>,
    anchor: OverlayAnchor,
    private val clock: ItemClock,
) : BitmapOverlay() {
    private val shown = OverlayAnchors.settings(anchor, 1f)
    private val hidden = OverlayAnchors.settings(anchor, 0f)

    override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val atMs = clock.localMs(presentationTimeUs)
        return if (windowsMs.any { (from, to) -> atMs >= from && atMs < to }) shown else hidden
    }
}

/**
 * The compositor's instructions for a part on two sequences (a crossfade): the output frame,
 * and each sequence's opacity at each frame from [PartPlan.sequenceAlpha]. Media3 1.8.0 asks
 * per input frame, with the frame's time on the part's timeline.
 */
@OptIn(UnstableApi::class)
internal class PartCompositorSettings(private val plan: PartPlan) : VideoCompositorSettings {
    private val levels = (0..ALPHA_STEPS).map { step ->
        StaticOverlaySettings.Builder().setAlphaScale(step.toFloat() / ALPHA_STEPS).build()
    }

    override fun getOutputSize(inputSizes: List<Size>): Size = Size(plan.outputWidth, plan.outputHeight)

    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
        val alpha = plan.sequenceAlpha(inputId, presentationTimeUs / 1_000.0)
        return levels[(alpha * ALPHA_STEPS).toInt().coerceIn(0, ALPHA_STEPS)]
    }

    private companion object {
        const val ALPHA_STEPS = 64
    }
}
