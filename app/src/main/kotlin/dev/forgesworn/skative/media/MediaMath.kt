package dev.forgesworn.skative.media

import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reads the capture time out of `METADATA_KEY_DATE`, which
 * MediaMetadataRetriever reports as `yyyyMMdd'T'HHmmss.SSS'Z'`. Cameras are
 * inconsistent about the milliseconds and the trailing Z, so both are optional
 * and a bare timestamp is read as UTC.
 */
object CaptureDateParser {

    private val FORMAT: DateTimeFormatter = DateTimeFormatterBuilder()
        .appendPattern("uuuuMMdd'T'HHmmss")
        .optionalStart()
        .appendFraction(ChronoField.MILLI_OF_SECOND, 1, 3, true)
        .optionalEnd()
        .optionalStart()
        .appendLiteral('Z')
        .optionalEnd()
        .toFormatter()
        .withResolverStyle(ResolverStyle.STRICT)

    fun parse(metadataDate: String?): Long? {
        val value = metadataDate?.trim().orEmpty()
        if (value.isEmpty()) return null
        return runCatching {
            LocalDateTime.parse(value, FORMAT).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()
    }

    /** The first candidate that is actually a timestamp. Zero and negatives mean "unknown". */
    fun firstUsable(candidates: List<Long?>): Long? = candidates.firstOrNull { it != null && it > 0L }
}

/** A pixel rectangle inside a decoded frame. */
data class CropRect(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * The sticker crop: a square, stored as fractions so it survives the frame
 * being re-decoded at another scale (decisions-v0.2 §2, item 6).
 */
object StickerCrop {

    const val MIN_SIZE = 0.1f
    const val DEFAULT_SIZE = 0.6f

    /** Where the crop square sits, in fractions of the frame's width and height. */
    data class Crop(val x: Float, val y: Float, val size: Float)

    /**
     * The square's side as a fraction of the frame's *width*. [cropSize] is
     * measured against the shorter side, so on a landscape frame the square is
     * narrower than [cropSize] of the width.
     */
    fun widthFraction(frameWidth: Int, frameHeight: Int, cropSize: Float): Float =
        sideFraction(frameWidth, frameHeight, cropSize, against = frameWidth)

    /** The square's side as a fraction of the frame's *height*. */
    fun heightFraction(frameWidth: Int, frameHeight: Int, cropSize: Float): Float =
        sideFraction(frameWidth, frameHeight, cropSize, against = frameHeight)

    private fun sideFraction(frameWidth: Int, frameHeight: Int, cropSize: Float, against: Int): Float {
        val size = cropSize.coerceIn(MIN_SIZE, 1f)
        if (frameWidth <= 0 || frameHeight <= 0 || against <= 0) return size
        val shorter = min(frameWidth, frameHeight).toFloat()
        return (size * shorter / against).coerceIn(0f, 1f)
    }

    /**
     * Where the square sits when nobody has moved it: the middle of the frame.
     *
     * A fixed 0.2/0.2 origin is only centred on a square frame. On a 16:9
     * landscape source the default 0.6 square is 0.34 of the width, so 0.2
     * left it a third of the way across and every untouched sticker -- every
     * one a train cuts -- was off to the left of the trick.
     */
    fun centred(frameWidth: Int, frameHeight: Int, cropSize: Float = DEFAULT_SIZE): Crop {
        val size = cropSize.coerceIn(MIN_SIZE, 1f)
        return Crop(
            x = ((1f - widthFraction(frameWidth, frameHeight, size)) / 2f).coerceAtLeast(0f),
            y = ((1f - heightFraction(frameWidth, frameHeight, size)) / 2f).coerceAtLeast(0f),
            size = size,
        )
    }

    /**
     * Keeps the crop inside the frame. The square's far edge has to be able to
     * reach the frame's far edge on both axes, which is a longer reach than
     * `1 - cropSize` on whichever axis is the longer one.
     */
    fun clamp(frameWidth: Int, frameHeight: Int, cropX: Float, cropY: Float, cropSize: Float): Crop {
        val size = cropSize.coerceIn(MIN_SIZE, 1f)
        return Crop(
            x = cropX.coerceIn(0f, (1f - widthFraction(frameWidth, frameHeight, size)).coerceAtLeast(0f)),
            y = cropY.coerceIn(0f, (1f - heightFraction(frameWidth, frameHeight, size)).coerceAtLeast(0f)),
            size = size,
        )
    }

    fun rectFor(
        frameWidth: Int,
        frameHeight: Int,
        cropX: Float,
        cropY: Float,
        cropSize: Float,
    ): CropRect {
        val shorterSide = min(frameWidth, frameHeight)
        val side = (cropSize.coerceIn(MIN_SIZE, 1f) * shorterSide).roundToInt().coerceIn(1, shorterSide)
        val left = (cropX * frameWidth).roundToInt().coerceIn(0, frameWidth - side)
        val top = (cropY * frameHeight).roundToInt().coerceIn(0, frameHeight - side)
        return CropRect(left = left, top = top, width = side, height = side)
    }
}

/**
 * The quarter turn the rider asked for, on top of whatever the file claims.
 *
 * A phone that starts recording pointed at the ground has no gravity to read,
 * so it guesses, and it writes that guess into the file as rotation metadata
 * that every player -- this one included -- then honours faithfully. The
 * footage is fine; the label on it is wrong, and no amount of reading the
 * label harder will fix it. So the rider gets a button, and what they choose
 * is stored on the clip so a re-cut and a re-stickered frame agree with the
 * file that was written.
 *
 * Clockwise, because that is the direction the button turns the picture on
 * screen. Media3 counts the other way; [ClipTrimmer] is where that is undone.
 */
object ClipRotation {

    const val NONE: Int = 0

    private val QUARTERS = intArrayOf(0, 90, 180, 270)

    /** One tap: a quarter turn clockwise, wrapping back to upright on the fourth. */
    fun next(current: Int): Int = normalise(normalise(current) + 90)

    /**
     * A stored rotation, snapped to a quarter turn.
     *
     * Null is "no rotation recorded", which every clip cut before this existed
     * is; anything that is not a quarter turn came from somewhere this build
     * does not control, and upright is the honest reading of it.
     */
    fun normalise(degrees: Int?): Int {
        val wrapped = (((degrees ?: 0) % 360) + 360) % 360
        return if (wrapped in QUARTERS) wrapped else NONE
    }

    /** Whether the turn puts the frame's width where its height was. */
    fun swapsSides(degrees: Int?): Boolean = normalise(degrees) == 90 || normalise(degrees) == 270
}

object MediaGeometry {

    /** Dimensions as the video is displayed, given its rotation metadata. */
    fun orientedSize(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> =
        if (ClipRotation.swapsSides(rotationDegrees)) height to width else width to height

    /**
     * The size to re-encode to so the shorter side is at most [maxShortSide],
     * or null when the source is already inside the cap. Both dimensions come
     * back even, which every H.264 encoder wants.
     */
    /**
     * The cap [ClipTrimmer] exports at, and therefore the cap a published
     * video event's `dim` has to describe. One constant, because a `dim` that
     * disagreed with the file would make every other client letterbox it.
     */
    const val MAX_SHORT_SIDE: Int = 1080

    fun cappedSize(width: Int, height: Int, maxShortSide: Int = MAX_SHORT_SIDE): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val shorter = min(width, height)
        if (shorter <= maxShortSide) return null
        val scale = maxShortSide.toFloat() / shorter
        return even((width * scale).roundToInt()) to even((height * scale).roundToInt())
    }

    private fun even(value: Int): Int = if (value % 2 == 0) value else value + 1

    /**
     * What the trimmer has to do to the frames, and what comes out the other end.
     *
     * The order is the whole point: turn first, then fit. A `Presentation`
     * sized from the source and a rotation applied after it would letterbox a
     * portrait clip inside a landscape frame and then turn the letterbox with
     * it. So the cap is measured against the frame *after* the turn, which is
     * the frame the encoder will actually be handed.
     */
    data class ExportPlan(
        /** Clockwise degrees the rider asked for: 0, 90, 180 or 270. */
        val rotationDegrees: Int,
        /** The size to present at, or null when the turned source is already inside the cap. */
        val presentationSize: Pair<Int, Int>?,
        /** The size the written file will be, or null when the source's size is unknown. */
        val outputSize: Pair<Int, Int>?,
    )

    fun exportPlan(
        width: Int,
        height: Int,
        rotationDegrees: Int,
        maxShortSide: Int = MAX_SHORT_SIDE,
    ): ExportPlan {
        val rotation = ClipRotation.normalise(rotationDegrees)
        if (width <= 0 || height <= 0) {
            return ExportPlan(rotation, presentationSize = null, outputSize = null)
        }
        val turned = orientedSize(width, height, rotation)
        val capped = cappedSize(turned.first, turned.second, maxShortSide)
        return ExportPlan(rotation, presentationSize = capped, outputSize = capped ?: turned)
    }

    /**
     * Where a video of [videoWidth] x [videoHeight] sits inside a box of
     * [containerWidth] x [containerHeight], fitted whole and centred.
     *
     * The phone stays as the rider is holding it (decisions-v0.2 §20b), so
     * this is the only shape the player ever draws: a landscape clip on a
     * portrait phone is the full width with black above and below, a portrait
     * clip on a landscape phone is the full height with black either side, and
     * nothing is ever cropped or stretched to make it fill. Fit, never fill --
     * the half of the frame a crop would throw away is the half the trick
     * happened in.
     *
     * [videoWidth] and [videoHeight] are the size the video is *displayed* at,
     * rotation already applied. A file's stored width and height are the size
     * of its pixels, which for anything a phone camera recorded upright is the
     * other way round from what you see; [orientedSize] is what turns one into
     * the other, and Media3's own `VideoSize` is already turned.
     *
     * A size nothing is known about -- either side zero or negative -- fills
     * the box. There is nothing better to do with an unknown shape than use
     * all of the space, and the real size replaces it the moment the decoder
     * reports one.
     */
    fun letterbox(
        containerWidth: Int,
        containerHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
    ): CropRect {
        val whole = CropRect(left = 0, top = 0, width = containerWidth, height = containerHeight)
        if (containerWidth <= 0 || containerHeight <= 0) return whole
        if (videoWidth <= 0 || videoHeight <= 0) return whole
        // Which way round the black bars go is decided by comparing the two
        // shapes as cross-multiplied integers rather than as two divisions:
        // a float ratio of a 3840-wide frame and a 1080-wide screen is a
        // rounding error away from claiming a 16:9 clip does not fit 16:9.
        val videoIsWider = videoWidth.toLong() * containerHeight > containerWidth.toLong() * videoHeight
        return if (videoIsWider) {
            // Full width, bars above and below.
            val height = ((containerWidth.toLong() * videoHeight) / videoWidth).toInt().coerceAtLeast(1)
            CropRect(left = 0, top = (containerHeight - height) / 2, width = containerWidth, height = height)
        } else {
            // Full height, bars either side. The equal case lands here and is
            // the same answer either way: the clip fills the box exactly.
            val width = ((containerHeight.toLong() * videoWidth) / videoHeight).toInt().coerceAtLeast(1)
            CropRect(left = (containerWidth - width) / 2, top = 0, width = width, height = containerHeight)
        }
    }

    /**
     * How tall a box showing a video should be when it is exactly as wide as
     * [availableWidth]: the video's own aspect, unless that would take more
     * room than [maxHeight] leaves -- the pick step's fields below it, or the
     * trim step's slider, have to stay reachable underneath.
     *
     * A shape nobody knows yet -- either side zero or negative, which is the
     * pick step before a candidate's metadata has loaded -- gets [maxHeight]
     * outright, same as a video too tall to show whole: there is nothing
     * better to size an unknown box by, and it is the same box a known
     * portrait video would be given, so nothing visibly resizes twice.
     */
    fun boxHeightForAspect(videoWidth: Int, videoHeight: Int, availableWidth: Float, maxHeight: Float): Float {
        if (videoWidth <= 0 || videoHeight <= 0 || availableWidth <= 0f) return maxHeight
        val natural = availableWidth * videoHeight.toFloat() / videoWidth.toFloat()
        return minOf(natural, maxHeight)
    }

    /** Evenly spaced timestamps for a filmstrip of [frames] thumbnails. */
    fun filmstripTimesMs(startMs: Long, endMs: Long, frames: Int): List<Long> {
        require(frames > 0) { "a filmstrip needs at least one frame" }
        if (frames == 1) return listOf((startMs + endMs) / 2)
        val span = endMs - startMs
        return (0 until frames).map { index -> startMs + span * index / (frames - 1) }
    }
}
