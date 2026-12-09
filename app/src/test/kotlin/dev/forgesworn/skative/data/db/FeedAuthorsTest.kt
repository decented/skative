package dev.forgesworn.skative.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Who this device is willing to name to a relay (§14, §17).
 *
 * `remote_claims` used to hold only the rider and their friends. Since §14 it
 * also holds strangers: opening a clip from the Everyone feed fetches the kind
 * 30580 behind it, so the rider can read the claim and vouch for it. That row
 * is useful and it is also a record of a tap.
 *
 * The danger is one query away. The sponsorship subscription asks the relays
 * about the authors in this table, by `#p`, on every launch -- so a stranger's
 * row would tell every relay the phone connects to exactly whose clip the
 * rider once opened, indefinitely and without them ever having chosen it.
 *
 * An allow-list is the only shape that cannot leak. A deny-list has to be
 * remembered every time somebody opens a new door into the table.
 */
class FeedAuthorsTest : RoomTest() {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)
    private val exFriend = "c".repeat(64)
    private val stranger = "d".repeat(64)

    private fun claim(author: String, createdAt: Long) = RemoteClaimEntity(
        address = "30580:$author:claim-$createdAt",
        authorPubkey = author,
        claimId = "claim-$createdAt",
        eventId = null,
        eventJson = "{}",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "",
        label = "Ollie",
        performed = null,
        caption = "",
        visibility = "public",
        clipHash = null,
        clipUrl = null,
        imageUrl = null,
        contentHash = "h",
        contentKeyHex = null,
        chunkSize = null,
        createdAt = createdAt,
        receivedAt = createdAt,
    )

    private fun friendRow(pubkey: String, removedAt: Long?) = FriendEntity(
        pubkey = pubkey,
        name = null,
        nip05 = null,
        addedAt = 1,
        source = "QR",
        sharedSecret = null,
        removedAt = removedAt,
    )

    private suspend fun seed() {
        db.friendDao().upsert(friendRow(friend, removedAt = null))
        db.friendDao().upsert(friendRow(exFriend, removedAt = 2))
        db.remoteClaimDao().upsert(claim(me, 100))
        db.remoteClaimDao().upsert(claim(friend, 300))
        db.remoteClaimDao().upsert(claim(exFriend, 400))
        db.remoteClaimDao().upsert(claim(stranger, 500))
    }

    @Test
    fun `the authors worth asking about are the rider and their friends, nobody else`() = runTest {
        seed()

        val authors = db.remoteClaimDao().feedAuthors(me = me, limit = 50)

        assertEquals(listOf(friend, me), authors, "newest clip first, and an allow-list of two")
        assertFalse(stranger in authors, "a stranger whose clip the rider merely opened is not asked about")
        assertFalse(exFriend in authors, "nor is somebody the rider has removed")
    }

    @Test
    fun `one author with many clips is one pubkey in the filter`() = runTest {
        seed()
        db.remoteClaimDao().upsert(claim(friend, 600))

        assertEquals(1, db.remoteClaimDao().feedAuthors(me = me, limit = 50).count { it == friend })
    }

    @Test
    fun `a stranger's cached claim does not appear in the spot screen's friends list`() = runTest {
        db.friendDao().upsert(friendRow(friend, removedAt = null))
        db.friendDao().upsert(friendRow(exFriend, removedAt = 2))
        listOf(me, friend, exFriend, stranger).forEachIndexed { index, author ->
            db.remoteClaimDao().upsert(
                claim(author, 100L + index).copy(geohash = "gcpuv", spotId = "flo-derby"),
            )
        }

        val near = db.remoteClaimDao().observeNear("gcpuv", me = me).first().map { it.authorPubkey }
        val atSpot = db.remoteClaimDao().observeAtSpot("flo-derby", me = me).first().map { it.authorPubkey }

        assertEquals(setOf(me, friend), near.toSet(), "the spot screen renders these under a friends heading")
        assertEquals(setOf(me, friend), atSpot.toSet())
        assertFalse(stranger in near, "opening one clip in the Everyone feed does not make somebody a friend")
        assertFalse(exFriend in atSpot, "a removed friend's clips are kept but not shown")
    }

    @Test
    fun `a stranger's profile page shows none of their cached clips`() = runTest {
        seed()

        val theirs = db.remoteClaimDao().observeByAuthor(stranger, me = me).first()
        val friends = db.remoteClaimDao().observeByAuthor(friend, me = me).first()
        val mine = db.remoteClaimDao().observeByAuthor(me, me = me).first()

        assertTrue(theirs.isEmpty())
        assertEquals(1, friends.size)
        assertEquals(1, mine.size)
    }

    @Test
    fun `closing the open feed forgets the strangers and keeps the rider's own people`() = runTest {
        seed()

        db.remoteClaimDao().deleteStrangers(me)

        val left = db.remoteClaimDao().all().map { it.authorPubkey }.toSet()
        assertTrue(me in left, "the rider's own claims are not the feed's to drop")
        assertTrue(friend in left, "a friend's row holds the content key for their clip, which arrives once")
        assertTrue(exFriend in left, "a removed friend's clips are why the friend row is a tombstone")
        assertFalse(stranger in left)
    }
}
