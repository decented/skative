package dev.forgesworn.skative.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Friends feed's own query, on a real database (decisions-v0.2 §33/§35):
 * a friend's clips, never the rider's own.
 *
 * §33 decided this in the rider's favour before it was checked against the
 * code: the feed answers "what have other riders done?", and the rider's own
 * clips already live in the Bag, the Timeline and their sessions -- seeing
 * them a second time here would only push a friend who rides less off the
 * screen. The 2026-09-23 review found the query did the opposite,
 * deliberately admitting `authorPubkey = :me`.
 */
class RemoteClaimFeedTest : RoomTest() {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)
    private val strangerMirroredFromTheEveryoneFeed = "c".repeat(64)

    private fun claim(author: String, id: String) = RemoteClaimEntity(
        address = "30580:$author:$id",
        authorPubkey = author,
        claimId = id,
        eventId = null,
        eventJson = "{}",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "",
        label = "Ollie",
        performed = null,
        caption = "",
        visibility = "friends",
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "hash-$id",
        contentKeyHex = null,
        chunkSize = null,
        createdAt = 1_788_000_000,
        receivedAt = 1_788_000_000,
    )

    @Test
    fun `a friend's clip is in the feed`() = runTest {
        db.friendDao().upsert(FriendEntity(pubkey = friend, name = "Sam", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        db.remoteClaimDao().upsert(claim(friend, "friend-clip"))

        val feed = db.remoteClaimDao().observeFeed().first()

        assertEquals(listOf(friend), feed.map { it.authorPubkey })
    }

    @Test
    fun `the rider's own mirrored clip stays out of their own feed`() = runTest {
        db.friendDao().upsert(FriendEntity(pubkey = friend, name = "Sam", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        db.remoteClaimDao().upsert(claim(friend, "friend-clip"))
        // §14: a stranger's Public claim mirrors into this same table when
        // it is opened from the Everyone feed, and so -- by the same
        // mechanism -- can the rider's own, if it round-trips back off a
        // relay.
        db.remoteClaimDao().upsert(claim(me, "my-clip"))

        val feed = db.remoteClaimDao().observeFeed().first()

        assertEquals(listOf(friend), feed.map { it.authorPubkey }, "the rider's own clip should not be in their own feed")
    }

    @Test
    fun `a stranger's cached clip is not in the feed either`() = runTest {
        db.remoteClaimDao().upsert(claim(strangerMirroredFromTheEveryoneFeed, "stranger-clip"))

        val feed = db.remoteClaimDao().observeFeed().first()

        assertTrue(feed.isEmpty())
    }

    @Test
    fun `a removed friend's clip is still hidden`() = runTest {
        db.friendDao().upsert(
            FriendEntity(pubkey = friend, name = "Sam", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null, removedAt = 1_788_000_500),
        )
        db.remoteClaimDao().upsert(claim(friend, "friend-clip"))

        val feed = db.remoteClaimDao().observeFeed().first()

        assertTrue(feed.isEmpty())
    }
    @Test
    fun `contacts allowlist replaces legacy friend rows on every friend surface`() = runTest {
        db.friendDao().upsert(FriendEntity(pubkey = strangerMirroredFromTheEveryoneFeed, name = "Old contact", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        db.remoteClaimDao().upsert(claim(friend, "new-contact").copy(spotId = "park", geohash = "gcpvj", brandIds = "brand"))
        db.remoteClaimDao().upsert(claim(strangerMirroredFromTheEveryoneFeed, "old-contact").copy(spotId = "park", geohash = "gcpvj", brandIds = "brand"))
        val keys = listOf(friend)
        assertEquals(listOf(friend), db.remoteClaimDao().observeFeedForContacts(keys).first().map { it.authorPubkey })
        assertEquals(listOf(friend), db.remoteClaimDao().observeAtSpotForContacts(keys, "park", me).first().map { it.authorPubkey })
        assertEquals(listOf(friend), db.remoteClaimDao().observeNearForContacts(keys, "gcpvj", me).first().map { it.authorPubkey })
        assertEquals(listOf(friend), db.remoteClaimDao().observeTaggedWithBrandForContacts(keys, me, "brand").first().map { it.authorPubkey })
        assertTrue(db.remoteClaimDao().observeByAuthorForContacts(keys, strangerMirroredFromTheEveryoneFeed, me).first().isEmpty())
        assertEquals(listOf(friend), db.remoteClaimDao().feedAuthorsForContacts(keys, me, 20))
        assertTrue(db.remoteClaimDao().observeFeedForContacts(emptyList()).first().isEmpty())
    }
    @Test
    fun `clearing public cache retains former Signet contacts private decryption material`() = runTest {
        db.remoteClaimDao().upsert(claim(friend, "private").copy(contentKeyHex = "e".repeat(64)))
        db.remoteClaimDao().upsert(claim(strangerMirroredFromTheEveryoneFeed, "public"))
        db.remoteClaimDao().deleteStrangersForContacts(me, emptyList())
        assertEquals(listOf("private"), db.remoteClaimDao().all().map { it.claimId })
    }

}
