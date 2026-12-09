package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.data.db.RsvpEntity
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.FriendSource
import kotlin.test.Test
import kotlin.test.assertEquals

/** "Which friends are going" on an event's detail (§35 session 3, review). */
class FriendsGoingTest {

    private fun friend(pubkey: String, name: String) = Friend(
        pubkey = pubkey,
        name = name,
        addedAt = 1L,
        source = FriendSource.QR,
    )

    private fun rsvp(pubkey: String, status: String) = RsvpEntity(
        eventAddress = "31922:host:jam",
        authorPubkey = pubkey,
        identifier = "jam",
        status = status,
        createdAt = 1L,
    )

    @Test
    fun `only the friends who answered going come back`() {
        val ada = friend("a".repeat(64), "Ada")
        val bo = friend("b".repeat(64), "Bo")
        val rsvps = listOf(rsvp(ada.pubkey, "accepted"), rsvp(bo.pubkey, "declined"))

        assertEquals(listOf(ada), friendsGoing(listOf(ada, bo), rsvps))
    }

    @Test
    fun `a stranger's going RSVP names nobody, since they are not a friend`() {
        val ada = friend("a".repeat(64), "Ada")
        val stranger = rsvp("c".repeat(64), "accepted")

        assertEquals(emptyList(), friendsGoing(listOf(ada), listOf(stranger)))
    }

    @Test
    fun `matching is case-insensitive on the pubkey`() {
        val ada = friend("a".repeat(64), "Ada")
        val rsvps = listOf(rsvp(ada.pubkey.uppercase(), "accepted"))

        assertEquals(listOf(ada), friendsGoing(listOf(ada), rsvps))
    }

    @Test
    fun `no RSVPs is no friends going`() {
        assertEquals(emptyList(), friendsGoing(listOf(friend("a".repeat(64), "Ada")), emptyList()))
    }
}
