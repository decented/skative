package dev.forgesworn.skative.media.roll

/**
 * Turns "Keep the last 20 seconds" into a list of samples a muxer can write
 * (decisions-v0.2 §16).
 *
 * A roll can only start on a keyframe, so the kept file starts at the last
 * keyframe at or before the window opened — never later than the rider asked
 * for, which is why §16 puts a keyframe in every half second. Everything from
 * there up to the tap goes in, audio included, with the presentation times
 * rebased onto zero so the file starts where a player expects it to.
 */
object KeepPlan {

    /** The samples of one kept roll, in presentation order and already rebased. */
    data class Selection(
        val samples: List<RollSample>,
        /** Where in the roll's own timeline the kept file starts. */
        val startUs: Long,
        val durationUs: Long,
    ) {
        val isEmpty: Boolean get() = samples.isEmpty()

        val hasAudio: Boolean get() = samples.any { it.track == RollTrack.AUDIO }
    }

    val EMPTY = Selection(emptyList(), startUs = 0L, durationUs = 0L)

    fun select(samples: List<RollSample>, windowUs: Long, nowUs: Long): Selection {
        val opensAt = nowUs - windowUs
        val keyframes = samples.filter { it.track == RollTrack.VIDEO && it.keyframe && it.ptsUs <= nowUs }
        if (keyframes.isEmpty()) return EMPTY

        // The last keyframe at or before the window opening, or -- when the
        // roll is younger than the window -- the earliest one there is.
        val startUs = keyframes.filter { it.ptsUs <= opensAt }.maxByOrNull { it.ptsUs }?.ptsUs
            ?: keyframes.minOf { it.ptsUs }

        val kept = samples
            .filter { it.ptsUs in startUs..nowUs }
            // Video first when a frame and an audio buffer share a timestamp:
            // a muxer's first sample has to be the video keyframe.
            .sortedWith(compareBy({ it.ptsUs }, { it.track.ordinal }))
            .map { it.shiftedTo(startUs) }

        return Selection(samples = kept, startUs = startUs, durationUs = nowUs - startUs)
    }
}
