package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a friend's wrapped video may put in the Friends feed (§15, §35 item 2). */
class FriendTrainsTest {

    private val author = "A".repeat(64)
    private val blob = "c".repeat(64)
    private val key = "d".repeat(64)

    private fun rumor(
        url: String = "https://blossom.example/$blob",
        sha256: String = blob,
        hashtags: List<String> = listOf("skative", "skateboarding", Publisher.TRAIN_HASHTAG),
        content: String = ClipCrypto.ClipKey(blobHash = blob, keyHex = key).toJson().toString(),
        kind: Int = Nip71Video.KIND_NORMAL,
    ) = UnsignedEvent(
        kind = kind,
        createdAt = 1_700_000_000,
        tags = Nip71Video(
            kind = kind,
            title = "Ada · ollie, Cass · kickflip",
            variants = listOf(
                Nip71Video.Imeta(url = url, mimeType = "video/mp4", sha256 = sha256, image = "https://blossom.example/sticker"),
            ),
            hashtags = hashtags,
        ).toTags(),
        content = content,
    )

    @Test
    fun `a train rumor becomes a row keyed by author and blob`() {
        val row = assertNotNull(FriendTrains.toRow(rumor(), author, receivedAt = 5))
        assertEquals("${author.lowercase()}:$blob", row.id)
        assertEquals(author.lowercase(), row.authorPubkey)
        assertEquals("Ada · ollie, Cass · kickflip", row.title)
        assertEquals("skate", row.sports)
        assertEquals(key, row.contentKeyHex)
        assertEquals("https://blossom.example/sticker", row.imageUrl)
    }

    @Test
    fun `an old app rejects a train withdrawal harmlessly because it has no content key`() {
        val withdrawal = FriendTrains.withdrawal(blob, 21, 12)
        assertEquals(blob, FriendTrains.parseWithdrawal(withdrawal))
        assertNull(FriendTrains.toRow(withdrawal, author, 15))
    }

    @Test
    fun `a short video is a train too`() {
        assertNotNull(FriendTrains.toRow(rumor(kind = Nip71Video.KIND_SHORT), author, 5))
    }

    @Test
    fun `a video that does not say it is a train is not guessed at`() {
        assertNull(FriendTrains.toRow(rumor(hashtags = listOf("skative")), author, 5))
    }

    @Test
    fun `a video with no key is not shown`() {
        assertNull(FriendTrains.toRow(rumor(content = ""), author, 5))
    }

    @Test
    fun `a key for some other blob does not open this one`() {
        assertNull(FriendTrains.toRow(rumor(sha256 = "e".repeat(64)), author, 5))
    }

    @Test
    fun `a url in the clear is refused`() {
        assertNull(FriendTrains.toRow(rumor(url = "http://blossom.example/$blob"), author, 5))
        assertNull(FriendTrains.toRow(rumor(url = "file:///data/data/x"), author, 5))
    }

    @Test
    fun `a train's feed address can never be read as a claim's`() {
        val row = assertNotNull(FriendTrains.toRow(rumor(), author, 5))
        val item = FriendTrains.toFeedItem(row)
        assertTrue(item.isTrain)
        assertNull(dev.forgesworn.skative.protocol.SkativeClaim.parseAddress(item.address))
        assertEquals(row.id, FriendTrains.idOf(item.address))
        assertNull(FriendTrains.idOf("30580:$author:claim-1"))
    }
}
