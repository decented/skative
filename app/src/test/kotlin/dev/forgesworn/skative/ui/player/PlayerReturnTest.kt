package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.ui.feed.FeedChip
import dev.forgesworn.skative.ui.home.BagReturn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Coming back from the player to the clip (navigation overhaul §5): each
 * origin that scrolls back hears where the player was left, under its own key.
 */
class PlayerReturnTest {

    @Test
    fun `a Bag player hands the Bag its sport, row and clip, as it always did`() {
        val (key, value) = PlayerReturn.handBack(PlayerDeck.bag("skate", "sketchy", "c1"), "sketchy", "c2")!!
        assertEquals(PlayerReturn.BAG_KEY, key)
        assertEquals("bag_return", key, "the key a saved back stack already holds")
        assertEquals(BagReturn("skate", "sketchy", "c2"), BagReturn.decode(value))
    }

    @Test
    fun `a Feed or Everyone player hands the Feed tab the day row and the clip`() {
        val feed = PlayerReturn.handBack(PlayerDeck.feed(FeedChip.BAILS, "day:2026-10-08", "a1"), "day:2026-10-07", "a9")!!
        assertEquals(PlayerReturn.FEED_KEY, feed.first)
        assertEquals(PlayerReturn(DeckKind.FEED, "day:2026-10-07", "a9"), PlayerReturn.decode(feed.second))

        val everyone = PlayerReturn.handBack(PlayerDeck.everyone("ALL", "e1", "day:2026-10-08", 60), "day:2026-10-08", "e2")!!
        assertEquals(PlayerReturn.FEED_KEY, everyone.first)
        assertEquals(PlayerReturn(DeckKind.EVERYONE, "day:2026-10-08", "e2"), PlayerReturn.decode(everyone.second))
    }

    @Test
    fun `a Timeline player hands the Timeline the session row and the clip`() {
        val (key, value) = PlayerReturn.handBack(PlayerDeck.timeline("skate,bmx", "session:s1", "a1"), "session:s2", "b2")!!
        assertEquals(PlayerReturn.TIMELINE_KEY, key)
        assertEquals(PlayerReturn(DeckKind.TIMELINE, "session:s2", "b2"), PlayerReturn.decode(value))
    }

    @Test
    fun `origins with no row to come back to hand nothing back`() {
        assertNull(PlayerReturn.handBack(PlayerDeck.clip("c1"), "clip", "c1"))
        assertNull(PlayerReturn.handBack(PlayerDeck.friendsOf("a".repeat(64), "x"), "recent", "x"))
        assertNull(PlayerReturn.handBack(PlayerDeck.variant("kickflip|flat|", "c1"), "variant", "c1"))
    }

    @Test
    fun `a garbled value is no return at all`() {
        assertNull(PlayerReturn.decode(null))
        assertNull(PlayerReturn.decode("feed\nday:2026-10-08"))
        assertNull(PlayerReturn.decode("nonsense\nday\nclip"))
        assertNull(PlayerReturn.decode("feed\n \nclip"))
    }
}
