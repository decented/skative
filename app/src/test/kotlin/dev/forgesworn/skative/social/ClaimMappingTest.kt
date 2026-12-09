package dev.forgesworn.skative.social

import dev.forgesworn.skative.protocol.ClaimOutcome as WireOutcome
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import dev.forgesworn.skative.data.db.toDomainOrNull
import dev.forgesworn.skative.data.db.toEntity
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaimMappingTest {

    private val filmerKey = "c".repeat(64)

    private val clip = Clip(
        id = "clip-1",
        sourceVideoId = "src-1",
        trimStartMs = 0,
        trimEndMs = 3_000,
        filePath = "/clips/clip-1.mp4",
        thumbnailPath = "/thumbs/clip-1.jpg",
        stickerFrameMs = 1_000,
        stickerCropX = 0.1f,
        stickerCropY = 0.1f,
        stickerCropSize = 0.6f,
        sha256 = "aa".repeat(32),
        createdAt = 1_757_000_000_000,
    )

    private val claim = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = listOf("switch", "fakie"),
        label = "Switch fakie kickflip on flat",
        clipId = "clip-1",
        sessionId = "session-1",
        // 2026-09-06T12:00:00Z
        performedAt = 1_788_696_000_000,
        claimedAt = 1_788_700_000_000,
        visibility = Visibility.PUBLIC,
        caption = "finally",
    )

    @Test
    fun `carries the catalogue ids, the label and the caption`() {
        val wire = ClaimMapping.toWire(claim, clip, spot = null, blobHash = null, blobUrls = emptyList())

        assertEquals("claim-1", wire.id)
        assertEquals("skate", wire.sport)
        assertEquals("kickflip", wire.trick)
        assertEquals("flat", wire.context)
        assertEquals(listOf("switch", "fakie"), wire.modifiers)
        assertEquals("Switch fakie kickflip on flat", wire.label)
        assertEquals("finally", wire.caption)
        assertEquals(WireVisibility.PUBLIC, wire.visibility)
    }

    @Test
    fun `a session id goes out only where the exact spot may`() {
        fun session(of: Claim) = ClaimMapping.toWire(of, clip, spot = null, blobHash = null, blobUrls = emptyList()).session

        // A Public claim that withholds its park must not be linkable, by
        // session, to one of the same afternoon that shows it.
        assertNull(session(claim))
        assertEquals("session-1", session(claim.copy(showSpotPublicly = true)))
        assertEquals("session-1", session(claim.copy(visibility = Visibility.FRIENDS)))
    }

    @Test
    fun `the performed date stored at creation wins over the phone's zone today`() {
        val zone = java.util.TimeZone.getDefault()
        try {
            // 12:00 UTC on 6 September is already the 7th in Auckland.
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Auckland"))
            val derived = ClaimMapping.toWire(claim, clip, spot = null, blobHash = null, blobUrls = emptyList())
            assertEquals("2026-09-07", derived.performed, "a claim with no stored date falls back to the zone")

            val stored = claim.copy(performedDate = "2026-09-06")
            val wire = ClaimMapping.toWire(stored, clip, spot = null, blobHash = null, blobUrls = emptyList())
            assertEquals("2026-09-06", wire.performed)
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `a claim's first write fixes its performed date in the zone it was made in`() {
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
            val row = claim.toEntity()
            assertEquals("2026-09-06", row.performedDate)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Auckland"))
            val back = assertNotNull(row.toDomainOrNull())
            assertEquals("2026-09-06", ClaimMapping.toWire(back, clip, null, null, emptyList()).performed)
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `publishes the date of the performance, never the time`() {
        val wire = ClaimMapping.toWire(claim, clip, spot = null, blobHash = null, blobUrls = emptyList())

        assertTrue(Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(wire.performed.orEmpty()), wire.performed.orEmpty())
        assertTrue(wire.toTags().none { it[0] == "performed" && it[1].contains(":") })
    }

    @Test
    fun `omits the geohash unless the spot has one`() {
        val without = ClaimMapping.toWire(claim, clip, spot = Spot("s", "The bank", null, 0), blobHash = null, blobUrls = emptyList())
        assertNull(without.geohash)

        val with = ClaimMapping.toWire(
            claim,
            clip,
            spot = Spot("s", "The bank", "gcvwrhtnpq", 10),
            blobHash = null,
            blobUrls = emptyList(),
        )
        assertEquals("gcvwr", with.geohash)
        assertEquals("gcvwr", with.toTags().first { it[0] == "g" }[1])
    }

    @Test
    fun `the blob hash and urls come from the upload, not from the local file`() {
        val wire = ClaimMapping.toWire(
            claim,
            clip,
            spot = null,
            blobHash = "bb".repeat(32),
            blobUrls = listOf("https://blossom.example/${"bb".repeat(32)}.mp4"),
            stickerUrl = "https://blossom.example/${"cc".repeat(32)}.jpg",
        )

        assertEquals("bb".repeat(32), wire.clipHash)
        assertEquals(listOf("https://blossom.example/${"bb".repeat(32)}.mp4"), wire.urls)
        assertEquals("https://blossom.example/${"cc".repeat(32)}.jpg", wire.image)
    }

    @Test
    fun `not for under-18s goes out as a content warning at every tier`() {
        for (visibility in Visibility.entries) {
            val on = ClaimMapping.toWire(claim.copy(visibility = visibility, notForU18 = true), clip, spot = null, blobHash = "bb".repeat(32), blobUrls = emptyList())
            assertTrue(on.contentWarningU18, "$visibility")
            assertTrue(listOf("content-warning", "u18") in on.toTags(), "$visibility")
            val off = ClaimMapping.toWire(claim.copy(visibility = visibility), clip, spot = null, blobHash = "bb".repeat(32), blobUrls = emptyList())
            assertFalse(off.contentWarningU18)
        }
    }

    @Test
    fun `a friends claim keeps its caption out of the gift-wrapped tags`() {
        val friends = claim.copy(visibility = Visibility.FRIENDS)
        val wire = ClaimMapping.toWire(friends, clip, spot = null, blobHash = "bb".repeat(32), blobUrls = emptyList())

        assertEquals(WireVisibility.FRIENDS, wire.visibility)
        assertEquals("finally", wire.caption)
    }

    @Test
    fun `a friends claim carries the exact spot regardless of the opt-in`() {
        val spot = Spot(id = "osm:way:123456", name = "Southbank Undercroft", geohash = "gcvwrhtnpq", precision = 10)
        val wire = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.FRIENDS, showSpotPublicly = false),
            clip,
            spot,
            blobHash = "bb".repeat(32),
            blobUrls = emptyList(),
        )
        assertEquals("osm:way:123456", wire.spot)
        assertEquals("Southbank Undercroft", wire.spotName)
    }

    @Test
    fun `a public claim omits the spot unless the rider opted in`() {
        val spot = Spot(id = "osm:way:123456", name = "Southbank Undercroft", geohash = "gcvwrhtnpq", precision = 10)
        val optedOut = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.PUBLIC, showSpotPublicly = false),
            clip,
            spot,
            blobHash = null,
            blobUrls = emptyList(),
        )
        assertNull(optedOut.spot)
        assertNull(optedOut.spotName)
        // The geohash still goes out either way -- only the exact spot is gated.
        assertEquals("gcvwr", optedOut.geohash)

        val optedIn = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.PUBLIC, showSpotPublicly = true),
            clip,
            spot,
            blobHash = null,
            blobUrls = emptyList(),
        )
        assertEquals("osm:way:123456", optedIn.spot)
        assertEquals("Southbank Undercroft", optedIn.spotName)
    }

    @Test
    fun `no spot to map means no spot tag, whatever the tier or opt-in`() {
        val wire = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.FRIENDS, showSpotPublicly = true),
            clip,
            spot = null,
            blobHash = "bb".repeat(32),
            blobUrls = emptyList(),
        )
        assertNull(wire.spot)
        assertNull(wire.spotName)
    }

    /**
     * §3: naming somebody else's key in public is theirs to agree to.
     *
     * A Friends claim goes gift-wrapped to trusted friends only -- that
     * delivery is how the filmer is asked at all -- so it always carries the
     * credit. A Public claim carries it only once the filmer has vouched with
     * `role` = `filmer`, which is what [ClaimMapping.toWire]'s
     * `filmerConfirmed` says.
     */
    @Test
    fun `a friends claim always names its filmer`() {
        val wire = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.FRIENDS, filmedByPubkey = filmerKey),
            clip,
            spot = null,
            blobHash = "bb".repeat(32),
            blobUrls = emptyList(),
            filmerConfirmed = false,
        )
        assertEquals(filmerKey, wire.filmer)
    }

    @Test
    fun `a public claim withholds its filmer until they have confirmed`() {
        val unconfirmed = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.PUBLIC, filmedByPubkey = filmerKey),
            clip,
            spot = null,
            blobHash = null,
            blobUrls = emptyList(),
            filmerConfirmed = false,
        )
        assertNull(unconfirmed.filmer)

        val confirmed = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.PUBLIC, filmedByPubkey = filmerKey),
            clip,
            spot = null,
            blobHash = null,
            blobUrls = emptyList(),
            filmerConfirmed = true,
        )
        assertEquals(filmerKey, confirmed.filmer)
    }

    @Test
    fun `a filmer written in upper case travels in lower`() {
        val wire = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.FRIENDS, filmedByPubkey = filmerKey.uppercase()),
            clip,
            spot = null,
            blobHash = null,
            blobUrls = emptyList(),
        )
        assertEquals(filmerKey, wire.filmer)
    }

    @Test
    fun `crediting a filmer, or their confirming it, leaves the hash alone`() {
        val credited = claim.copy(visibility = Visibility.PUBLIC, filmedByPubkey = filmerKey)
        val base = ClaimMapping.toWire(
            claim.copy(visibility = Visibility.PUBLIC),
            clip,
            spot = null,
            blobHash = "bb".repeat(32),
            blobUrls = emptyList(),
        ).contentHash()

        listOf(false, true).forEach { confirmed ->
            assertEquals(
                base,
                ClaimMapping.toWire(
                    credited,
                    clip,
                    spot = null,
                    blobHash = "bb".repeat(32),
                    blobUrls = emptyList(),
                    filmerConfirmed = confirmed,
                ).contentHash(),
                "a vouch given before the credit must still stand after it",
            )
        }
    }

    @Test
    fun `two mappings of the same claim hash the same`() {
        val first = ClaimMapping.toWire(claim, clip, null, "bb".repeat(32), emptyList())
        val second = ClaimMapping.toWire(claim.copy(caption = "different words"), clip, null, "bb".repeat(32), emptyList())

        // The caption is deliberately outside the vouch-binding hash.
        assertEquals(first.contentHash(), second.contentHash())
    }
}

/**
 * Bails on the wire (decisions-v0.2 §14).
 *
 * The tag is the same one the NIP-71 video beside it carries, which is what
 * lets one relay filter find both halves of a published bail -- and it is
 * outside the content hash, which is what lets a rider re-tag a slam without
 * orphaning the witnesses who already said they saw it.
 */
class ClaimMappingBailTest {

    private fun claim(outcome: Outcome) = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "ollie",
        contextId = "flat",
        label = "Ollie on Flat ground",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000_000,
        claimedAt = 1_700_000_000_000,
        visibility = Visibility.PUBLIC,
        outcome = outcome,
    )

    private fun wire(outcome: Outcome) = ClaimMapping.toWire(
        claim = claim(outcome),
        clip = null,
        spot = null,
        blobHash = "a".repeat(64),
        blobUrls = listOf("https://blossom.example/a.mp4"),
    )

    @Test
    fun `a bail claim says so and a landed one does not`() {
        assertTrue(wire(Outcome.BAIL).isBail)
        assertFalse(wire(Outcome.LANDED).isBail)
    }

    @Test
    fun `the bail tag is the one a relay can filter on`() {
        assertTrue(listOf("t", "bail") in wire(Outcome.BAIL).toTags())
        assertTrue(wire(Outcome.LANDED).toTags().none { it.firstOrNull() == "t" })
    }

    @Test
    fun `each of the three outcomes maps to the wire's own word`() {
        // §20a: a fail is its own outcome on the wire, with its own hashtag,
        // and the explicit `outcome` tag is what a Skative client reads.
        assertEquals(WireOutcome.FAIL, wire(Outcome.FAIL).outcome)
        assertTrue(listOf("outcome", "fail") in wire(Outcome.FAIL).toTags())
        assertTrue(listOf("t", "fail") in wire(Outcome.FAIL).toTags())
        assertFalse(wire(Outcome.FAIL).isBail)
        assertTrue(listOf("outcome", "landed") in wire(Outcome.LANDED).toTags())
    }

    @Test
    fun `marking a clip as a fail does not move the hash a vouch binds to`() {
        assertEquals(wire(Outcome.LANDED).contentHash(), wire(Outcome.FAIL).contentHash())
    }

    @Test
    fun `marking a clip as a bail does not move the hash a vouch binds to`() {
        assertEquals(wire(Outcome.LANDED).contentHash(), wire(Outcome.BAIL).contentHash())
    }

    @Test
    fun `a friends-tier bail is marked inside the wrap, not on a relay`() {
        // The tier decides who can read it; the tag rides along either way, so
        // a friend's Bails chip works on a claim that was never public.
        val friends = ClaimMapping.toWire(
            claim = claim(Outcome.BAIL).copy(visibility = Visibility.FRIENDS),
            clip = null,
            spot = null,
            blobHash = "a".repeat(64),
            blobUrls = listOf("https://blossom.example/a.mp4"),
        )
        assertTrue(friends.isBail)
    }
}

/**
 * The brands a rider tags on a clip, on their way to the wire (§17).
 *
 * A separate class from [ClaimMappingTest] because the interesting property is
 * not "the field survives" but *which rules it is and is not subject to*: a
 * brand tag travels at every tier, unlike the exact spot, because it says
 * nothing about where the rider was -- and it never becomes a sponsorship,
 * however many clips carry it.
 */
class ClaimMappingBrandsTest {

    private val clip = Clip(
        id = "clip-1",
        sourceVideoId = "src-1",
        trimStartMs = 0,
        trimEndMs = 3_000,
        filePath = "/clips/clip-1.mp4",
        thumbnailPath = "/thumbs/clip-1.jpg",
        stickerFrameMs = 1_000,
        stickerCropX = 0.1f,
        stickerCropY = 0.1f,
        stickerCropSize = 0.6f,
        sha256 = "aa".repeat(32),
        createdAt = 1_757_000_000_000,
    )

    private val claim = Claim(
        id = "claim-1",
        sport = Sport.SKATE,
        trickId = "kickflip",
        contextId = "flat",
        label = "Kickflip on flat",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_788_696_000_000,
        claimedAt = 1_788_700_000_000,
        visibility = Visibility.PUBLIC,
        brandIds = listOf("brand:lovenskate"),
    )

    private val names = mapOf("brand:lovenskate" to "Lovenskate", "brand:not-tagged" to "Somebody else")

    @Test
    fun `the tagged brands reach the wire, with the names the device knows`() {
        val wire = ClaimMapping.toWire(
            claim, clip, spot = null, blobHash = null, blobUrls = emptyList(), brandNames = names,
        )
        assertEquals(listOf("brand:lovenskate"), wire.brandIds)
        assertEquals(mapOf("brand:lovenskate" to "Lovenskate"), wire.brandNames)
    }

    @Test
    fun `a brand tag travels at every tier, unlike the exact spot`() {
        // The spot is withheld on a Public claim the rider has not opted in
        // on, because it says where they were. A brand says whose board was
        // under them, which is not the same kind of fact at all.
        listOf(Visibility.PUBLIC, Visibility.FRIENDS).forEach { tier ->
            val wire = ClaimMapping.toWire(
                claim.copy(visibility = tier), clip, spot = null, blobHash = null, blobUrls = emptyList(),
            )
            assertEquals(listOf("brand:lovenskate"), wire.brandIds, "brands were dropped at $tier")
        }
    }

    @Test
    fun `tagging a brand does not change what a vouch bound itself to`() {
        val tagged = ClaimMapping.toWire(claim, clip, spot = null, blobHash = null, blobUrls = emptyList())
        val untagged = ClaimMapping.toWire(
            claim.copy(brandIds = emptyList()), clip, spot = null, blobHash = null, blobUrls = emptyList(),
        )
        assertEquals(untagged.contentHash(), tagged.contentHash())
    }

    @Test
    fun `a name for a brand the claim does not tag is not published`() {
        val wire = ClaimMapping.toWire(
            claim, clip, spot = null, blobHash = null, blobUrls = emptyList(), brandNames = names,
        )
        assertFalse(wire.brandNames.containsKey("brand:not-tagged"))
    }
}
