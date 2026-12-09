package dev.forgesworn.skative.media.roll

/**
 * Which way up a kept roll plays.
 *
 * The camera hands the encoder the sensor's own frames, always landscape and
 * always the same way round, so nothing rotates pixels: the file carries a
 * rotation hint in its header instead, fixed at the moment the roll started
 * (decisions-v0.2 §16). One arithmetic function, because getting it wrong
 * produces a video that is sideways everywhere except the phone that filmed
 * it, and that is not something a preview can show you.
 */
object RollOrientation {

    /**
     * [sensorOrientation] is `SENSOR_ORIENTATION` (how far the sensor is
     * mounted from the phone's upright); [surfaceRotation] is
     * `Display.getRotation()`, 0..3 for 0/90/180/270 degrees anticlockwise.
     * Back cameras only, which is all §16 rolls with.
     */
    fun hint(sensorOrientation: Int, surfaceRotation: Int): Int {
        val deviceDegrees = (surfaceRotation % 4 + 4) % 4 * 90
        return ((sensorOrientation - deviceDegrees) % 360 + 360) % 360
    }

    /**
     * Whether the phone has turned since [sessionRotation] far enough that a
     * Keep now would carry a different hint from footage filmed before the
     * turn (§43's "Reset to this way up").
     *
     * Any change of rotation does: 0 and 180 (or 90 and 270) share a box
     * shape but not a hint -- one plays upside down against the other.
     */
    fun turned(sessionRotation: Int, currentRotation: Int): Boolean =
        hint(0, sessionRotation) != hint(0, currentRotation)
}
