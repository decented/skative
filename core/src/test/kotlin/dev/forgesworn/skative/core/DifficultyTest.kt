package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** §36a: a variant's difficulty is the trick's, plus the context's step, plus each modifier's delta. */
class DifficultyTest {

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = listOf(
            Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT, step = 0),
            Context(id = "stairs", name = "Stair set", category = ContextCategory.STREET, step = 4),
            Context(id = "unstepped", name = "Mystery", category = ContextCategory.STREET),
        ),
        modifiers = listOf(
            Modifier("switch", "Switch", ModifierGroup.STANCE, 2, ""),
            Modifier("indy", "Indy", ModifierGroup.GRAB, 1, ""),
        ),
        tricks = listOf(Trick(id = "ollie", name = "Ollie", family = "ollie", difficulty = 2, description = "", contexts = listOf("flat", "stairs", "unstepped"))),
        progressions = emptyList(),
    )

    @Test
    fun `adds the trick, the context step and every modifier delta`() {
        assertEquals(2, Difficulty.of(catalogue, "ollie", "flat", emptyList()))
        assertEquals(6, Difficulty.of(catalogue, "ollie", "stairs", emptyList()))
        assertEquals(9, Difficulty.of(catalogue, "ollie", "stairs", listOf("switch", "indy")))
    }

    @Test
    fun `a context with no step counts zero and an unknown modifier counts zero`() {
        assertEquals(2, Difficulty.of(catalogue, "ollie", "unstepped", emptyList()))
        assertEquals(2, Difficulty.of(catalogue, "ollie", "flat", listOf("nonsense")))
    }

    @Test
    fun `an unknown trick or context has no difficulty`() {
        assertNull(Difficulty.of(catalogue, "nope", "flat", emptyList()))
        assertNull(Difficulty.of(catalogue, "ollie", "nope", emptyList()))
    }

    @Test
    fun `marks spread the ten-point rating over five stars, two points each`() {
        val filled = { d: Int -> Difficulty.marks(d).count { it == '\u2605' } }
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4, 5, 5), (1..10).map(filled))
        assertEquals(5, Difficulty.marks(7).length, "five marks in all")
        assertEquals(1, filled(0), "out of range is clamped")
        assertEquals(5, filled(12))
    }
}
