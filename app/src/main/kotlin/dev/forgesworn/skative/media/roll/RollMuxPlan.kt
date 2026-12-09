package dev.forgesworn.skative.media.roll

/**
 * What the muxer is told, and in what order (decisions-v0.2 §16).
 *
 * The tracks come from what was actually kept rather than from what the
 * recorder had running: a track added to a `MediaMuxer` and then given no
 * samples produces a file nothing will play, which is exactly what a Keep
 * taken in the first fraction of a second of a silent-but-permitted roll
 * would otherwise write.
 *
 * Slots are the order the tracks are added in, not the muxer's own indices --
 * [dev.forgesworn.skative.media.roll.RollWriter] maps one to the other -- so
 * the plan stays arithmetic and testable.
 */
object RollMuxPlan {

    data class Write(val trackSlot: Int, val sample: RollSample)

    data class Plan(
        val videoSlot: Int?,
        val audioSlot: Int?,
        val writes: List<Write>,
        val durationUs: Long,
    ) {
        val trackCount: Int get() = listOfNotNull(videoSlot, audioSlot).size

        val isEmpty: Boolean get() = writes.isEmpty()
    }

    fun of(selection: KeepPlan.Selection): Plan {
        if (selection.isEmpty) {
            return Plan(videoSlot = null, audioSlot = null, writes = emptyList(), durationUs = 0L)
        }
        val videoSlot = 0
        val audioSlot = if (selection.hasAudio) 1 else null
        val writes = selection.samples.map { sample ->
            Write(
                trackSlot = if (sample.track == RollTrack.VIDEO) videoSlot else requireNotNull(audioSlot),
                sample = sample,
            )
        }
        return Plan(
            videoSlot = videoSlot,
            audioSlot = audioSlot,
            writes = writes,
            durationUs = selection.durationUs,
        )
    }
}
