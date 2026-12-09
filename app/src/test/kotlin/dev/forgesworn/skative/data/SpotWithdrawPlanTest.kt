package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotVocabulary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What "Withdraw my record" should do to the local row, for the gap in
 * `docs/STATUS.md`'s Spots section: withdrawing used to clear `editedLocally`
 * but leave the rider's edited values in the row, so a future seed upgrade
 * would silently overwrite them without warning. This is the decision, pure:
 * a seeded spot goes back to what the seed says right now, and a spot the
 * rider made has nothing to go back to, so it keeps asserting itself.
 */
class SpotWithdrawPlanTest {

    private val edited = Spot(
        id = "osm:way:123456",
        name = "The rider's own name for it",
        geohash = "gcvwrhtnpq",
        precision = 10,
        kind = "park",
        source = SpotVocabulary.SOURCE_OSM,
        updatedAt = 1_757_000_000,
        updatedBy = "a".repeat(64),
    )

    private val seedVersion = Spot(
        id = "osm:way:123456",
        name = "Southbank Undercroft",
        geohash = "gcvwrhtnq0",
        precision = 10,
        kind = "park",
        source = SpotVocabulary.SOURCE_OSM,
        updatedAt = 1_700_000_000,
        updatedBy = null,
    )

    @Test
    fun `a seeded spot goes back to what the seed says`() {
        val (restored, editedLocally) = SpotWithdrawPlan.restore(edited, seedVersion)

        assertEquals(seedVersion, restored)
        assertFalse(editedLocally)
    }

    @Test
    fun `a spot the rider created has nothing to restore, so the edit stands`() {
        val userSpot = edited.copy(source = SpotVocabulary.SOURCE_USER)

        val (restored, editedLocally) = SpotWithdrawPlan.restore(userSpot, seedSpot = null)

        assertEquals(userSpot, restored)
        assertTrue(editedLocally)
    }

    @Test
    fun `a seeded spot no longer in the current seed file also keeps its edit`() {
        // The seed dropped the id (rare, but possible): there is nothing to
        // revert to, so the same rule as a user-created spot applies.
        val (restored, editedLocally) = SpotWithdrawPlan.restore(edited, seedSpot = null)

        assertEquals(edited, restored)
        assertTrue(editedLocally)
    }
}
