package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.core.Visibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Room rows are storage; the domain model is the truth. These map both ways without loss. */
class MappersTest {

    private val claim = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = listOf("switch", "backside"),
        label = "Switch Backside Kickflip on Ledge",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000_000,
        claimedAt = 1_700_000_001_000,
        publishedAt = null,
        visibility = Visibility.PRIVATE,
        spotId = "spot-1",
        filmedByPubkey = "f".repeat(64),
        caption = "finally",
        outcome = Outcome.LANDED,
    )

    @Test
    fun `claim round trips through its entity`() {
        // The first write fixes the performed date (review 0.5.2, M25); every later one carries it.
        val stored = claim.copy(performedDate = "2023-11-14")
        assertEquals(stored.copy(modifierIds = listOf("backside", "switch")), stored.toEntity().toDomain())
    }

    @Test
    fun `a claim whose outcome and visibility this build does not know reads as landed and private`() {
        // A zip "need not be one Skative wrote" (ScrapbookZip's own doc), and
        // `valueOf` throws. One row used to take down every read of the whole
        // table -- the Bag, the Timeline, the player -- with no way to delete
        // it from inside the app.
        val row = claim.toEntity().copy(outcome = "SEND_IT", visibility = "EVERYONE")

        val read = row.toDomainOrNull()

        assertEquals(Outcome.LANDED, read?.outcome)
        assertEquals(Visibility.PRIVATE, read?.visibility, "silence about a privacy setting is not a yes")
    }

    @Test
    fun `a claim whose sport this build does not know is skipped, not guessed at`() {
        val row = claim.toEntity().copy(sport = "unicycle")

        assertNull(row.toDomainOrNull(), "there is no honest fallback for a sport")
    }

    @Test
    fun `the entity stores a canonical variant key regardless of modifier order`() {
        val other = claim.copy(id = "claim-2", modifierIds = listOf("backside", "switch"))
        assertEquals(claim.toEntity().variantKey, other.toEntity().variantKey)
        assertEquals("skate|kickflip|ledge|backside,switch", claim.toEntity().variantKey)
    }

    @Test
    fun `a variant key renders the same way from the domain key`() {
        assertEquals(
            claim.toEntity().variantKey,
            TrickVariantKey.of(Sport.SKATE, "kickflip", "ledge", listOf("switch", "backside")).storageKey(),
        )
    }

    @Test
    fun `the public spot opt-in round trips through the entity`() {
        assertEquals(true, claim.copy(showSpotPublicly = true).toEntity().toDomain().showSpotPublicly)
        assertEquals(false, claim.copy(showSpotPublicly = false).toEntity().toDomain().showSpotPublicly)
    }

    @Test
    fun `a claim with no modifiers keeps an empty modifier list`() {
        val plain = claim.copy(modifierIds = emptyList())
        assertEquals(emptyList(), plain.toEntity().toDomain().modifierIds)
        assertEquals("skate|kickflip|ledge|", plain.toEntity().variantKey)
    }

    @Test
    fun `a published friends claim round trips`() {
        val published = claim.copy(visibility = Visibility.FRIENDS, publishedAt = 1_700_000_500_000, outcome = Outcome.BAIL, performedDate = "2023-11-14")
        assertEquals(published.copy(modifierIds = listOf("backside", "switch")), published.toEntity().toDomain())
    }

    @Test
    fun `clip round trips through its entity`() {
        val clip = Clip(
            id = "clip-1",
            sourceVideoId = "src-1",
            trimStartMs = 500,
            trimEndMs = 4_500,
            filePath = "/data/clips/clip-1.mp4",
            thumbnailPath = "/data/thumbs/clip-1.jpg",
            stickerFrameMs = 1_200,
            stickerCropX = 0.25f,
            stickerCropY = 0.1f,
            stickerCropSize = 0.5f,
            sha256 = "c".repeat(64),
            createdAt = 1_700_000_000_000,
        )
        assertEquals(clip, clip.toEntity().toDomain())
    }

    @Test
    fun `source video round trips including nulls`() {
        val source = SourceVideo(
            id = "src-1",
            sha256 = "a".repeat(64),
            capturedAt = null,
            durationMs = 30_000,
            width = 1080,
            height = 1920,
            deviceMake = null,
            deviceModel = "Pixel",
            contentUri = "content://media/external/video/media/42",
        )
        assertEquals(source, source.toEntity().toDomain())
    }

    @Test
    fun `a roll's own origin survives the entity`() {
        val roll = SourceVideo(
            id = "src-2",
            sha256 = "b".repeat(64),
            capturedAt = 1_700_000_000_000,
            durationMs = 20_000,
            width = 1920,
            height = 1080,
            contentUri = "content://media/external/video/media/43",
            origin = SourceOrigin.ROLL,
        )
        assertEquals(roll, roll.toEntity().toDomain())
        assertEquals(SourceOrigin.ROLL, roll.toEntity().origin)
    }

    @Test
    fun `a video from the picker is an import`() {
        assertEquals(SourceOrigin.IMPORT, SourceVideo(id = "s", sha256 = "c".repeat(64), durationMs = 1, width = 1, height = 1).origin)
    }

    @Test
    fun `session round trips`() {
        val session = Session(id = "session-1", date = "2026-09-06", spotId = null, spotName = "The banks", createdAt = 1)
        assertEquals(session, session.toEntity().toDomain())
    }

    @Test
    fun `spot round trips`() {
        val spot = Spot(id = "spot-1", name = "The banks", geohash = "gcpvj", precision = 5)
        assertEquals(spot, spot.toEntity().toDomain())
    }

    // ---- trains (decisions-v0.2 §15) --------------------------------------

    @Test
    fun `a claim carries its train and offer through the entity`() {
        val onATrain = claim.copy(trainId = "train-1", offerId = "offer-1")
        assertEquals("train-1", onATrain.toEntity().toDomain().trainId)
        assertEquals("offer-1", onATrain.toEntity().toDomain().offerId)
        assertEquals(null, claim.toEntity().toDomain().trainId)
    }

    @Test
    fun `a train round trips through its entity`() {
        val train = Train(
            id = "train-1",
            sourceVideoId = "source-1",
            sport = Sport.SKATE,
            spotId = "spot-1",
            contextId = "flat",
            sessionId = "session-1",
            createdAt = 1_700_000_000_000,
            clipId = "clip-1",
        )
        assertEquals(train, train.toEntity().toDomain())
    }

    @Test
    fun `a train segment round trips through its entity, modifiers and all`() {
        val segment = TrainSegment(
            id = "segment-1",
            trainId = "train-1",
            startMs = 1_000,
            endMs = 4_500,
            riderPubkey = "b".repeat(64),
            trickId = "kickflip",
            contextId = "flat",
            modifierIds = listOf("switch", "backside"),
            outcome = Outcome.BAIL,
            state = TrainSegmentState.OFFERED,
            claimId = null,
            offerId = "offer-1",
            clipId = "clip-2",
            lastError = "No relay took it",
        )
        // Modifiers come back canonical, exactly as a claim's do.
        assertEquals(segment.copy(modifierIds = listOf("backside", "switch")), segment.toEntity().toDomain())
    }

    @Test
    fun `the filmer's own segment keeps its null rider rather than becoming somebody`() {
        val mine = TrainSegment(
            id = "segment-2",
            trainId = "train-1",
            startMs = 0,
            endMs = 1_000,
            riderPubkey = null,
            trickId = "ollie",
            contextId = "flat",
        )
        assertEquals(null, mine.toEntity().toDomain().riderPubkey)
        assertEquals(TrainSegmentState.OWN, mine.toEntity().toDomain().state)
    }

    // ---- §18a: the three fields an aggregated listing carries ---------------

    private val listing = dev.forgesworn.skative.core.SpotEvent(
        address = "31922:${"a".repeat(64)}:beginners-2026-09-15",
        id = "beginners-2026-09-15",
        authorPubkey = "a".repeat(64),
        title = "Beginners night",
        whenIs = dev.forgesworn.skative.core.EventWhen.OnDates(java.time.LocalDate.of(2026, 9, 15)),
        sports = listOf("skate"),
        audiences = listOf("beginners", "kids"),
        source = "https://example.invalid/whats-on",
        series = "example:derby:beginners-night",
        geohash = "gcpvj0du",
        createdAt = 1_760_000_000,
    )

    private fun roundTrip(event: dev.forgesworn.skative.core.SpotEvent) =
        event.toEntity(eventId = null, eventJson = "{}", receivedAt = 1).toDomain()

    @Test
    fun `an event round trips its audiences, source and series`() {
        val back = roundTrip(listing)
        assertEquals(listOf("beginners", "kids"), back?.audiences)
        assertEquals("https://example.invalid/whats-on", back?.source)
        assertEquals("example:derby:beginners-night", back?.series)
    }

    @Test
    fun `a rider's own event keeps its nulls rather than gaining an empty source`() {
        val back = roundTrip(listing.copy(audiences = emptyList(), source = null, series = null))
        assertEquals(emptyList(), back?.audiences)
        assertEquals(null, back?.source)
        assertEquals(null, back?.series)
    }

    @Test
    fun `an audience with a comma in it does not come back out as two`() {
        // The column is comma-joined, like `sports`. §18a's vocabulary has no
        // commas in it, so what matters is that one value never becomes two.
        val back = roundTrip(listing.copy(audiences = listOf("women, girls", "kids")))
        assertEquals(listOf("women girls", "kids"), back?.audiences)
    }
}
