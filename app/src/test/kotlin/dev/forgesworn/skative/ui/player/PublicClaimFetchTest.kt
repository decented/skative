package dev.forgesworn.skative.ui.player

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When the player may ask the relays for a claim the device does not hold
 * (navigation overhaul review, P2-3): a friend's always, a stranger's only
 * while the open feed is open -- "View claim" is only reachable from there.
 */
class PublicClaimFetchTest {

    private val friend = "a".repeat(64)
    private val stranger = "c".repeat(64)
    private val asked = mutableListOf<String>()
    private val isFriend: suspend (String) -> Boolean = { author -> asked += author; author == friend }

    @Test
    fun `a stranger's claim is not fetched while the feed is closed`() = runTest {
        assertFalse(PublicClaimFetch.allowed("30580:$stranger:kickflip", feedOpen = false, isFriend))
    }

    @Test
    fun `a friend's claim is fetched whatever the feed says`() = runTest {
        assertTrue(PublicClaimFetch.allowed("30580:$friend:kickflip", feedOpen = false, isFriend))
        // The address's own case does not decide it: the author is compared normalised.
        assertTrue(PublicClaimFetch.allowed("30580:${friend.uppercase()}:kickflip", feedOpen = false, isFriend))
        assertEquals(listOf(friend, friend), asked)
    }

    @Test
    fun `the open feed's View claim still fetches a stranger's claim`() = runTest {
        assertTrue(PublicClaimFetch.allowed("30580:$stranger:kickflip", feedOpen = true, isFriend))
    }

    @Test
    fun `an address that is not a claim is never fetched, open feed or not`() = runTest {
        assertFalse(PublicClaimFetch.allowed("not-an-address", feedOpen = true, isFriend))
        assertFalse(PublicClaimFetch.allowed("31922:$friend:an-event", feedOpen = true, isFriend))
        assertFalse(PublicClaimFetch.allowed("30580:short:kickflip", feedOpen = true, isFriend))
    }
}
