package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The rotation written into the kept file's header. The encoder always
 * receives the sensor's own landscape frames, so which way up the roll plays
 * is decided once, at the tap that started it (decisions-v0.2 §16:
 * "orientation follows the device at roll start").
 */
class RollOrientationTest {

    // Surface.ROTATION_0/90/180/270 are 0..3.
    private val upright = 0
    private val quarterTurnLeft = 1
    private val upsideDown = 2
    private val quarterTurnRight = 3

    @Test
    fun `a phone held upright rotates the sensor's landscape frames`() {
        assertEquals(90, RollOrientation.hint(sensorOrientation = 90, surfaceRotation = upright))
    }

    @Test
    fun `a phone turned on its side needs no rotation at all`() {
        assertEquals(0, RollOrientation.hint(sensorOrientation = 90, surfaceRotation = quarterTurnLeft))
    }

    @Test
    fun `the other side is a half turn from the first`() {
        assertEquals(180, RollOrientation.hint(sensorOrientation = 90, surfaceRotation = quarterTurnRight))
    }

    @Test
    fun `upside down is a quarter turn the other way`() {
        assertEquals(270, RollOrientation.hint(sensorOrientation = 90, surfaceRotation = upsideDown))
    }

    @Test
    fun `a sensor mounted the other way round is honoured`() {
        assertEquals(270, RollOrientation.hint(sensorOrientation = 270, surfaceRotation = upright))
        assertEquals(0, RollOrientation.hint(sensorOrientation = 0, surfaceRotation = upright))
    }

    // --- §43: "Reset to this way up" -----------------------------------------

    @Test
    fun `the phone has not turned when it is still at the session's rotation`() {
        assertEquals(false, RollOrientation.turned(sessionRotation = upright, currentRotation = upright))
    }

    @Test
    fun `a quarter turn either way counts as turned`() {
        assertEquals(true, RollOrientation.turned(sessionRotation = upright, currentRotation = quarterTurnLeft))
        assertEquals(true, RollOrientation.turned(sessionRotation = upright, currentRotation = quarterTurnRight))
    }

    @Test
    fun `upside down from the session's rotation counts as turned, even though the box shape is the same`() {
        // 0 and 180 are both "portrait" for the preview's box, but one plays
        // upside down against the other -- the rule is hint equality, not box
        // shape, so this must still offer the reset button.
        assertEquals(true, RollOrientation.turned(sessionRotation = upright, currentRotation = upsideDown))
        assertEquals(true, RollOrientation.turned(sessionRotation = quarterTurnLeft, currentRotation = quarterTurnRight))
    }
}
