package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which list the spot screen's "friends' clips" section shows, and whether
 * the label can honestly say "at this spot" or only "near here".
 *
 * A claim only ever carries a spot id when it is Friends tier, or Public with
 * the rider's opt-in (decisions v0.2 §4, extended); everything else that ever
 * reached the spot screen matched on the 5 km geohash prefix instead. This is
 * pure so the rule can be checked without a database or a spot.
 */
class FriendsAtSpotTest {

    private fun remote(address: String) = RemoteClaim(
        address = address,
        authorPubkey = "a".repeat(64),
        claimId = address,
        label = "Kickflip",
        trickId = "kickflip",
        sport = "skate",
        performed = "2026-09-06",
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "h".repeat(64),
        contentKeyHex = null,
        createdAt = 1,
    )

    @Test
    fun `a precise spot-id match wins over a geohash-only nearby match`() {
        val precise = listOf(remote("precise-1"))
        val nearby = listOf(remote("nearby-1"))

        val result = FriendsAtSpot.choose(bySpotId = precise, nearby = nearby)

        assertEquals(precise, result.claims)
        assertTrue(result.matchedBySpotId)
    }

    @Test
    fun `falls back to the geohash-prefix match when nobody's claim named the spot`() {
        val nearby = listOf(remote("nearby-1"))

        val result = FriendsAtSpot.choose(bySpotId = emptyList(), nearby = nearby)

        assertEquals(nearby, result.claims)
        assertFalse(result.matchedBySpotId)
    }

    @Test
    fun `both empty is still a fallback, not a precise empty match`() {
        val result = FriendsAtSpot.choose(bySpotId = emptyList(), nearby = emptyList())

        assertEquals(emptyList(), result.claims)
        assertFalse(result.matchedBySpotId)
    }
}
