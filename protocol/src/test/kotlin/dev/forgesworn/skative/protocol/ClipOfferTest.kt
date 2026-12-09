package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipOfferTest {

    private val filmer = KeyGen.randomSigner()
    private val rider = KeyGen.randomSigner()

    private val key = ClipCrypto.randomKey()
    private val plaintext = ByteArray(40_000) { ((it * 17) % 251).toByte() }
    private val blob = ClipCrypto.encrypt(plaintext, key)
    private val blobHash = BlossomAuth.sha256(blob)

    private fun clipKey(caption: String = "your one, mate") =
        ClipCrypto.ClipKey(blobHash = blobHash, keyHex = key.toHex(), caption = caption)

    private fun offer(clipKey: ClipCrypto.ClipKey = clipKey()) = ClipOffer(
        id = "offer-1",
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        modifiers = listOf("switch"),
        label = "Switch kickflip on the ledge",
        performed = "2026-09-05",
        urls = listOf("https://blossom.example/$blobHash"),
        image = "https://blossom.example/sticker.jpg",
        spot = "osm:way:123",
        train = "train-9",
        segment = TrainSegments.Span(4_000, 9_500),
        filmerPubkey = filmer.pubkeyHex,
        clipKey = clipKey,
    )

    /**
     * §15's offer said nothing about how the segment went, so a bail the
     * filmer had marked on the timeline became a landed claim the moment the
     * rider accepted it. The tag is the fix, and this is the round trip.
     */
    @Test
    fun `the outcome the filmer tagged rides on the wire and comes back`() {
        ClaimOutcome.entries.forEach { outcome ->
            val tags = offer().copy(outcome = outcome).toTags()
            assertTrue(
                listOf(ClaimOutcome.OUTCOME_TAG, outcome.tagValue) in tags,
                "an offer must say ${outcome.tagValue} outright, landed included",
            )
            val parsed = ClipOffer.parse(
                UnsignedEvent(
                    kind = ClipOffer.KIND,
                    createdAt = 1,
                    tags = tags,
                    content = clipKey().toJson().toString(),
                ),
            )
            assertEquals(outcome, parsed?.outcome)
        }
    }

    @Test
    fun `an offer from before the tag existed reads as landed`() {
        val older = offer().toTags().filterNot { it.firstOrNull() == ClaimOutcome.OUTCOME_TAG }
        val parsed = ClipOffer.parse(
            UnsignedEvent(
                kind = ClipOffer.KIND,
                createdAt = 1,
                tags = older,
                content = clipKey().toJson().toString(),
            ),
        )
        assertEquals(ClaimOutcome.LANDED, parsed?.outcome, "saying nothing has always meant landed")
    }

    /**
     * The outcome is outside [SkativeClaim.contentHash] -- only the trick, its
     * context and modifiers, the date and the clip's hash are in there -- so
     * adding it must not move the hash the offer predicts, or the filmer's
     * automatic witnessed-in-person vouch (§15) would name a hash the rider's
     * claim never has.
     */
    @Test
    fun `the outcome does not move the hash the offer predicts`() {
        assertEquals(
            offer().copy(outcome = ClaimOutcome.LANDED).contentHash(),
            offer().copy(outcome = ClaimOutcome.BAIL).contentHash(),
        )
    }

    @Test
    fun `the claim an accepted offer becomes carries the filmer's outcome`() {
        val claim = offer().copy(outcome = ClaimOutcome.FAIL).toClaim("claim-1")
        assertEquals(ClaimOutcome.FAIL, claim.outcome)
        assertTrue(listOf("t", SkativeClaim.FAIL_HASHTAG) in claim.toTags())
    }

    @Test
    fun `the sticker's own hash rides with its url`() {
        val stickerHash = "b".repeat(64)
        val tags = offer().copy(imageHash = stickerHash).toTags()
        assertTrue(listOf("imagex", stickerHash) in tags)

        // And it comes back, so the rider's device can check the picture it
        // was handed is the picture the filmer sent.
        val parsed = ClipOffer.parse(
            UnsignedEvent(
                kind = ClipOffer.KIND,
                createdAt = 1,
                tags = tags,
                content = clipKey().toJson().toString(),
            ),
        )
        assertEquals(stickerHash, parsed?.imageHash)
    }

    @Test
    fun `an offer with no sticker hash is still an offer`() {
        assertTrue(offer().toTags().none { it.firstOrNull() == "imagex" })
        assertNull(
            ClipOffer.parse(
                UnsignedEvent(
                    kind = ClipOffer.KIND,
                    createdAt = 1,
                    tags = offer().toTags(),
                    content = clipKey().toJson().toString(),
                ),
            )?.imageHash,
        )
    }

    @Test
    fun `a sticker hash that is not a sha256 is dropped, not obeyed`() {
        val parsed = ClipOffer.parse(
            UnsignedEvent(
                kind = ClipOffer.KIND,
                createdAt = 1,
                tags = offer().toTags() + listOf(listOf("imagex", "not-a-hash")),
                content = clipKey().toJson().toString(),
            ),
        )
        assertNull(parsed?.imageHash)
    }

    @Test
    fun `the tags are the ones section 15 lists`() {
        assertEquals(
            listOf(
                listOf("d", "offer-1"),
                listOf("sport", "skate"),
                listOf("trick", "kickflip"),
                listOf("context", "ledge"),
                listOf("m", "switch"),
                listOf("label", "Switch kickflip on the ledge"),
                listOf("performed", "2026-09-05"),
                listOf("spot", "osm:way:123"),
                listOf("x", blobHash),
                listOf("url", "https://blossom.example/$blobHash"),
                listOf("image", "https://blossom.example/sticker.jpg"),
                listOf("train", "train-9"),
                listOf("segment", "4000|9500"),
                listOf("filmer", filmer.pubkeyHex),
                // §20a's outcome, said outright even when it is landed: this
                // goes to one friend rather than into the open feed.
                listOf("outcome", "landed"),
                listOf("client", "skative"),
            ),
            offer().toTags(),
        )
    }

    @Test
    fun `the key material is the content, in the format a friends claim uses`() {
        val rumor = offer().toUnsigned(createdAt = 1_757_030_400)

        assertEquals(ClipOffer.KIND, rumor.kind)
        assertEquals(30583, rumor.kind)
        assertEquals(clipKey().toJson().toString(), rumor.content)
        // The caption travels inside the key material, never in the tags.
        assertTrue(rumor.tags.flatten().none { it.contains("your one") })
    }

    @Test
    fun `an offer round trips through a gift wrap and the key opens the clip`() = runTest {
        val original = offer()
        val wrap = Nip59.wrap(original.toUnsigned(createdAt = 1_757_030_400), filmer, rider.pubkeyHex)

        val (rumor, sender) = Nip59.unwrap(wrap, rider)
        assertEquals(filmer.pubkeyHex, sender)

        val parsed = ClipOffer.parse(rumor)!!
        assertEquals(original, parsed)
        assertEquals(sender, parsed.filmerPubkey)
        assertEquals("your one, mate", parsed.caption)
        assertEquals(blobHash, parsed.blobHash)
        assertContentEquals(plaintext, ClipCrypto.decrypt(blob, parsed.clipKey.key()))
    }

    @Test
    fun `a signed offer parses the same as its rumor`() = runTest {
        val event = filmer.sign(offer().toUnsigned(createdAt = 1_757_030_400))
        assertEquals(offer(), ClipOffer.parse(event))
    }

    @Test
    fun `an offer with only the required tags round trips`() {
        val bare = ClipOffer(
            id = "offer-2",
            sport = "scooter",
            trick = "tailwhip",
            train = "train-9",
            segment = TrainSegments.Span(0, 3_000),
            filmerPubkey = filmer.pubkeyHex,
            clipKey = ClipCrypto.ClipKey(blobHash = blobHash, keyHex = key.toHex()),
        )
        assertEquals(bare, ClipOffer.parse(bare.toUnsigned(createdAt = 1)))
        assertEquals("", bare.caption)
    }

    @Test
    fun `anything malformed parses to null`() {
        val good = offer().toUnsigned(createdAt = 1)

        fun without(tag: String) = good.copy(tags = good.tags.filterNot { it[0] == tag })
        fun replacing(tag: String, value: String) =
            good.copy(tags = good.tags.map { if (it[0] == tag) listOf(tag, value) else it })

        listOf(
            "the wrong kind" to good.copy(kind = SkativeClaim.KIND),
            "no d tag" to without("d"),
            "no sport" to without("sport"),
            "no trick" to without("trick"),
            "no train" to without("train"),
            "no segment" to without("segment"),
            "a malformed segment" to replacing("segment", "9500|4000"),
            "no filmer" to without("filmer"),
            "a filmer that is not a pubkey" to replacing("filmer", "the bloke with the camera"),
            "no x tag" to without("x"),
            // The x tag and the key material name different blobs: the rider
            // would download a file the key cannot open.
            "an x tag the key material disagrees with" to replacing("x", "b".repeat(64)),
            "no key material" to good.copy(content = ""),
            "key material that is not JSON" to good.copy(content = "not json"),
            "key material with no key" to good.copy(content = """{"x":"$blobHash"}"""),
        ).forEach { (why, rumor) -> assertNull(ClipOffer.parse(rumor), "expected null for $why") }
    }

    @Test
    fun `a bad date is dropped rather than losing the offer`() {
        val good = offer().toUnsigned(createdAt = 1)
        val rumor = good.copy(tags = good.tags.map { if (it[0] == "performed") listOf("performed", "yesterday") else it })
        assertNull(ClipOffer.parse(rumor)?.performed)
    }

    @Test
    fun `an offer expires thirty days after it was made`() {
        val madeAt = 1_757_030_400L
        assertEquals(30L * 24 * 60 * 60, ClipOffer.EXPIRY_SECONDS)
        assertEquals(madeAt + ClipOffer.EXPIRY_SECONDS, ClipOffer.expiresAt(madeAt))

        assertTrue(!ClipOffer.hasExpired(madeAt, nowSeconds = madeAt))
        assertTrue(!ClipOffer.hasExpired(madeAt, nowSeconds = madeAt + ClipOffer.EXPIRY_SECONDS - 1))
        assertTrue(ClipOffer.hasExpired(madeAt, nowSeconds = madeAt + ClipOffer.EXPIRY_SECONDS))
        assertTrue(ClipOffer.hasExpired(madeAt, nowSeconds = madeAt + ClipOffer.EXPIRY_SECONDS + 1))
    }

    @Test
    fun `the offer predicts the hash of the claim the rider will make`() {
        val offer = offer()
        val claim = offer.toClaim("claim-77")

        assertEquals(claim.contentHash(), offer.contentHash())
        assertEquals(
            SkativeClaim(
                id = "claim-77",
                sport = "skate",
                trick = "kickflip",
                context = "ledge",
                modifiers = listOf("switch"),
                performed = "2026-09-05",
                clipHash = blobHash,
            ).contentHash(),
            offer.contentHash(),
        )
    }

    @Test
    fun `the claim the rider makes is private and carries the caption`() {
        val claim = offer().toClaim("claim-77")

        assertEquals(Visibility.PRIVATE, claim.visibility)
        assertEquals("your one, mate", claim.caption)
        assertEquals(blobHash, claim.clipHash)
        assertEquals("osm:way:123", claim.spot)
        assertEquals(listOf("https://blossom.example/$blobHash"), claim.urls)
    }

    @Test
    fun `the addressable coordinate names the filmer`() {
        assertEquals("30583:${filmer.pubkeyHex}:offer-1", offer().address(filmer.pubkeyHex))
    }
}
