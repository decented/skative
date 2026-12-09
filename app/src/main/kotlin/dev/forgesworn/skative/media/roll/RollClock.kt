package dev.forgesworn.skative.media.roll

/**
 * The roll's own sense of time.
 *
 * A Keep asks "what happened in the last twenty seconds", and the only clock
 * that can answer without being wrong is the one the samples are already
 * stamped with: on a Pixel 8 the camera's frames arrive on `nanoTime` while
 * the camera characteristics advertise `REALTIME`, and the gap between those
 * two is however long the phone has been asleep -- which, the first time this
 * was tried on a real device, was three and a half hours and produced a roll
 * half a second long.
 */
object RollClock {

    /**
     * Now, as the video encoder sees it: the newest frame it has produced.
     * Audio is ignored on purpose -- it is stamped by [RollRecorder] from this
     * same timebase, and letting it vote would be circular.
     */
    fun nowUsOf(samples: List<RollSample>, fallbackUs: Long): Long =
        samples.filter { it.track == RollTrack.VIDEO }.maxOfOrNull { it.ptsUs } ?: fallbackUs
}
