package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.protocol.Nip71Video
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The second event a Public claim publishes (decisions-v0.2 §14).
 *
 * These assertions are about what the rest of Nostr sees, so they are written
 * against the *tags* rather than against the data class wherever the tag is
 * the thing that matters: a client reading this event never sees the Kotlin.
 */
class VideoMappingTest {

    private val pubkey = "A".repeat(64).lowercase()

    private fun claim(
        sport: Sport = Sport.SKATE,
        outcome: Outcome = Outcome.LANDED,
        label: String = "Ollie on Flat ground",
    ) = Claim(
        id = "claim-1",
        sport = sport,
        trickId = "ollie",
        contextId = "flat",
        label = label,
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000_000,
        claimedAt = 1_700_000_000_000,
        visibility = Visibility.PUBLIC,
        outcome = outcome,
    )

    private fun clip(durationMs: Long = 12_000) = Clip(
        id = "clip-1",
        sourceVideoId = "source-1",
        trimStartMs = 0,
        trimEndMs = durationMs,
        filePath = "/tmp/clip.mp4",
        thumbnailPath = "/tmp/clip.jpg",
        stickerFrameMs = 0,
        stickerCropX = 0f,
        stickerCropY = 0f,
        stickerCropSize = 1f,
        sha256 = "b".repeat(64),
        createdAt = 0,
    )

    private fun source(width: Int, height: Int) = SourceVideo(
        id = "source-1",
        sha256 = "c".repeat(64),
        durationMs = 30_000,
        width = width,
        height = height,
    )

    private fun tagValues(video: Nip71Video, name: String): List<String> =
        video.toTags().filter { it.size >= 2 && it[0] == name }.map { it[1] }

    private fun imeta(video: Nip71Video): Map<String, String> =
        video.toTags().first { it.firstOrNull() == "imeta" }.drop(1)
            .associate { entry -> entry.substringBefore(' ') to entry.substringAfter(' ') }

    @Test
    fun `a short vertical clip is kind 22`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(durationMs = 12_000),
            source = source(width = 1080, height = 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(Nip71Video.KIND_SHORT, video.kind)
    }

    @Test
    fun `a landscape clip is kind 21 however short it is`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(durationMs = 5_000),
            source = source(width = 1920, height = 1080),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(Nip71Video.KIND_NORMAL, video.kind)
    }

    @Test
    fun `a vertical clip over a minute is kind 21`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(durationMs = 61_000),
            source = source(width = 1080, height = 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(Nip71Video.KIND_NORMAL, video.kind)
    }

    @Test
    fun `a source with no dimensions falls back to kind 21 and emits no dim`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(durationMs = 8_000),
            source = null,
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(Nip71Video.KIND_NORMAL, video.kind)
        assertFalse(imeta(video).containsKey("dim"))
    }

    @Test
    fun `the dim is what the trimmer exported, not what the camera shot`() {
        // A 4K portrait source: the trimmer caps the shorter side at 1080, so
        // 2160x3840 becomes 1080x1920 on disk. A `dim` naming the source would
        // have every other client letterbox the clip.
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(),
            source = source(width = 2160, height = 3840),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals("1080x1920", imeta(video)["dim"])
    }

    @Test
    fun `a measured clip is published at the size that is actually in the file`() {
        // The clip was turned a quarter on the trim step, so what the trimmer
        // wrote is nothing like the shape the camera shot. The row was
        // measured off the written file; nothing may go on guessing from the
        // source once it has been.
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip().copy(width = 1080, height = 1920, rotation = 90),
            source = source(width = 3840, height = 2160),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals("1080x1920", imeta(video)["dim"])
        assertEquals(Nip71Video.KIND_SHORT, video.kind)
    }

    @Test
    fun `an unmeasured clip still falls back to what the trimmer would have written`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(),
            source = source(width = 3840, height = 2160),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals("1920x1080", imeta(video)["dim"])
    }

    @Test
    fun `an accepted offer publishes the dim it measured, not the nothing its source has`() {
        // An accepted offer is its own source video: the rider never had the
        // original, so the row [OffersRepository.accept] writes for it carries
        // a 0x0 source. That used to be the whole story -- no measurement on
        // the clip either -- and a 0x0 source yields no `dim` at all, so
        // sharing on a clip a friend filmed of you letterboxed it in every
        // other client (§15, §20b).
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip().copy(width = 1920, height = 1080),
            source = source(width = 0, height = 0),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals("1920x1080", imeta(video)["dim"])
    }

    @Test
    fun `an accepted offer that was never measured still publishes no dim`() {
        // The honest half of the same rule: a file that would not say its size
        // publishes nothing rather than a guess taken off a 0x0 source.
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(),
            source = source(width = 0, height = 0),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertFalse(imeta(video).containsKey("dim"))
    }

    @Test
    fun `a source under the cap is published at its own size`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(),
            source = source(width = 720, height = 1280),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals("720x1280", imeta(video)["dim"])
    }

    @Test
    fun `every clip carries skative plus its sport hashtag`() {
        val skate = VideoMapping.toVideo(
            claim = claim(sport = Sport.SKATE),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(listOf("skative", "skateboarding"), tagValues(skate, "t"))

        val scooter = VideoMapping.toVideo(
            claim = claim(sport = Sport.SCOOTER),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(listOf("skative", "scooter"), tagValues(scooter, "t"))

        val bmx = VideoMapping.toVideo(
            claim = claim(sport = Sport.BMX),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(listOf("skative", "bmx"), tagValues(bmx, "t"))
    }

    @Test
    fun `a bail is tagged bail as well`() {
        val video = VideoMapping.toVideo(
            claim = claim(outcome = Outcome.BAIL),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertEquals(listOf("skative", "skateboarding", "bail"), tagValues(video, "t"))
    }

    @Test
    fun `a landed clip is not tagged bail`() {
        val video = VideoMapping.toVideo(
            claim = claim(outcome = Outcome.LANDED),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        assertFalse("bail" in tagValues(video, "t"))
    }

    @Test
    fun `the a tag points back at the 30580`() {
        val video = VideoMapping.toVideo(
            claim = claim(),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey.uppercase(),
        )
        assertEquals(listOf("30580:$pubkey:claim-1"), tagValues(video, "a"))
    }

    @Test
    fun `the title is the claim label and the imeta carries the blob's hash and poster`() {
        val video = VideoMapping.toVideo(
            claim = claim(label = "Nollie heelflip on Ledge"),
            clip = clip(durationMs = 9_500),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc.mp4",
            blobSha256 = "d".repeat(64),
            imageUrl = "https://blossom.example/poster.jpg",
            authorPubkey = pubkey,
        )
        assertEquals(listOf("Nollie heelflip on Ledge"), tagValues(video, "title"))
        val fields = imeta(video)
        assertEquals("https://blossom.example/abc.mp4", fields["url"])
        assertEquals("video/mp4", fields["m"])
        assertEquals("d".repeat(64), fields["x"])
        assertEquals("https://blossom.example/poster.jpg", fields["image"])
        assertEquals("9.5", fields["duration"])
    }

    @Test
    fun `nothing about where the rider was reaches the video event`() {
        // The claim knows its spot; the video event has nowhere to put one
        // that a stranger's client would render, and §4 is why it is not
        // invented. This is the regression guard for that.
        val video = VideoMapping.toVideo(
            claim = claim().copy(spotId = "osm:way:128613658", showSpotPublicly = true),
            clip = clip(),
            source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc",
            authorPubkey = pubkey,
        )
        val flattened = video.toTags().flatten().joinToString(" ")
        assertFalse(flattened.contains("osm:way"), "the video event names a spot: $flattened")
        assertTrue(video.toTags().none { it.firstOrNull() == "g" })
        assertNull(video.toTags().firstOrNull { it.firstOrNull() == "spot" })
    }

    @Test
    fun `not for under-18s rides on the video event too`() {
        val tagged = VideoMapping.toVideo(
            claim = claim().copy(notForU18 = true), clip = clip(), source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc", authorPubkey = pubkey,
        )
        assertTrue(listOf("content-warning", "u18") in tagged.toTags())
        val plain = VideoMapping.toVideo(
            claim = claim(), clip = clip(), source = source(1080, 1920),
            videoUrl = "https://blossom.example/abc", authorPubkey = pubkey,
        )
        assertTrue(plain.toTags().none { it.firstOrNull() == "content-warning" })
    }
}
