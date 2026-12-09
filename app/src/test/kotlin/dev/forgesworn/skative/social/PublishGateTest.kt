package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Visibility
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two halves of keeping the outbox and a claim's tier from disagreeing.
 *
 * The race: the rider shares a clip with friends, changes their mind before
 * the upload starts, and the queued job runs anyway -- publishing a clip that
 * the collection has already shown as private for a minute.
 */
class PublishGateTest {

    private fun job(
        id: String,
        type: OutboxJobType = OutboxJobType.PUBLISH_CLAIM,
        state: OutboxState = OutboxState.PENDING,
        claimId: String? = "claim-1",
    ) = OutboxJob(
        id = id,
        type = type,
        claimId = claimId,
        payload = "{}",
        state = state,
        attempts = 0,
        lastError = null,
        progress = 0,
        createdAt = 1,
        updatedAt = 1,
        pubkey = TEST_PUBKEY,
    )

    @Test
    fun `a queued publish for the same claim is superseded`() {
        val superseded = PublishGate.superseded(listOf(job("a"), job("b")), "claim-1")

        assertEquals(listOf("a", "b"), superseded)
    }

    @Test
    fun `a failed publish is superseded too, so Retry cannot resurrect it`() {
        assertEquals(
            listOf("a"),
            PublishGate.superseded(listOf(job("a", state = OutboxState.FAILED)), "claim-1"),
        )
    }

    @Test
    fun `a running publish is left alone -- the gate at execution catches it`() {
        assertTrue(PublishGate.superseded(listOf(job("a", state = OutboxState.RUNNING)), "claim-1").isEmpty())
    }

    @Test
    fun `an unpublish, a vouch, or another claim's job is not superseded`() {
        val jobs = listOf(
            job("a", type = OutboxJobType.UNPUBLISH_CLAIM),
            job("b", type = OutboxJobType.PUBLISH_VOUCH, claimId = null),
            job("c", claimId = "claim-2"),
        )

        assertTrue(PublishGate.superseded(jobs, "claim-1").isEmpty())
    }

    @Test
    fun `a publish whose claim is private by the time it runs does not run`() {
        assertFalse(PublishGate.shouldPublish(Visibility.PRIVATE))
        // A claim that has been deleted outright is gone too.
        assertFalse(PublishGate.shouldPublish(null))
        assertTrue(PublishGate.shouldPublish(Visibility.FRIENDS))
        assertTrue(PublishGate.shouldPublish(Visibility.PUBLIC))
    }

    @Test
    fun `the gate makes a superseded job complete as a no-op rather than fail`() = runBlocking {
        val store = FakeOutboxStore()
        store.save(job("job-1"))
        // The tier as the database holds it when the job finally runs.
        var tierNow: Visibility? = Visibility.PRIVATE
        var uploaded = false
        val processor = OutboxProcessor(
            store,
            activePubkey = { TEST_PUBKEY },
            signerReachable = { true },
        ) { _, _ ->
            if (PublishGate.shouldPublish(tierNow)) uploaded = true
        }

        assertEquals(1, processor.runPending())

        assertFalse(uploaded, "a job whose claim went private must not upload")
        assertEquals(OutboxState.DONE, store.jobs.getValue("job-1").state)
    }

    @Test
    fun `an offer retry reuses the blob it already uploaded`() {
        // A clip offer's blob is encrypted with a fresh nonce every time, so
        // re-encrypting the same segment produces a different sha256 -- a
        // second copy of a child's clip on a public blob store, and a second
        // upload over the car-park signal that failed the first time.
        val reuse = PublishGate.reusableBlob(
            contentKeyHex = "ab".repeat(16),
            blobSha256 = "1".repeat(64),
            blobUrl = "https://blossom.example/" + "1".repeat(64),
            stickerUrl = "https://blossom.example/sticker",
            publishedClipSha256 = "c".repeat(64),
            clipSha256 = "c".repeat(64),
        )
        assertEquals("1".repeat(64), reuse?.blobSha256)
        assertEquals("ab".repeat(16), reuse?.contentKeyHex)
        assertEquals("https://blossom.example/sticker", reuse?.stickerUrl)
    }

    @Test
    fun `a re-cut sticker is not republished under the old sticker url`() {
        // Re-cutting a sticker does not move the clip's sha256, so the reuse
        // gate rightly keeps the blob -- a fresh nonce would orphan every
        // vouch. What it must not keep is the picture: the rider changed the
        // frame their clip is shown by, and everyone else went on seeing the
        // one they replaced. [ClipViewModel.saveSticker] clears the stored url
        // on the row before it re-queues the publish, and this is what that
        // clearing buys -- the gate has nothing old left to hand back.
        val reuse = PublishGate.reusableBlob(
            contentKeyHex = "ab".repeat(16),
            blobSha256 = "1".repeat(64),
            blobUrl = "https://blossom.example/" + "1".repeat(64),
            stickerUrl = null,
            publishedClipSha256 = "c".repeat(64),
            clipSha256 = "c".repeat(64),
        )

        assertNotNull(reuse, "the clip has not changed, so its blob and its vouches stand")
        assertNull(reuse.stickerUrl, "the frame the rider replaced must not go out again")
        assertEquals("1".repeat(64), reuse.blobSha256)
    }

    /**
     * "A vouch is never more visible than the claim it references" (§4), asked
     * the right way round.
     *
     * Two view models used to compute `claim.visibility == FRIENDS`, so
     * anything that was not exactly `friends` was vouched for in the clear --
     * including the PRIVATE that `SkativeClaim.parse` gives a claim whose
     * `visibility` tag is absent or a value a later spec adds. A public kind
     * 31000 names the claim's address, the claimant and its content hash: the
     * existence of a non-public clip, published to everyone.
     */
    @Test
    fun `only a claim known to be public is vouched for in the clear`() {
        assertFalse(PublishGate.wrapVouch("public", contentKeyHex = null))
        assertTrue(PublishGate.wrapVouch("friends", contentKeyHex = null))
        assertTrue(PublishGate.wrapVouch("private", contentKeyHex = null), "an absent tag reads as private")
        assertTrue(PublishGate.wrapVouch("unlisted", contentKeyHex = null), "a tag a later spec adds is not public")
        assertTrue(PublishGate.wrapVouch(null, contentKeyHex = null), "a claim with no row at all -- the QR path")
    }

    /** A key this device holds means the claim arrived inside a gift wrap. */
    @Test
    fun `a claim whose key we hold is wrapped whatever its tag says`() {
        assertTrue(PublishGate.wrapVouch("public", contentKeyHex = "ab".repeat(32)))
    }

    @Test
    fun `a segment that has been re-trimmed uploads afresh`() {
        assertNull(
            PublishGate.reusableBlob(
                contentKeyHex = "ab".repeat(16),
                blobSha256 = "1".repeat(64),
                blobUrl = "https://blossom.example/x",
                stickerUrl = null,
                publishedClipSha256 = "c".repeat(64),
                clipSha256 = "d".repeat(64),
            ),
        )
    }

    @Test
    fun `a segment that has never been uploaded has nothing to reuse`() {
        for (missing in listOf<Triple<String?, String?, String?>>(
            Triple(null, "1".repeat(64), "https://x/y"),
            Triple("ab".repeat(16), null, "https://x/y"),
            Triple("ab".repeat(16), "1".repeat(64), null),
        )) {
            assertNull(
                PublishGate.reusableBlob(
                    contentKeyHex = missing.first,
                    blobSha256 = missing.second,
                    blobUrl = missing.third,
                    stickerUrl = null,
                    publishedClipSha256 = "c".repeat(64),
                    clipSha256 = "c".repeat(64),
                ),
            )
        }
    }

    // ---- cancelling a queued job --------------------------------------------

    private fun publication(
        eventId: String? = null,
        blobUrl: String? = null,
        videoEventId: String? = null,
        publishedAt: Long? = null,
        contentKeyHex: String? = null,
    ) = dev.forgesworn.skative.data.db.ClaimPublication(
        id = "claim-1", visibility = "FRIENDS", publishedAt = publishedAt, nostrEventJson = null, nostrEventId = eventId,
        blobSha256 = blobUrl?.let { "b".repeat(64) }, blobUrl = blobUrl, stickerUrl = null,
        contentKeyHex = contentKeyHex, videoEventId = videoEventId,
    )

    @Test
    fun `only a waiting publish of something never sent can be cancelled`() {
        val waiting = job("a")
        assertTrue(PublishGate.canCancelQueued(waiting, publication(), listOf(waiting)))
        assertTrue(PublishGate.canCancelQueued(waiting.copy(attempts = 3), publication(), listOf(waiting)), "a retrying one too")
    }

    @Test
    fun `an attempt that left a trace can be cancelled, and says so`() {
        val waiting = job("a")
        val leaked = listOf(publication(eventId = "e"), publication(blobUrl = "https://b/x"))
        leaked.forEach {
            assertTrue(PublishGate.canCancelQueued(waiting, it, listOf(waiting)), "the cancel withdraws it")
            assertTrue(PublishGate.leftTrace(it))
        }
        assertFalse(PublishGate.leftTrace(publication()))
        assertFalse(PublishGate.leftTrace(null))
        assertTrue(PublishGate.leftTrace(publication(blobUrl = "https://b/x", contentKeyHex = "k").copy(nostrEventId = null)), "a partial Friends delivery still requires wrapped withdrawal")
    }

    @Test
    fun `no withdrawal or deletion type is cancellable, whatever its state`() {
        val blocked = OutboxJobType.entries.filter { it.name.startsWith("UNPUBLISH") || it == OutboxJobType.DELETE_GAME }
        assertTrue(blocked.isNotEmpty())
        blocked.forEach { type ->
            assertFalse(PublishGate.canCancelQueued(job("a", type = type), publication(), emptyList()), "$type")
        }
        assertEquals(setOf(OutboxJobType.PUBLISH_CLAIM), PublishGate.CANCELLABLE_BEFORE_SENDING)
    }

    @Test
    fun `a job that is not waiting, or whose claim already reached the network, is not cancellable`() {
        val waiting = job("a")
        assertFalse(PublishGate.canCancelQueued(waiting.copy(state = OutboxState.RUNNING), publication(), listOf(waiting)))
        assertFalse(PublishGate.canCancelQueued(waiting.copy(state = OutboxState.FAILED), publication(), listOf(waiting)))
        assertFalse(PublishGate.canCancelQueued(waiting, publication(eventId = "e", publishedAt = 1), listOf(waiting)), "published once")
        assertFalse(PublishGate.canCancelQueued(waiting, publication(blobUrl = "https://b/x", publishedAt = 1), listOf(waiting)))
        assertFalse(PublishGate.canCancelQueued(waiting, publication(videoEventId = "v"), listOf(waiting)))
        assertFalse(
            PublishGate.canCancelQueued(waiting, publication(blobUrl = "https://b/x", contentKeyHex = "k"), listOf(waiting)),
            "a Friends upload: wraps may have gone out and the key is the row's",
        )
        assertFalse(PublishGate.canCancelQueued(waiting, null, listOf(waiting)), "a claim that is gone")
        assertFalse(PublishGate.canCancelQueued(waiting, publication(), listOf(waiting, job("b", state = OutboxState.RUNNING))), "another publish is in flight")
    }
    @Test
    fun `a note alone is a trace and narrowing must withdraw it`() {
        val row = publication().copy(visibility = "PUBLIC", noteEventId = "a".repeat(64))
        assertTrue(PublishGate.leftTrace(row))
        assertTrue(PublishGate.needsWithdrawal(row, Visibility.FRIENDS))
        assertTrue(PublishGate.needsWithdrawal(row, Visibility.PRIVATE))
    }

}
