package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SpotMergeTest {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)
    private val otherFriend = "c".repeat(64)
    private val stranger = "d".repeat(64)

    private fun record(author: String, createdAt: Long, name: String) = SpotRecord(
        spot = Spot(id = "osm:way:1", name = name, kind = "park"),
        author = author,
        createdAt = createdAt,
    )

    private val owner = "e".repeat(64)

    @Test
    fun `a verified owner's record beats the rider's own`() {
        val resolved = SpotMerge.resolve(
            listOf(record(me, 300, "my name"), record(owner, 100, "the owner's name")),
            self = me,
            friends = setOf(friend),
            verifiedOwners = setOf(owner),
        )
        assertEquals("the owner's name", resolved.winner?.spot?.name)
        assertEquals(SpotAuthorTier.OWNER, resolved.winner?.tier)
    }

    @Test
    fun `a verified owner beats a friend and a stranger too`() {
        val resolved = SpotMerge.resolve(
            listOf(record(friend, 400, "friend"), record(stranger, 500, "stranger"), record(owner, 100, "owner")),
            self = me,
            friends = setOf(friend),
            verifiedOwners = setOf(owner),
        )
        assertEquals("owner", resolved.winner?.spot?.name)
    }

    @Test
    fun `an unverified claimant is just another stranger`() {
        val resolved = SpotMerge.resolve(
            listOf(record(me, 100, "my name"), record(owner, 300, "the claimant's name")),
            self = me,
            friends = emptySet(),
            verifiedOwners = emptySet(),
        )
        assertEquals("my name", resolved.winner?.spot?.name)
    }

    @Test
    fun `the newest of two verified owners wins, as within any other tier`() {
        val secondOwner = "f".repeat(64)
        val resolved = SpotMerge.resolve(
            listOf(record(owner, 100, "older"), record(secondOwner, 200, "newer")),
            self = me,
            friends = emptySet(),
            verifiedOwners = setOf(owner, secondOwner),
        )
        assertEquals("newer", resolved.winner?.spot?.name)
    }

    @Test
    fun `the rider's own record wins even when a friend's is newer`() {
        val resolved = SpotMerge.resolve(
            listOf(record(friend, 200, "friend's name"), record(me, 100, "my name")),
            self = me,
            friends = setOf(friend),
        )
        assertEquals("my name", resolved.winner?.spot?.name)
    }

    @Test
    fun `a friend's record wins over a stranger's newer one`() {
        val resolved = SpotMerge.resolve(
            listOf(record(stranger, 300, "stranger"), record(friend, 100, "friend")),
            self = me,
            friends = setOf(friend),
        )
        assertEquals("friend", resolved.winner?.spot?.name)
    }

    @Test
    fun `the newest wins inside a tier`() {
        val resolved = SpotMerge.resolve(
            listOf(record(friend, 100, "older"), record(otherFriend, 200, "newer")),
            self = me,
            friends = setOf(friend, otherFriend),
        )
        assertEquals("newer", resolved.winner?.spot?.name)
    }

    @Test
    fun `a stranger's record is still shown when there is nothing else`() {
        val resolved = SpotMerge.resolve(listOf(record(stranger, 1, "only one")), self = me, friends = emptySet())
        assertEquals("only one", resolved.winner?.spot?.name)
    }

    @Test
    fun `history is every record, newest first, whoever wrote it`() {
        val resolved = SpotMerge.resolve(
            listOf(record(stranger, 300, "third"), record(me, 100, "first"), record(friend, 200, "second")),
            self = me,
            friends = setOf(friend),
        )
        assertEquals(listOf("third", "second", "first"), resolved.history.map { it.spot.name })
    }

    @Test
    fun `one author gets one record, the newest, because 30581 is addressable`() {
        val resolved = SpotMerge.resolve(
            listOf(record(friend, 100, "old"), record(friend, 200, "new")),
            self = me,
            friends = setOf(friend),
        )
        assertEquals(listOf("new"), resolved.history.map { it.spot.name })
    }

    @Test
    fun `no records at all resolves to nothing`() {
        val resolved = SpotMerge.resolve(emptyList(), self = me, friends = emptySet())
        assertNull(resolved.winner)
        assertEquals(emptyList(), resolved.history)
    }

    @Test
    fun `the author's tier is exposed so the screen can say whose record it is`() {
        val resolved = SpotMerge.resolve(
            listOf(record(me, 100, "mine"), record(friend, 200, "theirs")),
            self = me,
            friends = setOf(friend),
        )
        assertEquals(SpotAuthorTier.SELF, resolved.winner?.tier)
        assertEquals(SpotAuthorTier.FRIEND, resolved.history.first { it.author == friend }.tier)
    }

    @Test
    fun `pubkey case does not decide who the rider is`() {
        val resolved = SpotMerge.resolve(
            listOf(record(me.uppercase(), 1, "mine")),
            self = me,
            friends = emptySet(),
        )
        assertEquals(SpotAuthorTier.SELF, resolved.winner?.tier)
    }
}
