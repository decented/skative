package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A mute list a rider can grow without breaking their own feed (§14).
 *
 * SQLite binds one host variable per element of an `IN` list and refuses past
 * its limit, so the `NOT IN (:muted)` on the feed page was an exception
 * waiting for whoever muted enough strangers to find it -- which is to say,
 * for the rider who was relying on it most. Past [FeedMutes.IN_LIMIT] the
 * overflow is filtered off the page instead.
 */
class FeedMutesTest {

    @Test
    fun `an empty mute list is still a valid IN clause`() {
        val split = FeedMutes.split(emptySet())

        assertEquals(listOf(""), split.inQuery, "IN () is not SQL; one impossible pubkey is")
        assertTrue(split.overflow.isEmpty())
    }

    @Test
    fun `a mute list the query can hold goes to the query whole`() {
        val muted = (1..10).map { pubkey(it) }.toSet()

        val split = FeedMutes.split(muted)

        assertEquals(10, split.inQuery.size)
        assertTrue(split.overflow.isEmpty(), "nothing has to be filtered in memory yet")
    }

    @Test
    fun `past the limit the query takes what it can and the page filters the rest`() {
        val muted = (1..FeedMutes.IN_LIMIT + 50).map { pubkey(it) }.toSet()

        val split = FeedMutes.split(muted)

        assertEquals(FeedMutes.IN_LIMIT, split.inQuery.size)
        assertEquals(50, split.overflow.size)
        assertEquals(
            muted.map { it.lowercase() }.toSet(),
            split.inQuery.toSet() + split.overflow,
            "every muted author is still excluded, one way or the other",
        )
    }

    @Test
    fun `a pubkey written in capitals still matches the rows`() {
        val split = FeedMutes.split(setOf("AB".repeat(32)))

        assertEquals(listOf("ab".repeat(32)), split.inQuery)
    }

    /**
     * [FeedMutes.hiding]: the rider's own clips stay out of their own
     * Everyone feed (§33/§35), folded into the same mute machinery a muted
     * stranger already goes through.
     */
    @Test
    fun `the rider's own pubkey is folded into the mute set`() {
        val me = pubkey(1)
        val muted = setOf(pubkey(2))

        assertEquals(setOf(pubkey(1), pubkey(2)), FeedMutes.hiding(me, muted))
    }

    @Test
    fun `the rider's own pubkey is lower-cased like every other one`() {
        val hidden = FeedMutes.hiding("AB".repeat(32), emptySet())

        assertEquals(setOf("ab".repeat(32)), hidden)
    }

    @Test
    fun `a blank identity -- not yet loaded -- hides nothing extra`() {
        val muted = setOf(pubkey(2))

        assertEquals(muted, FeedMutes.hiding("", muted))
    }

    private fun pubkey(n: Int): String = n.toString(16).padStart(64, '0')
}
