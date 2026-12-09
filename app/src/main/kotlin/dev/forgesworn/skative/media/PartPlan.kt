package dev.forgesworn.skative.media

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** What happens to the clips' own sound in a part (§37a.1). */
enum class ClipSound {
    ON,

    /** The clips' sound kept, quietly, under the rider's track. Only means anything with a track. */
    UNDER_TRACK,
    OFF,
}

/** How one item gives way to the next (§37a.2). */
enum class Transition {
    CUT,

    /**
     * The two pictures blended over [PartPlan.CROSSFADE_MS]. When [PartPlan.CROSSFADE_OVERLAPS] is
     * false this is a quick dip ([PartPlan.QUICK_FADE_MS] each side) and the UI calls it "Quick fade".
     */
    CROSSFADE,

    /** Out to black over [PartPlan.DIP_MS], then in from black over the same. */
    DIP_TO_BLACK,
}

/** Slow motion on a clip (§37a.2): how many times longer it runs. */
enum class ClipSpeed(val slowdown: Int) {
    NORMAL(1),
    HALF(2),
    QUARTER(4),
}

/** One look for the whole part (§37a.3), presets, not sliders. */
enum class PartLook { NONE, FISHEYE, ANALOG }

enum class TextPosition { TOP, MIDDLE, BOTTOM }

enum class TextStyle {
    /** Ink on a Bone label, like the stickers. */
    STICKER,

    /** Bone letters with a soft shadow. */
    PLAIN,
}

/**
 * A text overlay on the part's own timeline (§37a.2): from [startMs] to [endMs] of the finished
 * part, not of any one clip.
 */
data class PartText(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val position: TextPosition = TextPosition.BOTTOM,
    val style: TextStyle = TextStyle.STICKER,
)

/**
 * One clip as the part editor has it: the file, and the cut the rider made of it.
 *
 * [inMs] and [outMs] are measured from the start of the *claim* -- what the trim bar shows,
 * 0 to [claimDurationMs]. For an accepted train offer (§42) the file holds the whole train and
 * the claim starts [rangeStartInFileMs] into it; [fileRangeMs] is the one place that adds the
 * two, so the trim sheet previews exactly the range the export cuts.
 */
data class PartClip(
    val claimId: String,
    /** The trick's label, which is what its title card says. */
    val label: String,
    val filePath: String,
    /** `Clip.rangeStartInFileMs`: 0 unless the file is longer than the claim. */
    val rangeStartInFileMs: Long,
    /** `Clip.durationMs`: the length of the claimed range. */
    val claimDurationMs: Long,
    val inMs: Long = 0L,
    val outMs: Long = claimDurationMs,
    /** The file's size as a player shows it, when recorded; null on older clips. */
    val width: Int? = null,
    val height: Int? = null,
    val speed: ClipSpeed = ClipSpeed.NORMAL,
    /** The claim's `performedAt`: what the ANALOG look's date stamp says. */
    val performedAt: Long? = null,
) {
    /** The cut, pulled inside the claim; a cut with no length left is the whole claim. */
    val cutMs: Pair<Long, Long>
        get() {
            val length = claimDurationMs.coerceAtLeast(1L)
            val start = inMs.coerceIn(0L, length)
            val end = outMs.coerceIn(start, length)
            return if (end > start) start to end else 0L to length
        }

    /** The cut's length in the file. */
    val lengthMs: Long get() = cutMs.let { (start, end) -> end - start }

    /** How long it runs in the part: slowed clips run longer. */
    val playedMs: Long get() = lengthMs * speed.slowdown

    /** Where the cut sits in [filePath] itself: the claim's offset plus the cut. */
    val fileRangeMs: Pair<Long, Long>
        get() = cutMs.let { (start, end) -> rangeStartInFileMs + start to rangeStartInFileMs + end }
}

/** One item of the part's video sequence, in order. */
sealed interface PartItem {
    /** How long the item runs in the part. */
    val durationMs: Long

    /** A title card: the trick's name on Ink, held for [durationMs]. Silent. */
    data class Card(val title: String, override val durationMs: Long = PartPlan.CARD_MS) : PartItem

    /** A cut of one clip's file, from [startMs] to [endMs] in the file's own time. */
    data class Video(
        val claimId: String,
        val filePath: String,
        val startMs: Long,
        val endMs: Long,
        val removeAudio: Boolean,
        /** 1 for the clip's sound as it is; [PartPlan.UNDER_TRACK_GAIN] under a track. */
        val gain: Float,
        /** 1 at normal speed, 2 at half, 4 at a quarter. */
        val slowdown: Int = 1,
        /** The ANALOG look's camcorder date, `OCT 04 2026`; null without it. */
        val dateStamp: String? = null,
        /** Filled to the frame and cropped (ANALOG's 4:3 centre crop) rather than fitted whole. */
        val fillFrame: Boolean = false,
    ) : PartItem {
        /** The cut's length in the file. */
        val sourceMs: Long get() = endMs - startMs
        override val durationMs: Long get() = sourceMs * slowdown
    }
}

/** Part of a [PartText] that falls on one item: [fromMs] to [toMs] of that item's own time. */
data class ItemText(val textIndex: Int, val fromMs: Long, val toMs: Long)

/**
 * Where one item sits in the part, and how it comes in and goes out.
 *
 * [startMs] is on the part's timeline. The ramps are in the item's own time: the picture comes
 * up from black over the first [dipInMs] and goes to black over the last [dipOutMs]; the sound
 * ramps over [soundInMs] and [soundOutMs] (a dip's and a crossfade's both).
 */
data class ItemTiming(
    val startMs: Long,
    val durationMs: Long,
    /** Which video sequence the item is on: 0, or 1 after an odd number of crossfades. */
    val sequence: Int = 0,
    val dipInMs: Long = 0L,
    val dipOutMs: Long = 0L,
    val soundInMs: Long = 0L,
    val soundOutMs: Long = 0L,
    val texts: List<ItemText> = emptyList(),
) {
    val endMs: Long get() = startMs + durationMs
}

/** A crossfade from one sequence to the other, on the part's timeline. */
data class Crossfade(val startMs: Long, val endMs: Long, val fromSequence: Int, val toSequence: Int)

/** The choices on the part as a whole, beyond the clips themselves (§37a.2, §37a.3). */
data class PartOptions(
    /** "<rider> · <sport>", as a card before everything else; null for none. */
    val openingTitle: String? = null,
    /** Gap `i` is between clip `i` and clip `i + 1`; missing gaps are cuts. */
    val transitions: List<Transition> = emptyList(),
    /** The joins before the first clip (the opening card, the first trick's card). */
    val leadTransition: Transition = Transition.CUT,
    val texts: List<PartText> = emptyList(),
    val look: PartLook = PartLook.NONE,
)

/**
 * Everything the export needs, worked out without Transformer (§37a): the items in order, when
 * each one plays, how long it all is, the size it comes out at and what happens to the sound.
 */
data class PartPlan(
    val items: List<PartItem>,
    val totalDurationMs: Long,
    val outputWidth: Int,
    val outputHeight: Int,
    /** The rider's own track, as a content URI string, or null for none. */
    val trackUri: String?,
    /** The sound mode as it will actually be applied (Under the track with no track is On). */
    val clipSound: ClipSound,
    /** Parallel to [items]. */
    val timings: List<ItemTiming> = items.runningFold(0L) { at, item -> at + item.durationMs }
        .zip(items) { start, item -> ItemTiming(start, item.durationMs) },
    val crossfades: List<Crossfade> = emptyList(),
    /** The overlays, as kept: at most [MAX_TEXTS], each cut to [MAX_TEXT_CHARS] and to the part. */
    val texts: List<PartText> = emptyList(),
    val look: PartLook = PartLook.NONE,
) {
    val hasTrack: Boolean get() = trackUri != null

    /** One video sequence, or two when a crossfade overlaps a pair of items. */
    val sequenceCount: Int get() = if (timings.any { it.sequence == 1 }) 2 else 1

    /**
     * How opaque sequence [sequence]'s picture is drawn at [atMs], for the compositor.
     *
     * The compositor draws [COMPOSITOR_TOP_SEQUENCE] over the other, so the bottom one is always
     * drawn whole and the top one carries the blend: whole while it is the one showing, nothing
     * while the other is, and the crossfade's share in between.
     */
    fun sequenceAlpha(sequence: Int, atMs: Double): Float {
        if (sequence != COMPOSITOR_TOP_SEQUENCE) return 1f
        val fade = crossfades.firstOrNull { atMs >= it.startMs && atMs < it.endMs }
        if (fade != null) {
            val p = ((atMs - fade.startMs) / (fade.endMs - fade.startMs)).toFloat().coerceIn(0f, 1f)
            return if (fade.fromSequence == sequence) 1f - p else p
        }
        val showing = timings.lastOrNull { atMs >= it.startMs } ?: timings.first()
        return if (showing.sequence == sequence) 1f else 0f
    }

    companion object {
        /** The most clips one part takes. */
        const val MAX_CLIPS = 60

        /** How long a title card is held. */
        const val CARD_MS = 500L

        /** A title card is an image; Transformer needs to be told how many frames a second to make of it. */
        const val CARD_FRAME_RATE = 30

        /** The clips' sound under the rider's track: a quarter. */
        const val UNDER_TRACK_GAIN = 0.25f

        /** The output's shape: 16:9 one way or the other. */
        private const val LONG_OVER_SHORT = 16.0 / 9.0

        /** ANALOG's shape: 4:3, the camcorder's (§37a.3). */
        private const val ANALOG_LONG_OVER_SHORT = 4.0 / 3.0

        /** A crossfade's overlap. */
        const val CROSSFADE_MS = 300L

        /** Each side of a dip to black: 200 ms out, 200 ms in, 400 ms in all. */
        const val DIP_MS = 200L

        /** Each side of a quick fade, the crossfade's stand-in when crossfades cannot overlap. */
        const val QUICK_FADE_MS = 150L

        /**
         * Whether a crossfade is a true overlap of two pictures (two video sequences through the
         * compositor) or a quick dip. Flipping it changes the plan's maths and the UI's name for it.
         */
        const val CROSSFADE_OVERLAPS = true

        /** The sequence the compositor draws on top (Media3 1.8.0 draws the primary, input 0, last). */
        const val COMPOSITOR_TOP_SEQUENCE = 0

        const val MAX_TEXTS = 8
        const val MAX_TEXT_CHARS = 60

        /** Overlay time left shorter than this, once cut to the part, is dropped. */
        const val MIN_TEXT_MS = 100L

        private val stampFormat = DateTimeFormatter.ofPattern("MMM dd yyyy", Locale.US)

        /** On with no track; Under the track once there is one. */
        fun defaultSound(hasTrack: Boolean): ClipSound = if (hasTrack) ClipSound.UNDER_TRACK else ClipSound.ON

        /** The camcorder date stamp for a clip performed at [performedAt], as the rider's clock showed it. */
        fun dateStamp(performedAt: Long, zone: ZoneId): String =
            Instant.ofEpochMilli(performedAt).atZone(zone).format(stampFormat).uppercase(Locale.US)

        /** What the part will run to, cards, slow motion and crossfades all counted, for the steps' lines. */
        fun totalMs(
            clips: List<PartClip>,
            titleCards: Boolean,
            options: PartOptions = PartOptions(),
            crossfadeOverlaps: Boolean = CROSSFADE_OVERLAPS,
        ): Long {
            if (clips.isEmpty()) return 0L
            val items = items(clips, titleCards, ClipSound.ON, options.copy(look = PartLook.NONE), ZoneId.of("UTC"), fills = null)
            return timeline(items.map { it.second }, joins(items, options), crossfadeOverlaps).first.lastOrNull()?.endMs ?: 0L
        }

        /** Where each clip itself plays on the part's timeline, start to end, in [clips]' order. */
        fun clipWindowsMs(
            clips: List<PartClip>,
            titleCards: Boolean,
            options: PartOptions = PartOptions(),
            crossfadeOverlaps: Boolean = CROSSFADE_OVERLAPS,
        ): List<Pair<Long, Long>> {
            if (clips.isEmpty()) return emptyList()
            val items = items(clips, titleCards, ClipSound.ON, options.copy(look = PartLook.NONE), ZoneId.of("UTC"), fills = null)
            val timings = timeline(items.map { it.second }, joins(items, options), crossfadeOverlaps).first
            return items.indices.filter { items[it].second is PartItem.Video }.map { timings[it].startMs to timings[it].endMs }
        }

        /**
         * The plan for [clips], in the order given.
         *
         * [sizeOf] is asked only about a clip with no recorded size (older clips; it reads the
         * file), and a clip it cannot measure does not vote on the orientation.
         */
        suspend fun build(
            clips: List<PartClip>,
            titleCards: Boolean,
            clipSound: ClipSound,
            trackUri: String?,
            sizeOf: suspend (filePath: String) -> Pair<Int, Int>?,
            maxShortSide: Int = MediaGeometry.MAX_SHORT_SIDE,
            options: PartOptions = PartOptions(),
            zone: ZoneId = ZoneId.systemDefault(),
            crossfadeOverlaps: Boolean = CROSSFADE_OVERLAPS,
        ): PartPlan {
            require(clips.isNotEmpty()) { "a part needs at least one clip" }
            require(clips.size <= MAX_CLIPS) { "a part takes at most $MAX_CLIPS clips" }

            val sound = if (clipSound == ClipSound.UNDER_TRACK && trackUri == null) ClipSound.ON else clipSound

            val measured = clips.map { clip ->
                val width = clip.width
                val height = clip.height
                if (width != null && height != null && width > 0 && height > 0) {
                    width to height
                } else {
                    sizeOf(clip.filePath)?.takeIf { (w, h) -> w > 0 && h > 0 }
                }
            }
            val analog = options.look == PartLook.ANALOG
            val (outputWidth, outputHeight) = outputSize(
                measured.filterNotNull(),
                maxShortSide,
                if (analog) ANALOG_LONG_OVER_SHORT else LONG_OVER_SHORT,
            )
            val fills = if (analog) measured.map { size -> fillsFrame(size, outputWidth, outputHeight) } else null

            val items = items(clips, titleCards, sound, options, zone, fills)
            val (timings, crossfades) = timeline(items.map { it.second }, joins(items, options), crossfadeOverlaps)
            val total = timings.last().endMs
            val texts = keptTexts(options.texts, total)

            return PartPlan(
                items = items.map { it.second },
                totalDurationMs = total,
                outputWidth = outputWidth,
                outputHeight = outputHeight,
                trackUri = trackUri,
                clipSound = sound,
                timings = timings.map { timing -> timing.copy(texts = textsOn(texts, timing)) },
                crossfades = crossfades,
                texts = texts,
                look = options.look,
            )
        }

        /**
         * The items in order, each with the index of the clip whose group it is in: -1 for the
         * opening card, then each clip's own card (when [titleCards]) and the clip.
         */
        private fun items(
            clips: List<PartClip>,
            titleCards: Boolean,
            sound: ClipSound,
            options: PartOptions,
            zone: ZoneId,
            fills: List<Boolean>?,
        ): List<Pair<Int, PartItem>> = buildList {
            options.openingTitle?.takeIf { it.isNotBlank() }?.let { add(-1 to PartItem.Card(it)) }
            clips.forEachIndexed { index, clip ->
                if (titleCards) add(index to PartItem.Card(clip.label))
                val (start, end) = clip.fileRangeMs
                val slowed = clip.speed.slowdown > 1
                add(
                    index to PartItem.Video(
                        claimId = clip.claimId,
                        filePath = clip.filePath,
                        startMs = start,
                        endMs = end,
                        // Slowed sound sounds wrong; the part's music covers it (§37a.2).
                        removeAudio = sound == ClipSound.OFF || slowed,
                        gain = if (sound == ClipSound.UNDER_TRACK) UNDER_TRACK_GAIN else 1f,
                        slowdown = clip.speed.slowdown,
                        dateStamp = if (options.look == PartLook.ANALOG) clip.performedAt?.let { dateStamp(it, zone) } else null,
                        fillFrame = fills?.get(index) ?: false,
                    ),
                )
            }
        }

        /**
         * The join into each item after the first: into clip `i`'s group (its card and the clip)
         * it is gap `i - 1`'s transition; inside the first group it is the lead transition.
         */
        private fun joins(items: List<Pair<Int, PartItem>>, options: PartOptions): List<Transition> =
            items.drop(1).map { (group, _) ->
                if (group <= 0) options.leadTransition else options.transitions.getOrNull(group - 1) ?: Transition.CUT
            }

        /**
         * When each item plays and how it comes in and goes out, given the join into each item
         * after the first ([joins] has one fewer entry than [items]).
         *
         * Every ramp is held to half its item, so a 500 ms card can dip in and out, and a
         * crossfade never overlaps more than half of either side. A crossfade moves the incoming
         * item to the other sequence and starts it before the outgoing one ends; cuts and dips
         * stay on the sequence they are on, so only a blended join ever changes sequence.
         */
        internal fun timeline(
            items: List<PartItem>,
            joins: List<Transition>,
            crossfadeOverlaps: Boolean,
        ): Pair<List<ItemTiming>, List<Crossfade>> {
            val timings = items.map { ItemTiming(startMs = 0L, durationMs = it.durationMs) }.toMutableList()
            val crossfades = mutableListOf<Crossfade>()
            for (index in 1 until timings.size) {
                val previous = timings[index - 1]
                val next = timings[index]
                val join = joins.getOrNull(index - 1) ?: Transition.CUT
                if (join == Transition.CROSSFADE && crossfadeOverlaps) {
                    val overlap = minOf(CROSSFADE_MS, previous.durationMs / 2, next.durationMs / 2)
                    val start = previous.endMs - overlap
                    val sequence = 1 - previous.sequence
                    timings[index - 1] = previous.copy(soundOutMs = overlap)
                    timings[index] = next.copy(startMs = start, sequence = sequence, soundInMs = overlap)
                    if (overlap > 0) crossfades += Crossfade(start, start + overlap, previous.sequence, sequence)
                } else {
                    val side = when (join) {
                        Transition.DIP_TO_BLACK -> DIP_MS
                        Transition.CROSSFADE -> QUICK_FADE_MS
                        Transition.CUT -> 0L
                    }
                    val outMs = minOf(side, previous.durationMs / 2)
                    val inMs = minOf(side, next.durationMs / 2)
                    timings[index - 1] = previous.copy(dipOutMs = outMs, soundOutMs = outMs)
                    timings[index] = next.copy(startMs = previous.endMs, sequence = previous.sequence, dipInMs = inMs, soundInMs = inMs)
                }
            }
            return timings to crossfades
        }

        /** The overlays kept: the first [MAX_TEXTS], trimmed, cut to the part, and long enough to see. */
        internal fun keptTexts(texts: List<PartText>, totalMs: Long): List<PartText> = texts
            .take(MAX_TEXTS)
            .mapNotNull { text ->
                val words = text.text.trim().take(MAX_TEXT_CHARS)
                val start = text.startMs.coerceIn(0L, totalMs)
                val end = text.endMs.coerceIn(start, totalMs)
                if (words.isEmpty() || end - start < MIN_TEXT_MS) null else text.copy(text = words, startMs = start, endMs = end)
            }

        /** The parts of [texts] that fall on [timing], in the item's own time. */
        internal fun textsOn(texts: List<PartText>, timing: ItemTiming): List<ItemText> =
            texts.mapIndexedNotNull { index, text ->
                val from = maxOf(text.startMs, timing.startMs)
                val to = minOf(text.endMs, timing.endMs)
                if (to > from) ItemText(index, from - timing.startMs, to - timing.startMs) else null
            }

        /**
         * Whether a clip of [size] fills the ANALOG frame (cropped to 4:3) or is fitted whole: it
         * fills when it is the frame's way round or square; a clip the other way round, or one
         * that could not be measured, is fitted, so a portrait clip in a landscape part keeps
         * the rider in it.
         */
        fun fillsFrame(size: Pair<Int, Int>?, outputWidth: Int, outputHeight: Int): Boolean {
            val (w, h) = size ?: return false
            return w == h || (w > h) == (outputWidth > outputHeight)
        }

        /**
         * The output frame for clips of [sizes] (as shown, rotation applied).
         *
         * Portrait when more clips are portrait than landscape; a tie, a square clip's
         * abstention and nothing measured at all are landscape. The short side is the biggest
         * clip's short side, capped at [maxShortSide] -- a part of 720p clips is not blown up
         * to 1080p -- and the long side makes it [longOverShort] (16:9, or 4:3 for ANALOG).
         * Every clip is then fitted inside it.
         */
        fun outputSize(
            sizes: List<Pair<Int, Int>>,
            maxShortSide: Int = MediaGeometry.MAX_SHORT_SIDE,
            longOverShort: Double = LONG_OVER_SHORT,
        ): Pair<Int, Int> {
            val portrait = sizes.count { (w, h) -> h > w }
            val landscape = sizes.count { (w, h) -> w > h }
            val shortSide = even(minOf(maxShortSide, sizes.maxOfOrNull { (w, h) -> minOf(w, h) } ?: maxShortSide))
            val longSide = even((shortSide * longOverShort).roundToInt())
            return if (portrait > landscape) shortSide to longSide else longSide to shortSide
        }

        private fun even(value: Int): Int = if (value % 2 == 0) value else value + 1

        /**
         * A ramp's level at [atMs] of an item [durationMs] long: rising from 0 over the first
         * [inMs], falling to 0 over the last [outMs], 1 between. The picture's dip and the
         * sound's fade both use it.
         */
        fun rampLevel(atMs: Double, durationMs: Long, inMs: Long, outMs: Long): Float {
            var level = 1.0
            if (inMs > 0) level = minOf(level, atMs / inMs)
            if (outMs > 0) level = minOf(level, (durationMs - atMs) / outMs)
            return level.coerceIn(0.0, 1.0).toFloat()
        }
    }
}

/** The Pick step's rules (§37a.1), pure so the cap can be tested. */
object PartPick {

    /**
     * [selected] with [id] toggled: taken off when it is on, put on the end when it is not --
     * or null when that would be the sixty-first.
     */
    fun toggled(selected: List<String>, id: String, max: Int = PartPlan.MAX_CLIPS): List<String>? = when {
        id in selected -> selected - id
        selected.size >= max -> null
        else -> selected + id
    }

    /** A quick select that would run over the cap keeps the newest; [newestFirst] is in that order. */
    fun capped(newestFirst: List<String>, max: Int = PartPlan.MAX_CLIPS): List<String> = newestFirst.take(max)
}
