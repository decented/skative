package dev.forgesworn.skative.ui.trick

import dev.forgesworn.skative.core.Sport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How hard the trick screen says a trick is.
 *
 * The catalogue rates a trick 1-10 (`catalogue/schema.json`), and the screen
 * printed one filled star per point against a five-star bar -- so a hardflip
 * (7), a backside air (6) and a 900 (10) all came out ★★★★★, along with 311
 * of the 463 tricks across the three catalogues. The rating is the only thing
 * on that screen that tells a rider how far off something is, so this pins
 * down that it still tells them apart.
 */
class TrickUiStateTest {

    private fun state(difficulty: Int) =
        TrickUiState(sport = Sport.SKATE, trickId = "kickflip", difficulty = difficulty)

    @Test
    fun `a 10 and a 6 do not read the same`() {
        assertNotEquals(
            state(6).difficultyLabel,
            state(10).difficultyLabel,
            "a 900 is not a backside air",
        )
        assertNotEquals(state(6).difficultyDescription, state(10).difficultyDescription)
    }

    @Test
    fun `the number is said out loud`() {
        assertEquals("Difficulty 7/10 ★★★★☆", state(7).difficultyLabel)
        assertEquals("Difficulty 7 out of 10", state(7).difficultyDescription)
        assertEquals("Difficulty 10/10 ★★★★★", state(10).difficultyLabel)
        assertEquals("Difficulty 1/10 ★☆☆☆☆", state(1).difficultyLabel)
    }

    @Test
    fun `the bar is five marks whatever the rating`() {
        (1..10).forEach { difficulty ->
            val marks = state(difficulty).difficultyLabel!!.substringAfterLast(' ')
            assertEquals(5, marks.length, "difficulty $difficulty")
            assertTrue(marks.all { it == '★' || it == '☆' }, "difficulty $difficulty")
        }
    }

    @Test
    fun `the bar climbs with the rating and never flattens off early`() {
        val bars = (1..10).map { state(it).difficultyLabel!!.substringAfterLast(' ').count { c -> c == '★' } }
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4, 5, 5), bars)
    }

    @Test
    fun `an unrated trick claims nothing`() {
        assertNull(state(0).difficultyLabel, "the state before the catalogue has loaded")
        assertNull(state(0).difficultyDescription)
        assertNull(state(11).difficultyLabel, "a rating outside the schema is not rendered either")
    }
}
