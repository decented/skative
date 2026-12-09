package dev.forgesworn.skative.ui.import

import dev.forgesworn.skative.ui.import.PinchClaim.Step
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

/**
 * §43: a pinch on the trim bar has to be taken from the slider, and a
 * one-finger drag has to be left to it. These are the frames the bar's
 * Initial-pass listener sees, by how many fingers are down in each.
 */
class PinchClaimTest {

    private fun run(vararg pressed: Int): List<Step> {
        val claim = PinchClaim()
        return pressed.map { claim.next(it) }
    }

    @Test
    fun `one finger is never claimed, so the handles still drag`() {
        val claim = PinchClaim()
        repeat(20) { assertEquals(Step.PASS, claim.next(1)) }
        assertEquals(Step.PASS, claim.next(0))
        assertFalse(claim.claimed)
    }

    @Test
    fun `a second finger claims the gesture, holds the cut, then puts it back once`() {
        assertEquals(
            listOf(Step.PASS, Step.PASS, Step.HOLD, Step.RELEASE, Step.PINCH, Step.PINCH),
            run(1, 1, 2, 2, 2, 2),
        )
    }

    @Test
    fun `two fingers landing on the same frame are a pinch from the start`() {
        assertEquals(listOf(Step.HOLD, Step.RELEASE, Step.PINCH), run(2, 2, 2))
    }

    @Test
    fun `a pinch that loses a finger stays claimed, so the lone finger cannot drag a handle`() {
        val claim = PinchClaim()
        listOf(1, 2, 2, 2).forEach { claim.next(it) }
        assertEquals(Step.PINCH, claim.next(1))
        assertEquals(Step.PINCH, claim.next(1))
        assertTrue(claim.claimed)
    }

    @Test
    fun `both fingers lifting on the frame after the second landed still puts the cut back`() {
        assertEquals(listOf(Step.PASS, Step.HOLD, Step.RELEASE), run(1, 2, 0))
    }
}
