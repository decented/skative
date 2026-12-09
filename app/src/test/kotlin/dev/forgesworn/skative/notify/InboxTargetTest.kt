package dev.forgesworn.skative.notify

import dev.forgesworn.skative.ui.nav.SkativeDestinations
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.route
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** Where each notification's tap goes (§25d): a game opens the game, offers and vouches open Friends, a suggestion the Bag. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class InboxTargetTest {

    @Test
    fun `each target is the route the plan names, tabs flagged as tabs`() {
        assertEquals(InboxTarget.Destination("game/g%201", tab = false), InboxTarget.Game("g 1").destination())
        assertEquals(InboxTarget.Destination(SkativeDestinations.FRIENDS, tab = true), InboxTarget.Friends.destination())
        assertEquals(InboxTarget.Destination(SkativeDestinations.BAG, tab = true), InboxTarget.Bag.destination())
    }

    @Test
    fun `every target a posted notification carries still decodes to the same place`() {
        // Navigation overhaul: the Bag became rows and the player gained a row
        // argument; a notification posted before that still lands where it said.
        listOf(InboxTarget.Game("g 1"), InboxTarget.Friends, InboxTarget.Bag).forEach { target ->
            assertEquals(target, InboxTarget.decode(target.encode()))
        }
        assertEquals("bag", SkativeDestinations.BAG)
        assertEquals(null, InboxTarget.decode("player:recent"))
        // The wire forms of 0.4.3's notifications, verbatim.
        assertEquals(InboxTarget.Friends, InboxTarget.decode("friends"))
        assertEquals(InboxTarget.Bag, InboxTarget.decode("bag"))
        assertEquals(InboxTarget.Game("g1"), InboxTarget.decode("game:g1"))
        // Offers and vouches still land on the Friends tab, which still holds them:
        // the feed moving to a tab of its own did not move them.
        assertEquals(SkativeDestinations.FRIENDS, InboxTarget.Friends.destination().route)
        assertEquals(null, InboxTarget.decode("feed"))
    }

    @Test
    fun `a friend's clip opens the Feed origin at that clip, by its address`() {
        val address = "30580:${"a".repeat(64)}:claim-1"
        val target = InboxTarget.FriendClip(address)
        assertEquals("clip:$address", target.encode())
        assertEquals(target, InboxTarget.decode(target.encode()))

        val destination = target.destination()
        assertEquals(false, destination.tab)
        // The Feed origin with no chip and no row: the player opens on the day
        // row that holds the clip, or on the clip alone (navigation overhaul §3).
        assertEquals(PlayerDeck.friends(address).route(), destination.route)
        assertEquals("player/feed/ALL?start=" + android.net.Uri.encode(address), destination.route)
    }

    @Test
    fun `a clip target must name a claim, because the player is opened on it`() {
        assertEquals(null, InboxTarget.decode("clip:"))
        assertEquals(null, InboxTarget.decode("clip:not-an-address"))
        assertEquals(null, InboxTarget.decode("clip:31922:${"a".repeat(64)}:an-event"))
    }

    @Test
    fun `a clip tap with no owner is dropped, because any app can send the launcher an extra`() {
        val clip = InboxTarget.FriendClip("30580:${"a".repeat(64)}:kickflip").encode()
        assertEquals(null, InboxTarget.admit(clip, owner = null))
        assertEquals(null, InboxTarget.admit(clip, owner = " "))
        assertEquals(InboxTarget.decode(clip), InboxTarget.admit(clip, owner = "b".repeat(64)))
    }

    @Test
    fun `the rider's own places still open from a tap that names nobody`() {
        listOf(InboxTarget.Game("g 1"), InboxTarget.Friends, InboxTarget.Bag).forEach { target ->
            assertEquals(target, InboxTarget.admit(target.encode(), owner = null))
        }
        assertEquals(null, InboxTarget.admit("nonsense", owner = "b".repeat(64)))
        assertEquals(null, InboxTarget.admit(null, owner = "b".repeat(64)))
    }
}
