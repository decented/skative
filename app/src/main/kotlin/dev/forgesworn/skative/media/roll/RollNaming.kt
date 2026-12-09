package dev.forgesworn.skative.media.roll

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * `Movies/Skative/roll-YYYYMMDD-HHMMSS.mp4` (decisions-v0.2 §16), in the
 * rider's own time zone: the name is for a human scrolling their gallery, so
 * it says what their clock said, not what UTC did.
 */
object RollNaming {

    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** The relative directory MediaStore files it under. */
    const val RELATIVE_PATH = "Movies/Skative"

    fun fileName(atMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        "roll-" + FORMAT.format(Instant.ofEpochMilli(atMillis).atZone(zone)) + ".mp4"

    /**
     * When the footage was filmed: a Keep is a tap at the *end* of what it
     * saves, so the roll's capture time is that tap less the length actually
     * written -- which is what the session grouper and the timeline then
     * arrange it by.
     */
    fun capturedAt(keptAtMillis: Long, keptDurationMs: Long): Long = keptAtMillis - keptDurationMs
}
