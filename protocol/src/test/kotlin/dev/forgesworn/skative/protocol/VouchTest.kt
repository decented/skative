package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VouchTest {

    private val claimant = KeyGen.randomSigner()
    private val voucher = KeyGen.randomSigner()

    private val claim = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        modifiers = listOf("switch"),
        performed = "2026-09-05",
        clipHash = "a".repeat(64),
        visibility = Visibility.PUBLIC,
    )

    private fun vouch(
        method: VouchMethod = VouchMethod.WITNESSED_IN_PERSON,
        clean: Boolean = true,
    ) = Vouch(
        claimAddress = claim.address(claimant.pubkeyHex),
        claimantPubkey = claimant.pubkeyHex,
        claimContentHash = claim.contentHash(),
        method = method,
        clean = clean,
        relayHint = "wss://relay.trotters.cc",
        summary = "Watched it land",
    )

    @Test
    fun `tags follow NIP-VA plus the Skative binding tags`() {
        assertEquals(
            listOf(
                listOf("d", "assertion:30580:${claimant.pubkeyHex}:claim-1"),
                listOf("type", "vouch"),
                listOf("p", claimant.pubkeyHex),
                listOf("a", "30580:${claimant.pubkeyHex}:claim-1", "wss://relay.trotters.cc", "assertion"),
                listOf("L", "nip-va"),
                listOf("l", "vouch", "nip-va"),
                listOf("method", "witnessed-in-person"),
                listOf("hash", claim.contentHash()),
                listOf("clean", "true"),
                listOf("summary", "Watched it land"),
                listOf("client", "skative"),
            ),
            vouch().toTags(),
        )
    }

    @Test
    fun `the assertion marker sits at index three even with no relay hint`() {
        val tags = vouch().copy(relayHint = null).toTags()
        val a = tags.first { it[0] == "a" }
        assertEquals(4, a.size)
        assertEquals("", a[2])
        assertEquals("assertion", a[3])
    }

    @Test
    fun `a vouch with no clean tag is not clean`() {
        assertTrue(vouch(clean = false).toTags().none { it[0] == "clean" })
    }

    @Test
    fun `a signed vouch round trips and parses as a NIP-VA attestation`() = runTest {
        val original = vouch(method = VouchMethod.WATCHED_VIDEO)
        val event = voucher.sign(original.toUnsigned(createdAt = 1_757_030_400))

        assertEquals(Vouch.KIND, event.kind)
        assertTrue(event.verify())
        assertEquals(original, Vouch.parse(event))

        val generic = NipVa.parse(event)!!
        assertTrue(generic.isValid())
        assertEquals("vouch", generic.type)
        assertEquals(claim.address(claimant.pubkeyHex), generic.assertionAddress)
        assertEquals(claimant.pubkeyHex, generic.subject)
        assertEquals("30580:${claimant.pubkeyHex}:claim-1", generic.identifier)
    }

    @Test
    fun `a vouch delivered as a gift-wrapped rumor round trips`() = runTest {
        val original = vouch()
        val wrap = Nip59.wrap(original.toUnsigned(createdAt = 1_757_030_400), voucher, claimant.pubkeyHex)
        val (rumor, sender) = Nip59.unwrap(wrap, claimant)

        assertEquals(voucher.pubkeyHex, sender)
        assertEquals(original, Vouch.parse(rumor))
    }

    @Test
    fun `a vouch stands for the claim it was made against`() {
        assertTrue(vouch().standsFor(claim, claimant.pubkeyHex))
    }

    /**
     * Hex is hex whatever case it arrived in (`Hex.kt`).
     *
     * The `a` tag was kept exactly as the sender spelled it while the two
     * fields either side of it were normalised, and `standsFor` then compared
     * it with `==` against `SkativeClaim.address`, which lower-cases. Skative's
     * own vouches were safe because it builds the address itself; a vouch off
     * any client that upper-cases its hex stood for nothing -- dropped in
     * silence, no counter, nothing on screen.
     */
    @Test
    fun `a vouch whose a tag shouts its pubkey still stands`() {
        val shouted = claimant.pubkeyHex.uppercase()
        val rumor = UnsignedEvent(
            kind = Vouch.KIND,
            createdAt = 1_757_030_400,
            tags = listOf(
                listOf("d", "assertion:30580:$shouted:claim-1"),
                listOf("type", "vouch"),
                listOf("p", shouted),
                listOf("a", "30580:$shouted:claim-1", "", "assertion"),
                listOf("L", "nip-va"),
                listOf("l", "vouch", "nip-va"),
                listOf("method", "watched-video"),
                listOf("hash", claim.contentHash().uppercase()),
            ),
            content = "",
        )

        val parsed = Vouch.parse(rumor)!!
        assertEquals(claim.address(claimant.pubkeyHex), parsed.claimAddress, "stored lower-case, like its neighbours")
        assertTrue(parsed.standsFor(claim, claimant.pubkeyHex))
        assertTrue(parsed.standsFor(claim, shouted), "and asked in either case")
    }

    @Test
    fun `re-tagging the claim orphans the vouch`() {
        val v = vouch()
        assertFalse(v.standsFor(claim.copy(trick = "heelflip"), claimant.pubkeyHex))
        assertFalse(v.standsFor(claim.copy(context = "rail"), claimant.pubkeyHex))
        assertFalse(v.standsFor(claim.copy(modifiers = listOf("nollie")), claimant.pubkeyHex))
        assertFalse(v.standsFor(claim.copy(performed = "2026-09-04"), claimant.pubkeyHex))
        assertFalse(v.standsFor(claim.copy(clipHash = "b".repeat(64)), claimant.pubkeyHex))
    }

    @Test
    fun `editing the caption or re-uploading the clip does not orphan the vouch`() {
        val v = vouch()
        assertTrue(v.standsFor(claim.copy(caption = "second go"), claimant.pubkeyHex))
        assertTrue(v.standsFor(claim.copy(urls = listOf("https://elsewhere.example/x.mp4")), claimant.pubkeyHex))
        assertTrue(v.standsFor(claim.copy(visibility = Visibility.FRIENDS), claimant.pubkeyHex))
    }

    @Test
    fun `a vouch pointing at a different claim does not stand`() {
        assertFalse(vouch().standsFor(claim.copy(id = "claim-2"), claimant.pubkeyHex))
        assertFalse(vouch().standsFor(claim, voucher.pubkeyHex))
    }

    @Test
    fun `the parser is lenient and never throws`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        fun event(kind: Int, tags: List<List<String>>) =
            signer.signBlocking(UnsignedEvent(kind = kind, createdAt = 1, tags = tags), ByteArray(32))

        val good = vouch().toTags()
        assertNull(Vouch.parse(event(1, good)), "wrong kind")
        assertNull(Vouch.parse(event(31000, good.filterNot { it[0] == "a" })), "no assertion reference")
        assertNull(Vouch.parse(event(31000, good.filterNot { it[0] == "p" })), "no claimant")
        assertNull(Vouch.parse(event(31000, good.filterNot { it[0] == "hash" })), "no hash")
        assertNull(Vouch.parse(event(31000, good.filterNot { it[0] == "method" })), "no method")
        assertNull(Vouch.parse(event(31000, good.filterNot { it[0] == "type" })), "no type")
        assertNull(Vouch.parse(event(31000, emptyList())))
        assertNull(Vouch.parse(event(31000, listOf(listOf("d")))))
    }

    @Test
    fun `a vouch whose d names another claim is not a vouch`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        fun event(tags: List<List<String>>) =
            signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = tags), ByteArray(32))

        val good = vouch().toTags()
        val elsewhere = good.map { if (it[0] == "d") listOf("d", "assertion:30580:${claimant.pubkeyHex}:claim-2") else it }
        assertNull(Vouch.parse(event(elsewhere)), "a second slot for the same claim")
        assertNull(Vouch.parse(event(good.filterNot { it[0] == "d" })), "no slot at all")
        val legacy = good.map { if (it[0] == "d") listOf("d", "vouch:30580:${claimant.pubkeyHex}:claim-1") else it }
        assertTrue(Vouch.parse(event(legacy)) != null, "the brief's d reading still names the claim")
    }

    @Test
    fun `a revocation names the claim it takes back`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val address = claim.address(claimant.pubkeyHex)
        val revoked = signer.signBlocking(
            UnsignedEvent(
                kind = 31000,
                createdAt = 2,
                tags = listOf(
                    listOf("d", "assertion:$address"),
                    listOf("type", "vouch"),
                    listOf("p", claimant.pubkeyHex),
                    listOf("status", NipVa.STATUS_REVOKED),
                ),
            ),
            ByteArray(32),
        )
        assertNull(Vouch.parse(revoked), "a revocation is not counted")
        assertEquals(address, Vouch.revokedClaimAddress(revoked))
        assertNull(Vouch.revokedClaimAddress(signer.signBlocking(vouch().toUnsigned(createdAt = 1), ByteArray(32))))
    }

    @Test
    fun `a malformed hash, method or address is refused`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        fun withTag(name: String, value: String): NostrEvent {
            val tags = vouch().toTags().map { if (it[0] == name) listOf(name, value) else it }
            return signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = tags), ByteArray(32))
        }
        assertNull(Vouch.parse(withTag("hash", "not-a-hash")))
        assertNull(Vouch.parse(withTag("method", "heard-about-it")))

        val wrongKindAddress = vouch().toTags().map {
            if (it[0] == "a") listOf("a", "30023:${claimant.pubkeyHex}:claim-1", "", "assertion") else it
        }
        assertNull(
            Vouch.parse(signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = wrongKindAddress), ByteArray(32))),
        )
    }

    @Test
    fun `a p tag naming someone other than the claim's author is refused`() {
        // The `p` tag says who is being vouched for and the `a` tag says which
        // claim. A vouch whose two halves disagree names a claim its subject
        // never made, and counting it would let anyone credit a stranger's
        // trick to whoever they liked.
        val impostor = KeyGen.randomSigner()
        val tags = vouch().toTags().map { tag ->
            if (tag[0] == "p") listOf("p", impostor.pubkeyHex) else tag
        }
        val rumor = UnsignedEvent(kind = Vouch.KIND, createdAt = 1_760_000_000, tags = tags, content = "")

        assertNull(Vouch.parse(rumor))
    }

    @Test
    fun `a p tag matching the claim's author in another case still parses`() {
        val tags = vouch().toTags().map { tag ->
            if (tag[0] == "p") listOf("p", claimant.pubkeyHex.uppercase()) else tag
        }
        val rumor = UnsignedEvent(kind = Vouch.KIND, createdAt = 1_760_000_000, tags = tags, content = "")

        assertEquals(claimant.pubkeyHex, Vouch.parse(rumor)?.claimantPubkey)
    }

    @Test
    fun `a revoked vouch does not parse as a live one`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val tags = vouch().toTags() + listOf(listOf("status", "revoked"))
        val event = signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = tags), ByteArray(32))
        assertNull(Vouch.parse(event))
        // The generic layer still reads it, so a client can say "revoked".
        assertTrue(NipVa.parse(event)!!.revoked)
    }

    @Test
    fun `both d-tag readings resolve to the same address`() {
        val address = claim.address(claimant.pubkeyHex)
        assertEquals(address, Vouch.addressFromDTag("assertion:$address"))
        assertEquals(address, Vouch.addressFromDTag("vouch:$address"))
        assertNull(Vouch.addressFromDTag(address))
        assertNull(Vouch.addressFromDTag("assertion:"))
    }

    @Test
    fun `a vouch that has run out is no longer active`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val tags = vouch().toTags() + listOf(listOf("expiration", "1000"))
        val event = signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = tags), ByteArray(32))

        val parsed = Vouch.parse(event)!!
        // Parsing does not depend on the clock: the same event has to parse
        // the same way today and tomorrow.
        assertEquals(1000L, parsed.expiration)
        assertTrue(parsed.isActive(nowSeconds = 999))
        assertFalse(parsed.isActive(nowSeconds = 1000))
        assertFalse(parsed.isActive(nowSeconds = 5000))
    }

    @Test
    fun `a vouch that has not started yet is not active either`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val tags = vouch().toTags() + listOf(listOf("valid_from", "2000"), listOf("valid_to", "3000"))
        val event = signer.signBlocking(UnsignedEvent(kind = 31000, createdAt = 1, tags = tags), ByteArray(32))

        val parsed = Vouch.parse(event)!!
        assertFalse(parsed.isActive(nowSeconds = 1999))
        assertTrue(parsed.isActive(nowSeconds = 2000))
        assertFalse(parsed.isActive(nowSeconds = 3000))
    }

    @Test
    fun `a vouch with no window at all stands forever`() {
        assertTrue(vouch().isActive(nowSeconds = Long.MAX_VALUE))
    }

    @Test
    fun `a window survives the round trip through the tags`() {
        val dated = vouch().copy(expiration = 1_800_000_000L, validFrom = 1_700_000_000L)
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val event = signer.signBlocking(
            UnsignedEvent(kind = 31000, createdAt = 1, tags = dated.toTags()),
            ByteArray(32),
        )
        val parsed = Vouch.parse(event)!!
        assertEquals(1_800_000_000L, parsed.expiration)
        assertEquals(1_700_000_000L, parsed.validFrom)
        assertNull(parsed.validTo)
    }
}
