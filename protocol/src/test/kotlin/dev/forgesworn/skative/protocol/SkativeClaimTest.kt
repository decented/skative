package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkativeClaimTest {

    private val clipHash = "a".repeat(64)

    private val claim = SkativeClaim(
        id = "8b1f0f1e-0000-4000-8000-000000000001",
        sport = "skate",
        trick = "kickflip",
        context = "flat",
        modifiers = listOf("switch", "fakie"),
        label = "Switch fakie kickflip on flat",
        performed = "2026-09-05",
        clipHash = clipHash,
        urls = listOf("https://blossom.primal.net/$clipHash.mp4"),
        image = "https://blossom.primal.net/${"b".repeat(64)}.jpg",
        geohash = "gcpvj0duq",
        session = "session-1",
        visibility = Visibility.PUBLIC,
        caption = "third try",
    )

    @Test
    fun `tags match the decisions table`() {
        assertEquals(
            listOf(
                listOf("d", "8b1f0f1e-0000-4000-8000-000000000001"),
                listOf("sport", "skate"),
                listOf("trick", "kickflip"),
                listOf("context", "flat"),
                listOf("m", "switch"),
                listOf("m", "fakie"),
                listOf("label", "Switch fakie kickflip on flat"),
                listOf("performed", "2026-09-05"),
                listOf("x", clipHash),
                listOf("url", "https://blossom.primal.net/$clipHash.mp4"),
                listOf("image", "https://blossom.primal.net/${"b".repeat(64)}.jpg"),
                listOf("g", "gcpvj"),
                listOf("session", "session-1"),
                listOf("visibility", "public"),
                listOf("outcome", "landed"),
                listOf("client", "skative"),
            ),
            claim.toTags(),
        )
    }

    @Test
    fun `a geohash is truncated to five characters`() {
        assertEquals("gcpvj", claim.toTags().first { it[0] == "g" }[1])
        assertEquals("gc", claim.copy(geohash = "gc").toTags().first { it[0] == "g" }[1])
    }

    @Test
    fun `spot and spotname are absent by default`() {
        assertNull(claim.spot)
        assertNull(claim.spotName)
        assertTrue(claim.toTags().none { it[0] == "spot" || it[0] == "spotname" })
    }

    @Test
    fun `a claim carrying a spot round trips it`() {
        val withSpot = claim.copy(spot = "osm:way:123456", spotName = "Southbank Undercroft")
        assertEquals(listOf("spot", "osm:way:123456"), withSpot.toTags().first { it[0] == "spot" })
        assertEquals(listOf("spotname", "Southbank Undercroft"), withSpot.toTags().first { it[0] == "spotname" })

        val rumor = withSpot.toUnsigned(createdAt = 1_757_030_400)
        assertEquals(withSpot.copy(geohash = "gcpvj"), SkativeClaim.parse(rumor))
    }

    @Test
    fun `a filmer is absent by default`() {
        assertNull(claim.filmer)
        assertTrue(claim.toTags().none { it[0] == "filmer" })
        val rumor = claim.toUnsigned(createdAt = 1_757_030_400)
        assertNull(SkativeClaim.parse(rumor)!!.filmer)
    }

    @Test
    fun `a claim naming its filmer round trips it`() {
        val filmer = "c".repeat(64)
        val credited = claim.copy(filmer = filmer)
        assertEquals(listOf("filmer", filmer), credited.toTags().first { it[0] == "filmer" })

        val rumor = credited.toUnsigned(createdAt = 1_757_030_400)
        assertEquals(credited.copy(geohash = "gcpvj"), SkativeClaim.parse(rumor))
    }

    @Test
    fun `a filmer written in upper case is normalised both ways`() {
        val filmer = "C".repeat(64)
        assertEquals("c".repeat(64), claim.copy(filmer = filmer).toTags().first { it[0] == "filmer" }[1])

        val tags = claim.toTags() + listOf(listOf("filmer", filmer))
        val parsed = SkativeClaim.parse(UnsignedEvent(kind = SkativeClaim.KIND, createdAt = 1, tags = tags, content = ""))
        assertEquals("c".repeat(64), parsed!!.filmer)
    }

    @Test
    fun `a filmer that is not a pubkey is dropped, not fatal`() {
        val tags = claim.toTags() + listOf(listOf("filmer", "Alex"))
        val parsed = SkativeClaim.parse(UnsignedEvent(kind = SkativeClaim.KIND, createdAt = 1, tags = tags, content = ""))
        assertNull(parsed!!.filmer)
        assertEquals("kickflip", parsed.trick)
    }

    @Test
    fun `a signed claim round trips`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = signer.sign(claim.toUnsigned(createdAt = 1_757_030_400))

        assertEquals(SkativeClaim.KIND, event.kind)
        assertEquals("third try", event.content)
        assertTrue(event.verify())

        val parsed = SkativeClaim.parse(event)
        assertEquals(claim.copy(geohash = "gcpvj"), parsed)
        assertEquals(
            "30580:${signer.pubkeyHex}:8b1f0f1e-0000-4000-8000-000000000001",
            parsed!!.address(signer.pubkeyHex),
        )
    }

    @Test
    fun `a minimal claim round trips`() {
        val minimal = SkativeClaim(id = "c1", sport = "bmx", trick = "bunnyhop")
        val rumor = minimal.toUnsigned(createdAt = 1_757_030_400)
        assertEquals(minimal, SkativeClaim.parse(rumor))
        assertEquals(Visibility.PRIVATE, SkativeClaim.parse(rumor)!!.visibility)
    }

    @Test
    fun `the parser is lenient and never throws`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        fun event(kind: Int, tags: List<List<String>>) =
            signer.signBlocking(UnsignedEvent(kind = kind, createdAt = 1, tags = tags), ByteArray(32))

        // Wrong kind.
        assertNull(SkativeClaim.parse(event(1, listOf(listOf("d", "x"), listOf("sport", "s"), listOf("trick", "t")))))
        // Missing each of the three required tags in turn.
        assertNull(SkativeClaim.parse(event(30580, listOf(listOf("sport", "s"), listOf("trick", "t")))))
        assertNull(SkativeClaim.parse(event(30580, listOf(listOf("d", "x"), listOf("trick", "t")))))
        assertNull(SkativeClaim.parse(event(30580, listOf(listOf("d", "x"), listOf("sport", "s")))))
        // Empty values count as missing.
        assertNull(SkativeClaim.parse(event(30580, listOf(listOf("d", ""), listOf("sport", "s"), listOf("trick", "t")))))
        // Malformed tags: single-element, and no tags at all.
        assertNull(SkativeClaim.parse(event(30580, listOf(listOf("d")))))
        assertNull(SkativeClaim.parse(event(30580, emptyList())))
    }

    @Test
    fun `a malformed date or hash is dropped, not fatal`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val event = signer.signBlocking(
            UnsignedEvent(
                kind = 30580,
                createdAt = 1,
                tags = listOf(
                    listOf("d", "c1"),
                    listOf("sport", "skate"),
                    listOf("trick", "kickflip"),
                    listOf("performed", "5th September"),
                    listOf("x", "not-a-hash"),
                ),
            ),
            ByteArray(32),
        )
        val parsed = SkativeClaim.parse(event)
        assertEquals("c1", parsed!!.id)
        assertNull(parsed.performed)
        assertNull(parsed.clipHash)
    }

    @Test
    fun `an unknown visibility reads as private`() {
        val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
        val event = signer.signBlocking(
            UnsignedEvent(
                kind = 30580,
                createdAt = 1,
                tags = listOf(
                    listOf("d", "c1"),
                    listOf("sport", "skate"),
                    listOf("trick", "kickflip"),
                    listOf("visibility", "everyone-i-guess"),
                ),
            ),
            ByteArray(32),
        )
        assertEquals(Visibility.PRIVATE, SkativeClaim.parse(event)!!.visibility)
    }

    @Test
    fun `a bad performed date or clip hash is refused when building`() {
        assertFailsWith<IllegalArgumentException> { claim.copy(performed = "05-09-2026").toTags() }
        assertFailsWith<IllegalArgumentException> { claim.copy(clipHash = "beef").toTags() }
    }

    @Test
    fun `the content hash covers what a vouch is about`() {
        val base = claim.contentHash()
        assertEquals(64, base.length)

        // Re-tagging the trick, context, modifiers, date or clip changes it.
        assertNotEquals(base, claim.copy(trick = "heelflip").contentHash())
        assertNotEquals(base, claim.copy(sport = "bmx").contentHash())
        assertNotEquals(base, claim.copy(context = "ledge").contentHash())
        assertNotEquals(base, claim.copy(modifiers = listOf("switch")).contentHash())
        assertNotEquals(base, claim.copy(performed = "2026-09-04").contentHash())
        assertNotEquals(base, claim.copy(clipHash = "c".repeat(64)).contentHash())
    }

    @Test
    fun `the content hash ignores presentation and delivery`() {
        val base = claim.contentHash()
        assertEquals(base, claim.copy(caption = "different caption").contentHash())
        assertEquals(base, claim.copy(label = "different label").contentHash())
        assertEquals(base, claim.copy(urls = listOf("https://elsewhere.example/x.mp4")).contentHash())
        assertEquals(base, claim.copy(image = null).contentHash())
        assertEquals(base, claim.copy(session = "session-2").contentHash())
        assertEquals(base, claim.copy(visibility = Visibility.FRIENDS).contentHash())
        assertEquals(base, claim.copy(geohash = "u10j4").contentHash())
        // The spot is presentation, not evidence: toggling it must not orphan a vouch.
        assertEquals(base, claim.copy(spot = "osm:way:123456", spotName = "Southbank Undercroft").contentHash())
        // Nor is the credit: naming a filmer, or their confirming it a week
        // later, must not orphan a vouch already given (§3).
        assertEquals(base, claim.copy(filmer = "c".repeat(64)).contentHash())
        assertEquals(base, claim.copy(id = "another-uuid").contentHash())
        // Modifier order is not an edit.
        assertEquals(base, claim.copy(modifiers = listOf("fakie", "switch")).contentHash())
        // Hex case in the clip hash is not an edit either.
        assertEquals(base, claim.copy(clipHash = clipHash.uppercase()).contentHash())
    }

    @Test
    fun `the canonical content is a fixed key order`() {
        assertEquals(
            """{"sport":"skate","trick":"kickflip","context":"flat",""" +
                """"modifiers":["fakie","switch"],"performed":"2026-09-05","x":"$clipHash"}""",
            claim.canonicalContent(),
        )
    }

    @Test
    fun `absent optional fields are null in the canonical content`() {
        assertEquals(
            """{"sport":"bmx","trick":"bunnyhop","context":null,"modifiers":[],"performed":null,"x":null}""",
            SkativeClaim(id = "c1", sport = "bmx", trick = "bunnyhop").canonicalContent(),
        )
    }

    @Test
    fun `addresses parse back`() {
        val pubkey = "d".repeat(64)
        assertEquals(
            Triple(30580, pubkey, "claim-1"),
            SkativeClaim.parseAddress("30580:$pubkey:claim-1"),
        )
        // A d tag containing a colon survives.
        assertEquals(
            Triple(30580, pubkey, "claim:1"),
            SkativeClaim.parseAddress("30580:$pubkey:claim:1"),
        )
        listOf("", "30580", "30580:$pubkey", "x:$pubkey:c", "30580:nothex:c")
            .forEach { assertNull(SkativeClaim.parseAddress(it), "expected null for $it") }
    }
}

/**
 * The three outcomes on the claim itself (decisions v0.2 §14, §20a).
 *
 * The claim carries an explicit `outcome` tag, which is the source of truth,
 * *and* the `t` tag the NIP-71 video beside it carries and [FeedFilters.bails]
 * asks a relay for. One vocabulary, one filter, both halves of a published
 * slam -- and a build from before §20a still reads the `t`.
 */
class SkativeClaimOutcomeTest {

    private fun claim(outcome: ClaimOutcome) = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "ollie",
        context = "flat",
        performed = "2026-09-07",
        clipHash = "a".repeat(64),
        outcome = outcome,
    )

    private fun parseTags(tags: List<List<String>>) = SkativeClaim.parse(
        UnsignedEvent(kind = SkativeClaim.KIND, createdAt = 1, tags = tags, content = ""),
    )

    @Test
    fun `each outcome carries its own tags`() {
        val landed = claim(ClaimOutcome.LANDED).toTags()
        assertTrue(listOf("outcome", "landed") in landed)
        assertTrue(landed.none { it.firstOrNull() == "t" }, "a landed clip carries no hashtag of its own")

        val bail = claim(ClaimOutcome.BAIL).toTags()
        assertTrue(listOf("outcome", "bail") in bail)
        assertTrue(listOf("t", "bail") in bail)

        val fail = claim(ClaimOutcome.FAIL).toTags()
        assertTrue(listOf("outcome", "fail") in fail)
        assertTrue(listOf("t", "fail") in fail)

        // §30: the same shape §20a used for FAIL.
        val sketchy = claim(ClaimOutcome.SKETCHY).toTags()
        assertTrue(listOf("outcome", "sketchy") in sketchy)
        assertTrue(listOf("t", "sketchy") in sketchy)
    }

    @Test
    fun `every outcome round-trips through the tags`() {
        ClaimOutcome.entries.forEach { outcome ->
            assertEquals(outcome, parseTags(claim(outcome).toTags())?.outcome, "round trip for $outcome")
        }
        assertEquals(true, parseTags(claim(ClaimOutcome.BAIL).toTags())?.isBail)
        assertEquals(false, parseTags(claim(ClaimOutcome.FAIL).toTags())?.isBail)
    }

    @Test
    fun `a claim from before the outcome tag is read from its hashtag`() {
        // What a build before §20a published, and what another client copying
        // §14 would publish: the `t` tag and nothing else.
        val legacyBail = listOf(
            listOf("d", "claim-1"),
            listOf("sport", "skate"),
            listOf("trick", "ollie"),
            listOf("t", "bail"),
        )
        assertEquals(ClaimOutcome.BAIL, parseTags(legacyBail)?.outcome)

        val legacyLanded = legacyBail.dropLast(1)
        assertEquals(ClaimOutcome.LANDED, parseTags(legacyLanded)?.outcome)
    }

    @Test
    fun `the outcome tag wins over the hashtag`() {
        // A claim edited from bail to landed keeps its `t` in nobody's copy
        // but a relay's, and the explicit tag is the one that means anything.
        val disagreeing = claim(ClaimOutcome.FAIL).toTags() + listOf(listOf("t", "bail"))
        assertEquals(ClaimOutcome.FAIL, parseTags(disagreeing)?.outcome)
    }

    @Test
    fun `re-tagging a landed clip does not invalidate its vouches`() {
        // The content hash is what a vouch binds to. An outcome added to a
        // claim published before the field existed must not retroactively
        // orphan every witness's word.
        assertEquals(claim(ClaimOutcome.LANDED).contentHash(), claim(ClaimOutcome.BAIL).contentHash())
        assertEquals(claim(ClaimOutcome.LANDED).contentHash(), claim(ClaimOutcome.FAIL).contentHash())
    }

    @Test
    fun `a bail claim is a bail to the feed's own filter`() {
        fun event(outcome: ClaimOutcome) = NostrEvent(
            id = "0".repeat(64),
            pubkey = "1".repeat(64),
            createdAt = 1,
            kind = SkativeClaim.KIND,
            tags = claim(outcome).toTags(),
            content = "",
            sig = "0".repeat(128),
        )
        assertTrue(FeedFilters.isBail(event(ClaimOutcome.BAIL)))
        assertTrue(FeedFilters.isFeedEvent(event(ClaimOutcome.BAIL)))
        // §20a: a fail is not a bail, but it is what the same chip asks for.
        assertFalse(FeedFilters.isBail(event(ClaimOutcome.FAIL)))
        assertTrue(FeedFilters.bails().any { it.matches(event(ClaimOutcome.FAIL)) })
    }

    @Test
    fun `a sketchy claim is its own outcome, not the Fails and Bails chip`() {
        // §30: sketchy gets its own filter row rather than folding into
        // "Fails & Bails", which stays the two outcomes its name says.
        fun event(outcome: ClaimOutcome) = NostrEvent(
            id = "0".repeat(64),
            pubkey = "1".repeat(64),
            createdAt = 1,
            kind = SkativeClaim.KIND,
            tags = claim(outcome).toTags(),
            content = "",
            sig = "0".repeat(128),
        )
        assertTrue(FeedFilters.isSketchy(event(ClaimOutcome.SKETCHY)))
        assertFalse(FeedFilters.isBail(event(ClaimOutcome.SKETCHY)))
        assertFalse(FeedFilters.bails().any { it.matches(event(ClaimOutcome.SKETCHY)) })
        assertTrue(FeedFilters.sketchy().any { it.matches(event(ClaimOutcome.SKETCHY)) })
    }
}
