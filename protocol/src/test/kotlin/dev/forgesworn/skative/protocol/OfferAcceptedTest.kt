package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfferAcceptedTest {

    private val filmer = KeyGen.randomSigner()
    private val rider = KeyGen.randomSigner()

    private val key = ClipCrypto.randomKey()
    private val blobHash = BlossomAuth.sha256(ClipCrypto.encrypt(ByteArray(64), key))

    private val offer = ClipOffer(
        id = "offer-1",
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        performed = "2026-09-05",
        train = "train-9",
        segment = TrainSegments.Span(4_000, 9_500),
        filmerPubkey = filmer.pubkeyHex,
        clipKey = ClipCrypto.ClipKey(blobHash = blobHash, keyHex = key.toHex(), caption = "yours"),
    )

    private val claim = offer.toClaim("claim-77")

    private fun accepted() = OfferAccepted(
        offerId = offer.id,
        claimAddress = claim.address(rider.pubkeyHex),
        claimContentHash = claim.contentHash(),
        filmerPubkey = filmer.pubkeyHex,
    )

    @Test
    fun `the tags are the offer id, the new claim, its hash and the filmer`() {
        assertEquals(
            listOf(
                listOf("d", "offer-1"),
                listOf("a", "30580:${rider.pubkeyHex}:claim-77"),
                listOf("hash", claim.contentHash()),
                listOf("p", filmer.pubkeyHex),
                listOf("client", "skative"),
            ),
            accepted().toTags(),
        )
        assertEquals(30584, OfferAccepted.KIND)
        assertEquals("30584:${rider.pubkeyHex}:offer-1", accepted().address(rider.pubkeyHex))
    }

    @Test
    fun `an acceptance round trips gift-wrapped back to the filmer`() = runTest {
        val original = accepted()
        val wrap = Nip59.wrap(original.toUnsigned(createdAt = 1_757_030_400), rider, filmer.pubkeyHex)

        val (rumor, sender) = Nip59.unwrap(wrap, filmer)
        assertEquals(rider.pubkeyHex, sender)

        val parsed = OfferAccepted.parse(rumor)!!
        assertEquals(original, parsed)
        assertEquals(rider.pubkeyHex, parsed.riderPubkey)
    }

    @Test
    fun `a signed acceptance parses the same as its rumor`() = runTest {
        val event = rider.sign(accepted().toUnsigned(createdAt = 1_757_030_400))
        assertEquals(accepted(), OfferAccepted.parse(event))
    }

    @Test
    fun `an acceptance answers the offer whose claim it predicted`() {
        assertTrue(accepted().matches(offer))
        assertFalse(accepted().copy(offerId = "offer-2").matches(offer))
        // The rider re-tagged the trick before accepting, so the hash the
        // filmer would vouch for is not the one the offer described.
        assertFalse(accepted().copy(claimContentHash = "c".repeat(64)).matches(offer))
        assertTrue(accepted().matches(offer.copy(label = "a nicer name")))
        assertFalse(accepted().matches(offer.copy(trick = "heelflip")))
    }

    @Test
    fun `anything malformed parses to null`() {
        val good = accepted().toUnsigned(createdAt = 1)

        fun without(tag: String) = good.copy(tags = good.tags.filterNot { it[0] == tag })
        fun replacing(tag: String, value: String) =
            good.copy(tags = good.tags.map { if (it[0] == tag) listOf(tag, value) else it })

        listOf(
            "the wrong kind" to good.copy(kind = ClipOffer.KIND),
            "no d tag" to without("d"),
            "no claim address" to without("a"),
            "an address that is not a claim" to replacing("a", "30583:${rider.pubkeyHex}:offer-1"),
            "an address that is not an address" to replacing("a", "claim-77"),
            "no hash" to without("hash"),
            "a hash that is not a sha256" to replacing("hash", "nope"),
            "no filmer" to without("p"),
            "a filmer that is not a pubkey" to replacing("p", "the bloke with the camera"),
        ).forEach { (why, rumor) -> assertNull(OfferAccepted.parse(rumor), "expected null for $why") }
    }
}
