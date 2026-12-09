package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Re-tagging a claim must not forget where it was published (§14).
 *
 * The domain [Claim] does not carry the publication columns -- the event JSON,
 * the blob, the content key, the NIP-71 video's id -- so writing the whole row
 * back from it wrote nulls over all of them. What that cost the rider is
 * concrete: an unpublish could no longer name the video every other Nostr
 * client can see, and a re-share uploaded the clip again and published a
 * second video beside the one already out there.
 */
class ClaimWritesTest : RoomTest() {

    private val claimId = "claim-1"

    private fun claim(): Claim = Claim(
        id = claimId,
        sport = Sport.fromId("skate"),
        trickId = "ollie",
        contextId = "flat",
        modifierIds = emptyList(),
        label = "Ollie",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000,
        claimedAt = 1_700_000_001,
        publishedAt = null,
        visibility = Visibility.PRIVATE,
        outcome = Outcome.LANDED,
        caption = "first go",
    )

    private suspend fun published(): ScrapbookRepository {
        db.claimDao().upsert(claim().toEntity())
        db.claimPublicationDao().setPublication(
            id = claimId,
            visibility = Visibility.PUBLIC.name,
            publishedAt = 1_700_000_500,
            eventJson = """{"id":"abc"}""",
            eventId = "a".repeat(64),
            blobSha256 = "b".repeat(64),
            blobUrl = "https://blossom.example/b.mp4",
            stickerUrl = "https://blossom.example/b.jpg",
            contentKeyHex = "c".repeat(64),
            publishedClipSha256 = "d".repeat(64),
            videoEventId = "e".repeat(64),
            videoKind = 22,
        )
        return ScrapbookRepository(db)
    }

    @Test
    fun `re-tagging a published claim keeps every column the publish wrote`() = runTest {
        val scrapbook = published()

        scrapbook.updateClaim(
            claim().copy(trickId = "kickflip", label = "Kickflip", modifierIds = listOf("switch")),
        )

        val publication = db.claimPublicationDao().byId(claimId)!!
        assertEquals("e".repeat(64), publication.videoEventId, "unpublish has to be able to name the video")
        assertEquals(22, publication.videoKind)
        assertEquals("a".repeat(64), publication.nostrEventId)
        assertEquals("""{"id":"abc"}""", publication.nostrEventJson)
        assertEquals("b".repeat(64), publication.blobSha256)
        assertEquals("https://blossom.example/b.mp4", publication.blobUrl)
        assertEquals("https://blossom.example/b.jpg", publication.stickerUrl)
        assertEquals("c".repeat(64), publication.contentKeyHex, "a re-share must reuse the blob, not mint one")
        assertEquals("d".repeat(64), publication.publishedClipSha256)
    }

    @Test
    fun `re-tagging writes the tags`() = runTest {
        val scrapbook = published()

        scrapbook.updateClaim(
            claim().copy(
                trickId = "kickflip",
                contextId = "ledge",
                modifierIds = listOf("switch"),
                label = "Switch kickflip on the ledge",
                outcome = Outcome.BAIL,
                caption = "not this time",
                brandIds = listOf("isle"),
            ),
        )

        val row = db.claimDao().byId(claimId)!!.claim
        assertEquals("kickflip", row.trickId)
        assertEquals("ledge", row.contextId)
        assertEquals("switch", row.modifierIds)
        assertEquals("skate|kickflip|ledge|switch", row.variantKey)
        assertEquals("Switch kickflip on the ledge", row.label)
        assertEquals("BAIL", row.outcome)
        assertEquals("not this time", row.caption)
        assertEquals("isle", row.brandIds)
    }

    @Test
    fun `the share sheet's spot consent is written and is not a default`() = runTest {
        val scrapbook = published()

        scrapbook.updateClaim(claim().copy(showSpotPublicly = true))

        assertTrue(db.claimDao().byId(claimId)!!.claim.showSpotPublicly)
        assertEquals("e".repeat(64), db.claimPublicationDao().byId(claimId)?.videoEventId)
    }

    /**
     * The tier is the publisher's to write, not the tag screen's.
     *
     * A tap on Private queues a job and writes the column; a save on the tag
     * step that happened to be holding an older copy of the claim must not put
     * "PUBLIC" back afterwards.
     */
    @Test
    fun `re-tagging does not move the tier`() = runTest {
        val scrapbook = published()

        scrapbook.updateClaim(claim().copy(trickId = "kickflip", visibility = Visibility.PRIVATE))

        assertEquals(Visibility.PUBLIC.name, db.claimPublicationDao().byId(claimId)?.visibility)
    }
}
