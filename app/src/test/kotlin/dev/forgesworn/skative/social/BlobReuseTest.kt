package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.ClaimPublication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A vouch binds itself to the claim's content hash, and that hash covers the
 * `x` tag -- the sha256 of the uploaded blob. A Friends blob is encrypted with
 * a fresh nonce every time, so re-encrypting the same clip produces a different
 * hash and orphans every vouch already given for it.
 */
class BlobReuseTest {

    private val clipSha = "c".repeat(64)

    private fun publication(
        contentKeyHex: String? = "k".repeat(64),
        blobSha256: String? = "b".repeat(64),
        blobUrl: String? = "https://blossom.example.com/b.mp4",
        publishedClipSha256: String? = clipSha,
    ) = ClaimPublication(
        id = "claim-1",
        visibility = "FRIENDS",
        publishedAt = 1,
        nostrEventJson = null,
        nostrEventId = "30580:aa:claim-1",
        blobSha256 = blobSha256,
        blobUrl = blobUrl,
        stickerUrl = "https://blossom.example.com/s.jpg",
        contentKeyHex = contentKeyHex,
        publishedClipSha256 = publishedClipSha256,
    )

    @Test
    fun `an unchanged clip is re-published with the key and blob it already has`() {
        val reuse = PublishGate.reusableBlob(publication(), clipSha)

        assertEquals("k".repeat(64), reuse?.contentKeyHex)
        assertEquals("b".repeat(64), reuse?.blobSha256)
        assertEquals("https://blossom.example.com/b.mp4", reuse?.blobUrl)
        assertEquals("https://blossom.example.com/s.jpg", reuse?.stickerUrl)
    }

    @Test
    fun `a re-trimmed clip draws a fresh key`() {
        assertNull(PublishGate.reusableBlob(publication(), "d".repeat(64)))
    }

    @Test
    fun `nothing to reuse when the key, the blob or the url was never recorded`() {
        assertNull(PublishGate.reusableBlob(publication(contentKeyHex = null), clipSha))
        assertNull(PublishGate.reusableBlob(publication(blobSha256 = null), clipSha))
        assertNull(PublishGate.reusableBlob(publication(blobUrl = null), clipSha))
        assertNull(PublishGate.reusableBlob(publication(publishedClipSha256 = null), clipSha))
        assertNull(PublishGate.reusableBlob(null, clipSha))
    }

    @Test
    fun `a claim that was never published has nothing to reuse`() {
        val neverPublished = publication(contentKeyHex = null, blobSha256 = null, blobUrl = null)

        assertNull(PublishGate.reusableBlob(neverPublished, clipSha))
    }

    // ---- trains (§15) ----------------------------------------------------

    /**
     * A train's clip is several people's riding, and a Friends publish gets
     * five attempts. Re-encrypting on each one draws a fresh nonce, so it
     * leaves another copy of somebody else's run on a public blob store --
     * pushed over exactly the connection that failed the attempt before.
     */
    private fun trainReuse(
        contentKeyHex: String? = "k".repeat(64),
        blobHash: String? = "b".repeat(64),
        blobUrl: String? = "https://blossom.example.com/b.mp4",
        publishedClipSha256: String? = clipSha,
        clipSha256: String = clipSha,
    ) = PublishGate.reusableBlob(
        contentKeyHex = contentKeyHex,
        blobSha256 = blobHash,
        blobUrl = blobUrl,
        stickerUrl = "https://blossom.example.com/s.jpg",
        publishedClipSha256 = publishedClipSha256,
        clipSha256 = clipSha256,
    )

    @Test
    fun `a train re-published unchanged sends the encrypted run it already uploaded`() {
        val reuse = trainReuse()

        assertEquals("k".repeat(64), reuse?.contentKeyHex)
        assertEquals("b".repeat(64), reuse?.blobSha256)
        assertEquals("https://blossom.example.com/b.mp4", reuse?.blobUrl)
        assertEquals("https://blossom.example.com/s.jpg", reuse?.stickerUrl)
    }

    @Test
    fun `a train whose run has been recut uploads afresh`() {
        assertNull(trainReuse(clipSha256 = "d".repeat(64)))
    }

    @Test
    fun `a train published Public has no key, so there is nothing to reuse`() {
        assertNull(trainReuse(contentKeyHex = null))
    }

    @Test
    fun `a train that has never been published uploads`() {
        assertNull(trainReuse(contentKeyHex = null, blobHash = null, blobUrl = null, publishedClipSha256 = null))
    }
}
