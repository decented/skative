package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.data.db.TrainEntity
import dev.forgesworn.skative.protocol.TrainSegments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure half of §42's sender. */
class TrainOffersTest {

    private fun segment(start: Long, end: Long, rider: String? = null, trick: String = "ollie") =
        TrainSegment(id = "s$start", trainId = "t", startMs = start, endMs = end, riderPubkey = rider, trickId = trick, contextId = "flat")

    @Test
    fun `a segment's range is measured in the clip, clamped to it`() {
        assertEquals(TrainSegments.Span(4_000, 8_000), TrainOffers.rangeInClip(segment(5_000, 9_000), 1_000, 8_000))
        assertEquals(TrainSegments.Span(0, 500), TrainOffers.rangeInClip(segment(500, 1_500), 1_000, 8_000))
        assertNull(TrainOffers.rangeInClip(segment(0, 900), 1_000, 8_000), "nothing of it is in the clip")
    }

    @Test
    fun `a friend with no name of their own is not named by key`() {
        val friend = Friend(pubkey = "b".repeat(64), name = null, nip05 = null, addedAt = 1, source = FriendSource.QR, localName = "My mate")
        assertEquals(TrainOffers.FRIEND_FALLBACK, TrainOffers.chapterName(friend))
        assertEquals("bo@example.com", TrainOffers.chapterName(friend.copy(nip05 = "bo@example.com")))
        assertEquals("Bo", TrainOffers.chapterName(friend.copy(name = "Bo")))
        assertEquals(TrainOffers.FRIEND_FALLBACK, TrainOffers.chapterName(null))
    }

    @Test
    fun `an offer never records its blob over a Public train's clear one`() {
        val train = TrainEntity(
            id = "t",
            sourceVideoId = "s",
            sport = "skate",
            spotId = null,
            contextId = "flat",
            sessionId = "x",
            createdAt = 1,
        )
        assertTrue(TrainOffers.mayRecordOnTrain(train), "nothing there yet")
        assertTrue(TrainOffers.mayRecordOnTrain(train.copy(blobHash = "c".repeat(64), contentKeyHex = "d".repeat(64))))
        assertFalse(TrainOffers.mayRecordOnTrain(train.copy(blobHash = "c".repeat(64), contentKeyHex = null)))
    }

    @Test
    fun `a pre-§42 segment-only offer blob is never reused for the whole train`() {
        val train = TrainEntity(id = "t", sourceVideoId = "s", sport = "skate", spotId = null, contextId = "flat", sessionId = "x", createdAt = 1)
        val old = segment(0, 10).copy(
            offerContentKeyHex = "d".repeat(64),
            offerBlobHash = "c".repeat(64),
            offerBlobUrl = "https://b/c",
            offerClipSha256 = "segment-clip",
        )
        assertNull(TrainOffers.reusableBlob(train, listOf(old), clipSha256 = "train-clip"))
        assertEquals("c".repeat(64), TrainOffers.reusableBlob(train, listOf(old.copy(offerClipSha256 = "train-clip")), "train-clip")?.blobSha256)
    }
}

class TrainOffersReviewFixesTest {

    private fun segment(id: String, start: Long, end: Long, rider: String? = null) =
        TrainSegment(id = id, trainId = "t", startMs = start, endMs = end, riderPubkey = rider, trickId = "ollie", contextId = "flat")

    @Test
    fun `a name of only zero-width or bidi characters falls back, never an empty chapter`() {
        val friend = Friend(pubkey = "b".repeat(64), name = "​‮", nip05 = "⁦", addedAt = 1, source = FriendSource.QR)
        assertEquals(TrainOffers.FRIEND_FALLBACK, TrainOffers.chapterName(friend))
        assertNull(TrainOffers.usableName("‏ ​"))
        assertEquals("Bo", TrainOffers.usableName(" Bo​ "))
    }

    @Test
    fun `the cap keeps the offered rider's own chapter`() {
        val many = (0 until 40).map { segment("s$it", it * 100L, it * 100L + 100) }
        val own = many.last()
        val chapters = TrainOffers.chapters(many, 0, 10_000, { "x" }, keep = own)
        assertEquals(dev.forgesworn.skative.protocol.TrainChapters.MAX_CHAPTERS, chapters.size)
        assertTrue(chapters.any { it.startMs == 3_900L }, "the rider's own part survived the cap")
        assertEquals(chapters.sortedBy { it.startMs }, chapters, "still in time order")
        assertEquals(30 * 100L, chapters[30].startMs, "the rest are the earliest")
    }

    @Test
    fun `a segment outside the train clip has no range, so the offer goes segment-only`() {
        assertNull(TrainOffers.rangeInClip(segment("s", 20_000, 21_000), 1_000, 8_000))
    }
}
