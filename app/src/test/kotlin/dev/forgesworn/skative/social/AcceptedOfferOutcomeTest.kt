package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.RoomTest
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a rider gets when they accept an offer of a slam (§15, §20a).
 *
 * The offer carried no outcome at all, so `accept` wrote `Outcome.LANDED` for
 * every clip a filmer ever sent: a bail the filmer had marked on the timeline
 * arrived in the rider's Bag as a landed trick, and counted towards in-the-bag.
 * The download and the decrypt are not what was wrong with that, so what is
 * tested here is the write: the offer row as it is stored, through the claim
 * the accept makes, out of the database again.
 */
class AcceptedOfferOutcomeTest : RoomTest() {

    private val sport = Sport.fromId("skate")

    private val book = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "\uD83D\uDEF9"),
        contexts = emptyList(),
        modifiers = emptyList(),
        tricks = emptyList(),
        progressions = emptyList(),
    )

    private fun offerRow(outcome: String) = ClipOfferEntity(
        id = "offer-1",
        filmerPubkey = "f".repeat(64),
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = "",
        label = "Kickflip on Flat ground",
        performed = "2026-09-07",
        spotId = null,
        trainId = "train-1",
        startMs = 0,
        endMs = 3_000,
        blobHash = "a".repeat(64),
        blobUrl = "https://example.test/blob",
        imageUrl = null,
        contentKeyHex = "b".repeat(64),
        chunkSize = null,
        caption = "sent it, didn't land it",
        outcome = outcome,
        state = ClipOfferState.PENDING.name,
        createdAt = 1_800_000_000,
        receivedAt = 1_800_000_001,
    )

    private fun source(id: String) = SourceVideo(
        id = id,
        sha256 = "c".repeat(64),
        capturedAt = 1_700_000_000,
        durationMs = 3_000,
        width = 0,
        height = 0,
        contentUri = null,
    )

    private fun clip(id: String, sourceId: String) = Clip(
        id = id,
        sourceVideoId = sourceId,
        trimStartMs = 0,
        trimEndMs = 3_000,
        filePath = "/clips/$id.mp4",
        thumbnailPath = "/clips/$id.jpg",
        stickerFrameMs = 1_500,
        stickerCropX = 0.2f,
        stickerCropY = 0.2f,
        stickerCropSize = 0.6f,
        sha256 = "d".repeat(64),
        createdAt = 1_800_000_002,
    )

    private suspend fun acceptedClaimOutcome(wireOutcome: String): Outcome {
        val scrapbook = ScrapbookRepository(db)
        val sourceId = "source-$wireOutcome"
        val clipId = "clip-$wireOutcome"
        val claimId = scrapbook.saveNewClip(
            acceptedClaimRequest(
                row = offerRow(wireOutcome).copy(id = "offer-$wireOutcome"),
                source = source(sourceId),
                clip = clip(clipId, sourceId),
                sport = sport,
                book = book,
                contextId = "flat",
                modifierIds = emptyList(),
                performedAt = 1_700_000_000,
            ),
        )
        return scrapbook.claim(claimId)!!.claim.outcome
    }

    @Test
    fun `accepting an offer of a bail makes a bail claim`() = runTest {
        assertEquals(Outcome.BAIL, acceptedClaimOutcome("bail"))
    }

    @Test
    fun `accepting an offer of a fail makes a fail claim`() = runTest {
        assertEquals(Outcome.FAIL, acceptedClaimOutcome("fail"))
    }

    @Test
    fun `accepting an offer of a landed trick still makes a landed claim`() = runTest {
        assertEquals(Outcome.LANDED, acceptedClaimOutcome("landed"))
    }

    @Test
    fun `an offer from a build this one does not understand is landed, not a crash`() = runTest {
        assertEquals(Outcome.LANDED, acceptedClaimOutcome("somersaulted"))
    }

    @Test
    fun `the accepted claim still records the filmer and the offer`() = runTest {
        val scrapbook = ScrapbookRepository(db)
        val claimId = scrapbook.saveNewClip(
            acceptedClaimRequest(
                row = offerRow("bail"),
                source = source("source-1"),
                clip = clip("clip-1", "source-1"),
                sport = sport,
                book = book,
                contextId = "flat",
                modifierIds = emptyList(),
                performedAt = 1_700_000_000,
            ),
        )
        val claim = scrapbook.claim(claimId)!!.claim
        assertEquals("f".repeat(64), claim.filmedByPubkey)
        assertEquals("offer-1", claim.offerId)
        assertEquals("sent it, didn't land it", claim.caption)
    }
}
