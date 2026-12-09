package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Putting a clip at a spot after the fact (decisions-v0.2 §20c).
 *
 * The map of the rider's tricks places a clip by the spot on the *claim*, so a
 * clip filmed before the rider knew the park's name was stuck off the map for
 * good: the Add-clip flow was the only place a spot could be set. These are the
 * three answers the sheet's picker can give -- a spot out of the directory, a
 * name typed free-hand, and none at all -- and the one thing none of them may
 * do, which is disturb what the publish wrote.
 */
class ClaimSpotWritesTest : RoomTest() {

    private val claimId = "claim-1"

    private fun claim(spotId: String? = null): Claim = Claim(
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
        spotId = spotId,
    )

    private suspend fun scrapbook(spotId: String? = null): ScrapbookRepository {
        db.spotDao().upsert(Spot(id = "spot-directory", name = "Hyde Park", kind = "park").toEntity())
        db.claimDao().upsert(claim(spotId).toEntity())
        return ScrapbookRepository(db)
    }

    @Test
    fun `a spot from the directory lands on the claim`() = runTest {
        val repository = scrapbook()

        val resolved = repository.setClaimSpot(claimId, spotId = "spot-directory", spotName = "Hyde Park")

        assertEquals("spot-directory", resolved)
        assertEquals("spot-directory", db.claimDao().byId(claimId)!!.claim.spotId)
        assertEquals(1, db.spotDao().all().size, "an existing spot must not be duplicated")
    }

    @Test
    fun `a name typed free-hand becomes a spot of the rider's own`() = runTest {
        val repository = scrapbook()

        val resolved = repository.setClaimSpot(claimId, spotId = null, spotName = "The bank behind the shops")

        assertNotNull(resolved)
        val made = db.spotDao().byId(resolved)
        assertNotNull(made, "the typed name has to become a real spot, or the map has nothing to draw")
        assertEquals("The bank behind the shops", made.name)
        assertEquals(resolved, db.claimDao().byId(claimId)!!.claim.spotId)
    }

    // Bug sweep 2026-09-15, §1/§2: a re-tag holds a fix too
    // (ClipViewModel.here), and setClaimSpot now passes it on to spotIdFor --
    // the same stamp/back-fill the add-clip flow gets, so a clip re-tagged at
    // the rider's own park is not stuck off the map for want of ever having
    // been through Add clip with location allowed.
    @Test
    fun `a name typed free-hand is stamped with the fix held for the re-tag`() = runTest {
        val repository = scrapbook()

        val resolved = repository.setClaimSpot(
            claimId,
            spotId = null,
            spotName = "The bank behind the shops",
            here = "gcpvj0du",
        )

        assertNotNull(resolved)
        assertEquals("gcpvj", db.spotDao().byId(resolved)?.geohash)
    }

    @Test
    fun `the same typed name twice is the same spot`() = runTest {
        val repository = scrapbook()

        val first = repository.setClaimSpot(claimId, spotId = null, spotName = "Ledges by the station")
        val second = repository.setClaimSpot(claimId, spotId = null, spotName = "ledges by the station")

        assertEquals(first, second, "two spellings of one park must not become two pins")
    }

    @Test
    fun `no spot takes the clip back off the map`() = runTest {
        val repository = scrapbook(spotId = "spot-directory")

        val resolved = repository.setClaimSpot(claimId, spotId = null, spotName = null)

        assertNull(resolved)
        assertNull(db.claimDao().byId(claimId)!!.claim.spotId)
    }

    @Test
    fun `a spot id with no directory row is kept rather than dropped`() = runTest {
        val repository = scrapbook(spotId = "spot-gone")

        val resolved = repository.setClaimSpot(claimId, spotId = "spot-gone", spotName = null)

        assertEquals("spot-gone", resolved, "a missing directory row must not decide 'no spot' for the rider")
    }

    @Test
    fun `changing the spot leaves the trick and the publication alone`() = runTest {
        val repository = scrapbook()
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

        repository.setClaimSpot(claimId, spotId = "spot-directory", spotName = null)

        val row = db.claimDao().byId(claimId)!!.claim
        assertEquals("ollie", row.trickId)
        assertEquals("flat", row.contextId)
        val publication = db.claimPublicationDao().byId(claimId)!!
        assertEquals("e".repeat(64), publication.videoEventId)
        assertEquals("c".repeat(64), publication.contentKeyHex)
    }

    @Test
    fun `the claim's own spot is what the detail reads back`() = runTest {
        val repository = scrapbook()
        db.sessionDao().upsert(
            SessionEntity(
                id = "session-1",
                date = "2023-11-14",
                spotId = null,
                spotName = "Somewhere else",
                createdAt = 1_700_000_000,
            ),
        )

        repository.setClaimSpot(claimId, spotId = "spot-directory", spotName = null)

        val detail = repository.claim(claimId)!!
        assertEquals("Hyde Park", detail.spot?.name)
        // The whole point of the fallback order: the map counts this clip at
        // Hyde Park, so no screen may call it "Somewhere else".
        assertEquals("Hyde Park", detail.spotLabel)
    }
}
