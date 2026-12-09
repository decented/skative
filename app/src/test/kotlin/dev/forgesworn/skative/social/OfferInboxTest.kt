package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.toHex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the offers inbox shows, and for how long (decisions-v0.2 §15). */
class OfferInboxTest {

    private val day = 24L * 60 * 60
    private val now = 1_800_000_000L

    private fun offer(
        id: String,
        createdAt: Long = now,
        state: ClipOfferState = ClipOfferState.PENDING,
    ) = InboxOffer(
        id = id,
        filmerPubkey = "f".repeat(64),
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = emptyList(),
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
        caption = "",
        state = state,
        createdAt = createdAt,
        claimId = null,
        stickerPath = null,
    )

    @Test
    fun `an unanswered offer inside its thirty days is shown`() {
        assertEquals(listOf("new"), OfferInbox.visible(listOf(offer("new")), now).map { it.id })
    }

    @Test
    fun `an offer nobody answered for thirty days is hidden`() {
        val stale = offer("stale", createdAt = now - 31 * day)
        assertTrue(stale.hasExpired(now))
        assertTrue(OfferInbox.visible(listOf(stale), now).isEmpty())
    }

    @Test
    fun `an offer already accepted or declined leaves the inbox`() {
        val answered = listOf(
            offer("yes", state = ClipOfferState.ACCEPTED),
            offer("no", state = ClipOfferState.DECLINED),
        )
        assertTrue(OfferInbox.visible(answered, now).isEmpty())
    }

    @Test
    fun `the newest offer is at the top`() {
        val offers = listOf(offer("old", createdAt = now - 3 * day), offer("new", createdAt = now))
        assertEquals(listOf("new", "old"), OfferInbox.visible(offers, now).map { it.id })
    }

    @Test
    fun `the countdown is whole days left, and never negative`() {
        assertEquals(30, offer("fresh").daysLeft(now))
        assertEquals(1, offer("nearly", createdAt = now - 29 * day).daysLeft(now))
        assertEquals(0, offer("gone", createdAt = now - 40 * day).daysLeft(now))
    }
}


/**
 * The sport an offer names is a stranger's string (decisions-v0.2 §15).
 *
 * `Sport.fromId` threw on anything it had not heard of, and the throw landed
 * inside the accept path, where the only thing left to do with it was put an
 * exception message in a snackbar. An offer this build cannot make a claim
 * from is now refused where it arrives.
 */
class OfferSportTest {

    private val key = dev.forgesworn.skative.protocol.ClipCrypto.randomKey()

    private fun offer(sport: String) = dev.forgesworn.skative.protocol.ClipOffer(
        id = "offer-1",
        sport = sport,
        trick = "kickflip",
        context = "ledge",
        modifiers = emptyList(),
        label = "Kickflip on the ledge",
        performed = "2026-09-05",
        urls = listOf("https://blossom.example/blob"),
        image = null,
        spot = null,
        train = "train-1",
        segment = dev.forgesworn.skative.protocol.TrainSegments.Span(0, 3_000),
        filmerPubkey = "f".repeat(64),
        clipKey = dev.forgesworn.skative.protocol.ClipCrypto.ClipKey(
            blobHash = "a".repeat(64),
            keyHex = key.toHex(),
            caption = "",
        ),
    )

    @Test
    fun `an offer for a sport this build knows resolves to it`() {
        assertEquals(dev.forgesworn.skative.core.Sport.SCOOTER, OfferSport.of(offer("scooter")))
    }

    @Test
    fun `an offer for a sport nobody has a catalogue for is not written`() {
        assertNull(OfferSport.of(offer("unicycle")))
        assertNull(OfferSport.of(offer("")))
    }
}
