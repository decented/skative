package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FilmerVouchTest {

    private val filmer = KeyGen.randomSigner()
    private val rider = KeyGen.randomSigner()

    private val key = ClipCrypto.randomKey()
    private val blobHash = BlossomAuth.sha256(ClipCrypto.encrypt(ByteArray(64), key))

    private val offer = ClipOffer(
        id = "offer-1",
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        modifiers = listOf("switch"),
        performed = "2026-09-05",
        train = "train-9",
        segment = TrainSegments.Span(4_000, 9_500),
        filmerPubkey = filmer.pubkeyHex,
        clipKey = ClipCrypto.ClipKey(blobHash = blobHash, keyHex = key.toHex()),
    )

    private val claim = offer.toClaim("claim-77")

    private val accepted = OfferAccepted(
        offerId = offer.id,
        claimAddress = claim.address(rider.pubkeyHex),
        claimContentHash = claim.contentHash(),
        filmerPubkey = filmer.pubkeyHex,
    )

    @Test
    fun `the vouch the acceptance earns names the rider's claim and its hash`() {
        val vouch = FilmerVouch.forAcceptance(accepted)!!

        assertEquals(claim.address(rider.pubkeyHex), vouch.claimAddress)
        assertEquals(rider.pubkeyHex, vouch.claimantPubkey)
        assertEquals(claim.contentHash(), vouch.claimContentHash)
        assertEquals(VouchMethod.WITNESSED_IN_PERSON, vouch.method)
        assertTrue(vouch.standsFor(claim, rider.pubkeyHex))
    }

    @Test
    fun `the role tag rides on the vouch's own tags, ahead of client`() {
        val vouch = FilmerVouch.forAcceptance(accepted)!!
        val tags = FilmerVouch.toTags(vouch)

        // Everything Vouch decides is left exactly as Vouch wrote it.
        assertEquals(vouch.toTags().filterNot { it[0] == "role" }, tags.filterNot { it[0] == "role" })
        assertEquals(listOf("role", "filmer"), tags[tags.size - 2])
        assertEquals(listOf("client", "skative"), tags.last())
    }

    @Test
    fun `a signed filmer vouch is an ordinary vouch to anyone reading it`() = runTest {
        val vouch = FilmerVouch.forAcceptance(accepted)!!
        val event = filmer.sign(FilmerVouch.toUnsigned(vouch, createdAt = 1_757_030_400))

        assertEquals(Vouch.KIND, event.kind)
        assertEquals(31000, event.kind)
        assertTrue(event.verify())

        val parsed = Vouch.parse(event)!!
        assertEquals(vouch, parsed)
        assertEquals(VouchMethod.WITNESSED_IN_PERSON, parsed.method)
        assertEquals(claim.contentHash(), parsed.claimContentHash)
        assertTrue(NipVa.parse(event)!!.isValid())
        assertTrue(FilmerVouch.isFilmerVouch(event))
        assertEquals("filmer", NipVa.parse(event)!!.tagValue("role"))
    }

    @Test
    fun `the vouch round trips gift-wrapped to the rider`() = runTest {
        val vouch = FilmerVouch.forAcceptance(accepted)!!
        val wrap = Nip59.wrap(FilmerVouch.toUnsigned(vouch, createdAt = 1_757_030_400), filmer, rider.pubkeyHex)

        val (rumor, sender) = Nip59.unwrap(wrap, rider)
        assertEquals(filmer.pubkeyHex, sender)
        assertEquals(vouch, Vouch.parse(rumor))
        assertTrue(FilmerVouch.isFilmerVouch(rumor))
        assertTrue(Vouch.parse(rumor)!!.standsFor(claim, rider.pubkeyHex))
    }

    @Test
    fun `a vouch with no role is not a filmer vouch`() = runTest {
        val vouch = FilmerVouch.forAcceptance(accepted)!!
        assertFalse(FilmerVouch.isFilmerVouch(vouch.toUnsigned(createdAt = 1)))
        assertFalse(FilmerVouch.isFilmerVouch(filmer.sign(vouch.toUnsigned(createdAt = 1))))
    }

    @Test
    fun `an acceptance that does not name a claim earns no vouch`() {
        assertNull(FilmerVouch.forAcceptance(accepted.copy(claimAddress = "claim-77")))
        assertNull(FilmerVouch.forAcceptance(accepted.copy(claimAddress = "30583:${rider.pubkeyHex}:offer-1")))
    }

    @Test
    fun `a re-tagged claim orphans the filmer's vouch, same as any other`() {
        val vouch = FilmerVouch.forAcceptance(accepted)!!
        assertFalse(vouch.standsFor(claim.copy(trick = "heelflip"), rider.pubkeyHex))
    }
}
