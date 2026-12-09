package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SponsorRequestTest {

    private val rider = LocalSigner("6".repeat(63) + "1")
    private val brandOwner = LocalSigner("7".repeat(63) + "1")

    private val request = SponsorRequest(
        id = "req-2026-09-07-01",
        brandId = "brand:zero-skateboards",
        brandOwnerPubkey = brandOwner.pubkeyHex,
        note = "Been riding your boards for two years, here's my profile.",
    )

    @Test
    fun `the kind is 30586, which no other Skative kind uses`() {
        assertEquals(30586, SponsorRequest.KIND)
        val taken = listOf(
            SkativeKinds.CLAIM,
            SkativeKinds.SPOT,
            SkativeKinds.CLIP_OFFER,
            SkativeKinds.OFFER_ACCEPTED,
            SkativeKinds.EVIDENCE,
            SkativeKinds.RELEASE,
        )
        assertNull(taken.firstOrNull { it == SponsorRequest.KIND })
    }

    @Test
    fun `tags name the request, the brand and the owner it goes to`() {
        assertEquals(
            listOf(
                listOf("d", "req-2026-09-07-01"),
                listOf("brand", "brand:zero-skateboards"),
                listOf("p", brandOwner.pubkeyHex),
                listOf("client", "skative"),
            ),
            request.toTags(),
        )
    }

    @Test
    fun `the note is the rumor's content`() {
        val rumor = request.toUnsigned(1_700_000_000)
        assertEquals(30586, rumor.kind)
        assertEquals("Been riding your boards for two years, here's my profile.", rumor.content)
    }

    @Test
    fun `a request survives the gift wrap it is meant to travel in`() = runTest {
        val wrap = Nip59.wrap(request.toUnsigned(1_700_000_000), rider, brandOwner.pubkeyHex)
        val (rumor, sender) = Nip59.unwrap(wrap, brandOwner)
        assertEquals(rider.pubkeyHex, sender)
        assertEquals(request, SponsorRequest.parse(rumor))
    }

    @Test
    fun `a request read straight off a relay parses too`() {
        val signed = rider.signBlocking(request.toUnsigned(1_700_000_000))
        assertEquals(request, SponsorRequest.parse(signed))
    }

    @Test
    fun `a request with no brand is not a request`() {
        assertNull(SponsorRequest.parseTags(request.toTags().filterNot { it[0] == "brand" }, ""))
    }

    @Test
    fun `a request with no id is not a request`() {
        assertNull(SponsorRequest.parseTags(request.toTags().filterNot { it[0] == "d" }, ""))
    }

    @Test
    fun `a request addressed to nobody is not a request`() {
        assertNull(SponsorRequest.parseTags(request.toTags().filterNot { it[0] == "p" }, ""))
    }

    @Test
    fun `a p tag that is not a pubkey is not a request`() {
        val tags = request.toTags().map { if (it[0] == "p") listOf("p", "zero@example.com") else it }
        assertNull(SponsorRequest.parseTags(tags, ""))
    }

    @Test
    fun `the wrong kind is not a request`() {
        val other = rider.signBlocking(UnsignedEvent(kind = 1, createdAt = 1, tags = request.toTags(), content = ""))
        assertNull(SponsorRequest.parse(other))
    }

    @Test
    fun `a note is optional, because the brand can just look the rider up`() {
        val bare = request.copy(note = "")
        val parsed = assertNotNull(SponsorRequest.parse(rider.signBlocking(bare.toUnsigned())))
        assertEquals("", parsed.note)
    }
}
