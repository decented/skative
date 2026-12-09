package dev.forgesworn.skative.core

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DomainModelTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `source video round trips through json with optional fields absent`() {
        val source = SourceVideo(
            id = "src-1",
            sha256 = "a".repeat(64),
            capturedAt = null,
            durationMs = 12_000,
            width = 1920,
            height = 1080,
        )
        val restored = json.decodeFromString(SourceVideo.serializer(), json.encodeToString(SourceVideo.serializer(), source))
        assertEquals(source, restored)
        assertNull(restored.capturedAt)
        assertNull(restored.deviceMake)
        assertNull(restored.contentUri)
    }

    @Test
    fun `clip exposes trimmed duration`() {
        val clip = sampleClip(id = "clip-1", trimStartMs = 1_500, trimEndMs = 5_500)
        assertEquals(4_000, clip.durationMs)
    }

    @Test
    fun `clip round trips through json`() {
        val clip = sampleClip(id = "clip-1")
        val restored = json.decodeFromString(Clip.serializer(), json.encodeToString(Clip.serializer(), clip))
        assertEquals(clip, restored)
    }

    @Test
    fun `session stores its date as an iso local date string`() {
        val session = Session(id = "s-1", date = "2026-09-06", createdAt = 1_000)
        val restored = json.decodeFromString(Session.serializer(), json.encodeToString(Session.serializer(), session))
        assertEquals("2026-09-06", restored.date)
        assertNull(restored.spotId)
    }

    @Test
    fun `spot keeps geohash precision`() {
        val spot = Spot(id = "spot-1", name = "The banks", geohash = "gcpvj", precision = 5)
        assertEquals(5, spot.precision)
        assertEquals(spot, json.decodeFromString(Spot.serializer(), json.encodeToString(Spot.serializer(), spot)))
    }

    @Test
    fun `a new claim defaults to private and landed`() {
        val claim = sampleClaim(id = "claim-1")
        assertEquals(Visibility.PRIVATE, claim.visibility)
        assertEquals(Outcome.LANDED, claim.outcome)
        assertNull(claim.publishedAt)
    }

    @Test
    fun `only landed is not an attempt, sketchy included`() {
        // §30: sketchy is a fourth outcome, and it counts towards attempting
        // exactly as bail and fail already do -- it is evidence of working on
        // the trick, not evidence of having it.
        assertEquals(false, Outcome.LANDED.isAttempt)
        assertTrue(Outcome.BAIL.isAttempt)
        assertTrue(Outcome.FAIL.isAttempt)
        assertTrue(Outcome.SKETCHY.isAttempt)
    }

    @Test
    fun `Fails and Bails is only bail and fail, sketchy keeps its own row`() {
        assertTrue(Outcome.BAIL.isFailOrBail)
        assertTrue(Outcome.FAIL.isFailOrBail)
        assertEquals(false, Outcome.SKETCHY.isFailOrBail)
        assertEquals(false, Outcome.LANDED.isFailOrBail)
    }

    @Test
    fun `claim round trips through json including the sport id`() {
        val claim = sampleClaim(id = "claim-1", modifierIds = listOf("switch"))
        val encoded = json.encodeToString(Claim.serializer(), claim)
        assertTrue(encoded.contains("\"skate\""), "sport should serialise by its catalogue id, was: $encoded")
        assertEquals(claim, json.decodeFromString(Claim.serializer(), encoded))
    }

    @Test
    fun `claim exposes its variant key`() {
        val claim = sampleClaim(id = "claim-1", modifierIds = listOf("switch", "backside"))
        assertEquals(
            TrickVariantKey.of(Sport.SKATE, "kickflip", "ledge", listOf("backside", "switch")),
            claim.variantKey,
        )
    }

    @Test
    fun `variant keys are equal regardless of modifier order`() {
        val a = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("switch", "backside"))
        val b = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("backside", "switch"))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(listOf("backside", "switch"), a.modifierIds)
    }

    @Test
    fun `variant keys drop duplicate modifiers`() {
        val key = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("switch", "switch"))
        assertEquals(listOf("switch"), key.modifierIds)
    }

    @Test
    fun `variant keys differing in a single modifier are different variants`() {
        val plain = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat")
        val switched = TrickVariantKey.of(Sport.SKATE, "kickflip", "flat", listOf("switch"))
        assertTrue(plain != switched)
    }

    @Test
    fun `variant key rejects an uncanonical modifier list built by hand`() {
        assertFailsWith<IllegalArgumentException> {
            TrickVariantKey(Sport.SKATE, "kickflip", "flat", listOf("switch", "backside"))
        }
    }

    @Test
    fun `variant key round trips through json`() {
        val key = TrickVariantKey.of(Sport.BMX, "tailwhip", "kicker", listOf("360"))
        assertEquals(key, json.decodeFromString(TrickVariantKey.serializer(), json.encodeToString(TrickVariantKey.serializer(), key)))
    }
}

internal fun sampleClip(
    id: String,
    sourceVideoId: String = "src-1",
    trimStartMs: Long = 0,
    trimEndMs: Long = 4_000,
) = Clip(
    id = id,
    sourceVideoId = sourceVideoId,
    trimStartMs = trimStartMs,
    trimEndMs = trimEndMs,
    filePath = "clips/$id.mp4",
    thumbnailPath = "thumbs/$id.jpg",
    stickerFrameMs = 1_000,
    stickerCropX = 0.1f,
    stickerCropY = 0.2f,
    stickerCropSize = 0.5f,
    sha256 = "b".repeat(64),
    createdAt = 1_700_000_000_000,
)

internal fun sampleClaim(
    id: String,
    trickId: String = "kickflip",
    contextId: String = "ledge",
    modifierIds: List<String> = emptyList(),
    clipId: String = "clip-1",
    sessionId: String = "session-1",
    performedAt: Long = 1_700_000_000_000,
    outcome: Outcome = Outcome.LANDED,
) = Claim(
    id = id,
    sport = Sport.SKATE,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = "Kickflip",
    clipId = clipId,
    sessionId = sessionId,
    performedAt = performedAt,
    claimedAt = performedAt + 1_000,
    outcome = outcome,
)
