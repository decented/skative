package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Spot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpotSeedPlanTest {

    private fun spot(id: String, name: String = "A park") = Spot(id = id, name = name, kind = "park")

    private fun existing(id: String, seedVersion: Int?, edited: Boolean = false) =
        SpotSeedPlan.Existing(id = id, seedVersion = seedVersion, editedLocally = edited)

    @Test
    fun `a first launch writes every seeded spot`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a"), spot("b")), version = 3, existing = emptyList())
        assertEquals(listOf("a", "b"), plan.map { it.spot.id })
        assertEquals(listOf(3, 3), plan.map { it.seedVersion })
    }

    @Test
    fun `a newer seed rewrites a row it wrote before`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a", "New name")), version = 4, existing = listOf(existing("a", 3)))
        assertEquals("New name", plan.single().spot.name)
    }

    /**
     * A seed of the same version re-asserts the rows it owns.
     *
     * This matters the day a *new* seed file appears at the same schema
     * version — `gb-shops-osm.json` beside `gb-osm.json` — carrying a
     * corrected version of a row the older file had installed. Without this,
     * a shop that shipped as a park stays a park until somebody bumps a number
     * in a file this build does not own. The pass only runs when the install
     * stamp changes, so re-asserting costs one write per install and nothing
     * at all in between.
     */
    @Test
    fun `a seed of the same version re-asserts a row it owns`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a", "Now a shop")), version = 3, existing = listOf(existing("a", 3)))
        assertEquals("Now a shop", plan.single().spot.name)
    }

    @Test
    fun `an older seed does not walk backwards over a newer row`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a")), version = 2, existing = listOf(existing("a", 3)))
        assertEquals(emptyList(), plan)
    }

    @Test
    fun `a row the rider edited is never rewritten by a newer seed`() {
        val plan = SpotSeedPlan.upserts(
            listOf(spot("a", "OSM's name")),
            version = 9,
            existing = listOf(existing("a", 3, edited = true)),
        )
        assertEquals(emptyList(), plan)
    }

    @Test
    fun `a row that came from somewhere other than a seed is left alone`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a")), version = 9, existing = listOf(existing("a", null)))
        assertEquals(emptyList(), plan)
    }

    @Test
    fun `new ids in a newer file still land beside the rows it may not touch`() {
        val plan = SpotSeedPlan.upserts(
            listOf(spot("a"), spot("b")),
            version = 9,
            existing = listOf(existing("a", 3, edited = true)),
        )
        assertEquals(listOf("b"), plan.map { it.spot.id })
    }

    @Test
    fun `a file with no version installs new spots at version zero`() {
        val plan = SpotSeedPlan.upserts(listOf(spot("a")), version = null, existing = emptyList())
        assertEquals(0, plan.single().seedVersion)
    }

    @Test
    fun `a row the community has spoken about is not rewritten by a seed re-run`() {
        // §12: the app shows the newest record per id, preferring the rider's
        // own, then friends', then anyone's. Once applyWinner has written a
        // record's values into the row, a seed re-run -- which happens on
        // every install and upgrade -- would put OpenStreetMap's stale copy
        // back over the top of it, silently, at the moment the rider updated
        // the APK. The park's own opening hours would revert to none.
        val plan = SpotSeedPlan.upserts(
            incoming = listOf(spot("osm:way:1")),
            version = 3,
            existing = listOf(
                SpotSeedPlan.Existing(
                    id = "osm:way:1",
                    seedVersion = 2,
                    editedLocally = false,
                    hasRecord = true,
                ),
            ),
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun `a row nobody has published about is still re-asserted`() {
        val plan = SpotSeedPlan.upserts(
            incoming = listOf(spot("osm:way:1")),
            version = 3,
            existing = listOf(
                SpotSeedPlan.Existing(
                    id = "osm:way:1",
                    seedVersion = 2,
                    editedLocally = false,
                    hasRecord = false,
                ),
            ),
        )
        assertEquals(1, plan.size)
    }
}
