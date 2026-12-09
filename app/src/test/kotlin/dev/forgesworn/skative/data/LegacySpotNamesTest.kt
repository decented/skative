package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.Spot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacySpotNamesTest {

    private var minted = 0
    private val mint = { "new-${++minted}" }

    @Test
    fun `a session that named a spot but has no spot id gets one`() {
        val fixes = LegacySpotNames.plan(
            sessions = listOf(LegacySpotNames.Session("s1", "The bank behind Tesco", null)),
            existing = emptyList(),
            mintId = mint,
        )
        val fix = fixes.single()
        assertEquals("s1", fix.sessionId)
        assertEquals("new-1", fix.spotId)
        assertEquals("The bank behind Tesco", fix.newSpot?.name)
    }

    @Test
    fun `a spot made from a free-text name is the rider's own street spot with no location`() {
        val spot = LegacySpotNames.plan(
            listOf(LegacySpotNames.Session("s1", "The bank", null)),
            emptyList(),
            mint,
        ).single().newSpot!!
        assertEquals("street", spot.kind)
        assertEquals("user", spot.source)
        assertNull(spot.geohash)
        assertTrue(spot.sports.isEmpty())
    }

    @Test
    fun `a session that already has a spot id is left alone`() {
        assertEquals(
            emptyList(),
            LegacySpotNames.plan(listOf(LegacySpotNames.Session("s1", "The bank", "spot-1")), emptyList(), mint),
        )
    }

    @Test
    fun `a session with no spot name is left alone`() {
        assertEquals(emptyList(), LegacySpotNames.plan(listOf(LegacySpotNames.Session("s1", "  ", null)), emptyList(), mint))
    }

    @Test
    fun `an existing spot of that name is reused rather than duplicated`() {
        val fixes = LegacySpotNames.plan(
            listOf(LegacySpotNames.Session("s1", "the bank", null)),
            listOf(Spot(id = "spot-1", name = "The Bank")),
            mint,
        )
        assertEquals("spot-1", fixes.single().spotId)
        assertNull(fixes.single().newSpot)
    }

    @Test
    fun `two sessions at the same named spot share one new spot`() {
        val fixes = LegacySpotNames.plan(
            listOf(
                LegacySpotNames.Session("s1", "The bank", null),
                LegacySpotNames.Session("s2", "the bank ", null),
            ),
            emptyList(),
            mint,
        )
        assertEquals(listOf("new-1", "new-1"), fixes.map { it.spotId })
        assertEquals(1, fixes.count { it.newSpot != null })
    }
}
