package dev.forgesworn.skative.media.roll

import kotlin.math.ceil

/**
 * How long a live move's take is (decisions-v0.2 §19).
 *
 * The camera rolls into the ring from the moment the preview appears, and
 * Record only marks a point in it -- opening the camera on the Record tap
 * would give the rider a black screen to aim with. So the take is "the
 * seconds since Record", and this is the arithmetic that turns a pair of
 * clock readings into the number of seconds to ask [RollRecorder.keep] for.
 *
 * Three rules, and each is a way a take goes wrong without them:
 *
 * - **round up.** A take stopped at 4.2 seconds asked for 4 and lost the
 *   frame the rider stopped on, which on a two-second trick is the landing;
 * - **never zero.** A double tap, or a stop that arrives in the same
 *   millisecond as the start, asked for nothing and the recorder threw;
 * - **never more than the ring holds.** The ring is capped by memory, not by
 *   the number on the screen ([RollRing.effectiveWindowSeconds]), and a take
 *   that outran it keeps its *last* seconds. That is the honest outcome and
 *   the same case §16 has always handled -- but the screen should say so
 *   rather than let the rider believe the run-up is in there.
 */
object LiveTake {

    /** The seconds to ask the ring for, given when Record and Stop were tapped. */
    fun seconds(startedAtMs: Long, stoppedAtMs: Long, capSeconds: Int): Int {
        require(capSeconds >= 1) { "a take is at least a second long" }
        val elapsed = (stoppedAtMs - startedAtMs).coerceAtLeast(0L)
        return ceil(elapsed / 1000.0).toInt().coerceIn(1, capSeconds)
    }

    /**
     * Whether the take was longer than the ring could hold, so the file starts
     * later than the rider's Record tap did.
     */
    fun outranTheRing(startedAtMs: Long, stoppedAtMs: Long, effectiveWindowSeconds: Int): Boolean =
        (stoppedAtMs - startedAtMs).coerceAtLeast(0L) > effectiveWindowSeconds * 1000L
}
