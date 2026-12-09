package dev.forgesworn.skative.ui.part

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the part editor's Pick step can pick from (§37a.1). */
class PartCandidatesTest {

    private val hour = 60 * 60 * 1000L

    private fun detail(
        id: String,
        trick: String,
        performedAt: Long,
        outcome: Outcome = Outcome.LANDED,
        withClip: Boolean = true,
        fileStartMs: Long? = null,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = Sport.SKATE,
            trickId = trick,
            contextId = "flat",
            label = "$trick on Flat ground",
            clipId = "clip-$id",
            sessionId = "session-$id",
            performedAt = performedAt,
            claimedAt = performedAt,
            outcome = outcome,
        ),
        clip = if (!withClip) {
            null
        } else {
            Clip(
                id = "clip-$id",
                sourceVideoId = "source-$id",
                trimStartMs = 1_000L,
                trimEndMs = 4_000L,
                filePath = "/clips/clip-$id.mp4",
                thumbnailPath = "/thumbs/clip-$id.jpg",
                stickerFrameMs = 0L,
                stickerCropX = 0f,
                stickerCropY = 0f,
                stickerCropSize = 1f,
                sha256 = "sha-$id",
                createdAt = performedAt,
                width = 1080,
                height = 1920,
                fileStartMs = fileStartMs,
            )
        },
        source = null,
        session = null,
    )

    @Test
    fun `claims with a clip, newest first, landed and bagged marked`() {
        val claims = listOf(
            // Three distinct landings of an ollie: in the bag (the default count is three).
            detail("o1", "ollie", 0L),
            detail("o2", "ollie", 10 * hour),
            detail("o3", "ollie", 20 * hour),
            // A bail of the same bagged trick is not itself in the bag.
            detail("o-bail", "ollie", 30 * hour, outcome = Outcome.BAIL),
            detail("kick", "kickflip", 40 * hour),
            detail("no-clip", "heelflip", 50 * hour, withClip = false),
        )
        val candidates = PartCandidates.from(claims, ProgressionSettings(), fileExists = { true }) { it.thumbnailPath }.candidates

        assertEquals(listOf("kick", "o-bail", "o3", "o2", "o1"), candidates.map { it.claimId })
        assertEquals(
            listOf(false, false, true, true, true),
            candidates.map { it.inTheBag },
        )
        assertEquals(listOf(true, false, true, true, true), candidates.map { it.landed })
        val kick = candidates.first()
        assertEquals("kickflip on Flat ground", kick.label)
        assertEquals("/thumbs/clip-kick.jpg", kick.stickerPath)
        assertEquals(3_000L, kick.durationMs)
        assertEquals(1080 to 1920, kick.width to kick.height)
    }

    @Test
    fun `a train offer's clip carries where its claim starts in the file`() {
        val candidate = PartCandidates.from(listOf(detail("t", "ollie", 0L, fileStartMs = 9_000L)), ProgressionSettings(), fileExists = { true }) { null }
            .candidates.single()
        assertEquals(9_000L, candidate.rangeStartInFileMs)
        assertEquals(9_000L + 500L to 9_000L + 2_000L, PartRow(candidate, 500L, 2_000L).toClip().fileRangeMs)
    }

    @Test
    fun `a claim whose clip file is not on the phone is left out and counted`() {
        val claims = listOf(
            detail("here", "ollie", 0L),
            detail("gone", "kickflip", 10 * hour),
            detail("also-gone", "heelflip", 20 * hour),
            detail("no-clip", "shuvit", 30 * hour, withClip = false),
        )
        val found = PartCandidates.from(claims, ProgressionSettings(), fileExists = { it == "/clips/clip-here.mp4" }) { null }
        assertEquals(listOf("here"), found.candidates.map { it.claimId })
        // A claim with no clip at all was never pickable; it is not a missing file.
        assertEquals(2, found.missing)
    }

    @Test
    fun `when every file is there nothing is missing`() {
        val found = PartCandidates.from(listOf(detail("a", "ollie", 0L)), ProgressionSettings(), fileExists = { true }) { null }
        assertEquals(0, found.missing)
    }
}
