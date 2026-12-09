package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.ClaimPublication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a NIP-09 deletion for a claim actually names.
 *
 * Since §14 a Public claim is two events, and the interesting failure is
 * silent: the 30580 goes and the NIP-71 video -- the one every other client
 * shows -- stays, while the rider is told it is unpublished. Every assertion
 * here exists so that cannot happen unnoticed.
 */
class UnpublishPlanTest {

    private val claimEventId = "1".repeat(64)
    private val videoEventId = "2".repeat(64)
    private val pubkey = "F".repeat(64)

    private val clipBlob = "3".repeat(64)
    private val stickerBlob = "4".repeat(64)

    private fun publication(
        eventId: String? = claimEventId,
        videoEventId: String? = null,
        videoKind: Int? = null,
        blobSha256: String? = null,
        blobUrl: String? = null,
        stickerUrl: String? = null,
    ) = ClaimPublication(
        id = "claim-1",
        visibility = "PUBLIC",
        publishedAt = 1_700_000_000_000,
        nostrEventJson = null,
        nostrEventId = eventId,
        blobSha256 = blobSha256,
        blobUrl = blobUrl,
        stickerUrl = stickerUrl,
        videoEventId = videoEventId,
        videoKind = videoKind,
    )

    @Test
    fun `the payload carries both events and the video's kind`() {
        val payload = UnpublishPlan.payload(
            "claim-1",
            publication(videoEventId = videoEventId, videoKind = 22),
        )
        val targets = UnpublishPlan.targets(payload, published = null)
        assertEquals(claimEventId, targets.eventId)
        assertEquals(videoEventId, targets.videoEventId)
        assertEquals(22, targets.videoKind)
    }

    @Test
    fun `the payload is enough on its own, because the row is gone by then`() {
        // A rider who deletes a claim outright leaves no `claims` row for the
        // outbox to read. If the payload did not carry the ids, the published
        // events would be unwithdrawable.
        val payload = UnpublishPlan.payload(
            "claim-1",
            publication(videoEventId = videoEventId, videoKind = 21),
        )
        val tags = UnpublishPlan.tags("claim-1", pubkey, UnpublishPlan.targets(payload, published = null))
        assertTrue(listOf("e", claimEventId) in tags)
        assertTrue(listOf("e", videoEventId) in tags)
    }

    @Test
    fun `a Friends claim's coordinate is not mistaken for an event id`() {
        // A Friends claim went out as gift wraps, so its stored "event id" is
        // the addressable coordinate. Only 64 hex belongs in an `e` tag.
        val payload = UnpublishPlan.payload("claim-1", publication(eventId = "30580:$pubkey:claim-1"))
        val targets = UnpublishPlan.targets(payload, published = null)
        assertNull(targets.eventId)
        assertNull(targets.videoEventId)
        val tags = UnpublishPlan.tags("claim-1", pubkey, targets)
        assertTrue(tags.none { it.firstOrNull() == "e" })
        assertTrue(tags.isEmpty(), "a Friends-only withdrawal never names its private coordinate publicly")
    }

    @Test
    fun `the deletion names the claim kind and the video kind, and nothing else`() {
        val targets = UnpublishPlan.Targets(claimEventId, videoEventId, videoKind = 22)
        val kinds = UnpublishPlan.tags("claim-1", pubkey, targets)
            .filter { it.firstOrNull() == "k" }
            .map { it[1] }
        assertEquals(listOf("30580", "22"), kinds)
    }

    @Test
    fun `a claim published before the video existed names only 30580`() {
        val targets = UnpublishPlan.targets(
            UnpublishPlan.payload("claim-1", publication()),
            published = null,
        )
        val tags = UnpublishPlan.tags("claim-1", pubkey, targets)
        assertEquals(listOf("30580"), tags.filter { it.firstOrNull() == "k" }.map { it[1] })
        assertEquals(1, tags.count { it.firstOrNull() == "e" })
    }

    @Test
    fun `the row is the fallback when the payload is unreadable`() {
        val targets = UnpublishPlan.targets(
            payload = "not json at all",
            published = publication(videoEventId = videoEventId, videoKind = 21),
        )
        assertEquals(claimEventId, targets.eventId)
        assertEquals(videoEventId, targets.videoEventId)
        assertEquals(21, targets.videoKind)
    }

    /**
     * The blob is on the server it was uploaded to, and nowhere else.
     *
     * A rider who changes their Blossom server in Settings between publishing
     * and unpublishing used to have the BUD-02 DELETE sent to the *new* one,
     * which answers 404 -- and BUD-02 reads a 404 as "the blob is not here",
     * so the job completed and the plaintext clip stayed on the old server for
     * ever with nothing left on the phone that named it.
     */
    @Test
    fun `a delete is addressed to the server the blob is on, not the one now configured`() {
        val payload = UnpublishPlan.payload(
            "claim-1",
            publication(
                blobSha256 = clipBlob,
                blobUrl = "https://server-a.example/$clipBlob.mp4",
                stickerUrl = "https://server-a.example/$stickerBlob.jpg",
            ),
        )
        // The row is gone -- a delete -- so only the payload can answer.
        val targets = UnpublishPlan.clearBlobs(payload, published = null)
        assertEquals(
            listOf(clipBlob to "https://server-a.example", stickerBlob to "https://server-a.example"),
            targets.map { it.hash to it.server },
        )
    }

    @Test
    fun `a row with no blob url falls back to whatever is configured`() {
        val targets = UnpublishPlan.clearBlobs(
            UnpublishPlan.payload("claim-1", publication(blobSha256 = clipBlob)),
            published = null,
        )
        assertEquals(listOf(clipBlob), targets.map { it.hash })
        assertNull(targets.single().server, "nothing named a host, so the caller uses the setting")
    }

    /** §54 withdraws the encrypted bytes as well. */
    @Test
    fun `a Friends payload carries the flag and both encrypted blob targets`() {
        val encrypted = publication(
            blobSha256 = clipBlob,
            blobUrl = "https://server-a.example/$clipBlob.mp4",
            stickerUrl = "https://server-a.example/$stickerBlob.jpg",
        ).copy(contentKeyHex = "aa".repeat(32))
        val payload = UnpublishPlan.payload("claim-1", encrypted)
        assertTrue(UnpublishPlan.friends(payload, null))
        assertEquals(listOf(clipBlob, stickerBlob), UnpublishPlan.clearBlobs(payload, null).map { it.hash })
        assertTrue(UnpublishPlan.clearBlobs(payload, null).all { it.server == "https://server-a.example" })
    }

    @Test
    fun `the a coordinate is lower-cased so it matches what was published`() {
        val tags = UnpublishPlan.tags("claim-1", pubkey, UnpublishPlan.Targets(claimEventId, null, null))
        assertTrue(listOf("a", "30580:${"f".repeat(64)}:claim-1") in tags)
    }
    @Test
    fun `a note is captured after the row goes and named with kind 1`() {
        val publication = publication(videoEventId = videoEventId, videoKind = 22).copy(noteEventId = "5".repeat(64))
        val targets = UnpublishPlan.targets(UnpublishPlan.payload("claim-1", publication), null)
        assertEquals(publication.noteEventId, targets.noteEventId)
        val tags = UnpublishPlan.tags("claim-1", pubkey, targets)
        assertTrue(listOf("e", "5".repeat(64)) in tags)
        assertTrue(listOf("k", "1") in tags)
    }

    @Test
    fun `even a note-only public trace sends a deletion`() {
        val publication = publication(eventId = null).copy(noteEventId = "5".repeat(64))
        val tags = UnpublishPlan.tags("claim-1", pubkey, UnpublishPlan.targets(UnpublishPlan.payload("claim-1", publication), null))
        assertTrue(listOf("e", "5".repeat(64)) in tags)
        assertTrue(listOf("k", "1") in tags)
    }

    // ---- review A: what a captured payload decides on its own --------------

    private fun friendsRow(publishedAt: Long? = 1_700_000_000_000) = publication(
        eventId = "30580:$pubkey:claim-1",
        blobSha256 = clipBlob,
        blobUrl = "https://server-a.example/$clipBlob.mp4",
    ).copy(visibility = "FRIENDS", publishedAt = publishedAt, contentKeyHex = "aa".repeat(32))

    /** P2-1: a newer share on the live row is never withdrawn by an older job. */
    @Test
    fun `a captured payload answers alone, whatever the live row says now`() {
        val payload = UnpublishPlan.payload("claim-1", publication(blobSha256 = null))
        val newerShare = friendsRow().copy(blobSha256 = "6".repeat(64))
        assertFalse(UnpublishPlan.friends(payload, newerShare), "the live row's key is a newer share's")
        assertTrue(UnpublishPlan.clearBlobs(payload, newerShare).isEmpty(), "and so is its blob")
        // A payload with nothing captured still reads the row, as before.
        assertTrue(UnpublishPlan.friends("""{"claimId":"claim-1"}""", newerShare))
    }

    /** P2-4: a key is not a Friends share; the coordinate is, whatever the tier says now. */
    @Test
    fun `a borrowed key is no Friends share and its blobs are never captured for deletion`() {
        val accepted = publication(eventId = null, blobSha256 = clipBlob, blobUrl = "https://filmer.example/$clipBlob")
            .copy(visibility = "PRIVATE", publishedAt = null, contentKeyHex = "aa".repeat(32))
        val payload = UnpublishPlan.payload("claim-1", accepted, keyBorrowed = true, protectedBlobs = setOf(clipBlob))
        assertFalse(UnpublishPlan.friends(payload, null))
        assertTrue(UnpublishPlan.clearBlobs(payload, accepted).isEmpty())
        // A Friends share the rider has since tapped Private on is still one.
        assertTrue(UnpublishPlan.wasFriendsShare(friendsRow().copy(visibility = "PRIVATE"), keyBorrowed = true))
        // A share that died part-way, before the coordinate was written, too.
        assertTrue(UnpublishPlan.wasFriendsShare(friendsRow(publishedAt = null).copy(nostrEventId = null)))
    }

    /** P2-1: the wipe leaves a row a newer publish has rewritten. */
    @Test
    fun `a row republished since the capture is rewritten unless the rider made it private`() {
        val payload = UnpublishPlan.payload("claim-1", friendsRow(publishedAt = 100))
        assertFalse(UnpublishPlan.rewrittenSince(payload, friendsRow(publishedAt = 100)))
        assertTrue(UnpublishPlan.rewrittenSince(payload, friendsRow(publishedAt = 200)))
        assertFalse(UnpublishPlan.rewrittenSince(payload, friendsRow(publishedAt = 200).copy(visibility = "PRIVATE")))
        assertFalse(UnpublishPlan.rewrittenSince("""{"claimId":"claim-1"}""", friendsRow(publishedAt = 200)))
    }

    /** P3-2: a Public publish in flight at the tap is named by its address alone. */
    @Test
    fun `a running Public publish with no id yet is named by its address`() {
        val noIdYet = publication(eventId = null).copy(publishedAt = null)
        val tags = UnpublishPlan.tags(
            "claim-1", pubkey,
            UnpublishPlan.targets(UnpublishPlan.payload("claim-1", noIdYet, inFlight = Visibility.PUBLIC), null),
        )
        assertEquals(listOf(listOf("a", "30580:${pubkey.lowercase()}:claim-1"), listOf("k", "30580")), tags)
        // Not running: nothing public to name.
        assertTrue(UnpublishPlan.tags("claim-1", pubkey, UnpublishPlan.targets(UnpublishPlan.payload("claim-1", noIdYet), null)).isEmpty())
    }

    /**
     * Review W P2-3: the row says what was tapped last, not what is in
     * flight. A Friends publish running under a row the rider has since
     * tapped Public is still a Friends publish, and its address never goes
     * into a public kind 5.
     */
    @Test
    fun `a running Friends publish under a row tapped Public is never named in public`() {
        val tappedPublic = publication(eventId = null).copy(visibility = "PUBLIC", publishedAt = null)
        val payload = UnpublishPlan.payload("claim-1", tappedPublic, inFlight = Visibility.FRIENDS)
        assertTrue(UnpublishPlan.tags("claim-1", pubkey, UnpublishPlan.targets(payload, null)).isEmpty())
        assertEquals(Visibility.FRIENDS, UnpublishPlan.publishTier("""{"visibility":"FRIENDS"}"""))
        assertNull(UnpublishPlan.publishTier("""{"claimId":"claim-1"}"""), "a payload that does not say is not Public")
    }

    /**
     * Review W P2-1/P2-2: what the publish in flight wrote is folded in on the
     * first run, and from then on a newer publish is told apart from it.
     */
    @Test
    fun `a settled withdrawal names the in-flight publish and is overtaken only by a newer one`() {
        val atTap = publication(eventId = null).copy(visibility = "FRIENDS", publishedAt = null)
        val payload = UnpublishPlan.payload("claim-1", atTap, inFlight = Visibility.PUBLIC)
        val inFlightDone = publication(
            blobSha256 = clipBlob,
            blobUrl = "https://server-a.example/$clipBlob.mp4",
            stickerUrl = "https://server-a.example/$stickerBlob.jpg",
        ).copy(visibility = "FRIENDS", publishedAt = 200)
        assertFalse(UnpublishPlan.rewrittenSince(payload, inFlightDone), "unsettled, the row is the in-flight publish's")

        val settled = UnpublishPlan.settle(payload, inFlightDone)!!
        assertNull(UnpublishPlan.settle(settled, inFlightDone), "folded once")
        assertFalse(UnpublishPlan.rewrittenSince(settled, inFlightDone))
        assertEquals(claimEventId, UnpublishPlan.targets(settled, null).eventId)
        assertEquals(listOf(clipBlob, stickerBlob), UnpublishPlan.clearBlobs(settled, null).map { it.hash })

        val newer = inFlightDone.copy(visibility = "PUBLIC", nostrEventId = "7".repeat(64), publishedAt = 300)
        assertTrue(UnpublishPlan.rewrittenSince(settled, newer))
        val stale = UnpublishPlan.staleTargets(settled, newer)
        assertEquals(claimEventId, stale.eventId, "its own 30580, by id")
        val tags = UnpublishPlan.tags("claim-1", pubkey, stale, withAddress = false)
        assertTrue(tags.none { it[0] == "a" }, "never the address the newer share lives at")
        assertTrue(tags.none { it.getOrNull(1) == "7".repeat(64) })
    }

    /** P2-5: the old video's job never carries the claim's address. */
    @Test
    fun `a retired video payload names the video and nothing else`() {
        val payload = UnpublishPlan.retiredVideo("claim-1", videoEventId, 22)
        assertTrue(UnpublishPlan.isRetiredVideo(payload))
        assertEquals(videoEventId to 22, TrainUnpublishPlan.targets(payload, null))
        assertFalse(UnpublishPlan.isRetiredVideo(UnpublishPlan.payload("claim-1", publication())))
    }

    /** P2-2 / P3-3: Friends -> Public captures the old ciphertext, unless something else still needs it. */
    @Test
    fun `going Public captures the old ciphertext for deletion`() {
        val payload = UnpublishPlan.retiredFriendsBlobs("claim-1", friendsRow())
        assertTrue(UnpublishPlan.isBlobsOnly(payload))
        assertEquals(listOf(clipBlob), UnpublishPlan.clearBlobs(payload, null).map { it.hash })
        assertNull(UnpublishPlan.retiredFriendsBlobs("claim-1", friendsRow(), protectedBlobs = setOf(clipBlob)))
        assertNull(UnpublishPlan.retiredFriendsBlobs("claim-1", publication(blobSha256 = clipBlob)), "a clear blob is not a Friends copy")
    }
}
