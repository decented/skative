package dev.forgesworn.skative.data.db

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** A friend's train tagged with a brand is on that brand's page (§15, §17). */
class RemoteTrainBrandTest : RoomTest() {

    private val friend = "b".repeat(64)

    private fun train(id: String, author: String, brands: String) = RemoteTrainEntity(
        id = id,
        authorPubkey = author,
        title = "Ada · ollie",
        sports = "skate",
        clipUrl = "https://blossom.example/$id",
        clipHash = "c".repeat(64),
        imageUrl = null,
        contentKeyHex = "d".repeat(64),
        chunkSize = null,
        durationSeconds = null,
        brandIds = brands,
        eventJson = "{}",
        createdAt = 1,
        receivedAt = 1,
    )

    @Test
    fun `a friend's train is on its brand's page, and on no other`() = runBlocking {
        db.friendDao().upsert(FriendEntity(pubkey = friend, name = "Ada", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        db.remoteTrainDao().upsert(train("t1", friend, "brand:isle,brand:other"))
        db.remoteTrainDao().upsert(train("t2", friend, "brand:isle-supply"))
        db.remoteTrainDao().upsert(train("t3", "e".repeat(64), "brand:isle"))

        val tagged = db.remoteTrainDao().observeTaggedWithBrand("brand:isle").first()
        assertEquals(listOf("t1"), tagged.map { it.id }, "exact id only, and friends only")
    }

    @Test
    fun `a removed friend's train leaves the brand page`() = runBlocking {
        db.friendDao().upsert(FriendEntity(pubkey = friend, name = "Ada", nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        db.remoteTrainDao().upsert(train("t1", friend, "brand:isle"))
        db.friendDao().markRemoved(friend, at = 5)

        assertEquals(emptyList(), db.remoteTrainDao().observeTaggedWithBrand("brand:isle").first())
    }
}
