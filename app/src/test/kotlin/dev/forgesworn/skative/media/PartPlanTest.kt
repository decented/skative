package dev.forgesworn.skative.media

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The part editor's export plan (§37a.1): everything up to Transformer, without one. */
class PartPlanTest {

    private fun clip(
        id: String,
        durationMs: Long = 4_000L,
        inMs: Long = 0L,
        outMs: Long = durationMs,
        width: Int? = 1920,
        height: Int? = 1080,
        rangeStartInFileMs: Long = 0L,
    ) = PartClip(
        claimId = id,
        label = "Trick $id",
        filePath = "/clips/$id.mp4",
        rangeStartInFileMs = rangeStartInFileMs,
        claimDurationMs = durationMs,
        inMs = inMs,
        outMs = outMs,
        width = width,
        height = height,
    )

    private suspend fun plan(
        clips: List<PartClip>,
        titleCards: Boolean = true,
        sound: ClipSound = ClipSound.ON,
        track: String? = null,
        sizeOf: suspend (String) -> Pair<Int, Int>? = { null },
    ) = PartPlan.build(clips, titleCards, sound, track, sizeOf)

    // --- order and cards -----------------------------------------------------

    @Test
    fun `a card goes before each clip and the clips keep the order they were given`() = runTest {
        val plan = plan(listOf(clip("b"), clip("a"), clip("c")))
        val kinds = plan.items.map {
            when (it) {
                is PartItem.Card -> "card:${it.title}"
                is PartItem.Video -> "clip:${it.claimId}"
            }
        }
        assertEquals(
            listOf("card:Trick b", "clip:b", "card:Trick a", "clip:a", "card:Trick c", "clip:c"),
            kinds,
        )
    }

    @Test
    fun `with the switch off there are no cards at all`() = runTest {
        val plan = plan(listOf(clip("a"), clip("b")), titleCards = false)
        assertTrue(plan.items.all { it is PartItem.Video })
        assertEquals(2, plan.items.size)
    }

    @Test
    fun `a card is half a second at thirty frames a second`() = runTest {
        val card = plan(listOf(clip("a"))).items.first() as PartItem.Card
        assertEquals(500L, card.durationMs)
        assertEquals(500L, PartPlan.CARD_MS)
        assertEquals(30, PartPlan.CARD_FRAME_RATE)
    }

    // --- durations -----------------------------------------------------------

    @Test
    fun `the total is every clip's trimmed length plus every card`() = runTest {
        val clips = listOf(
            clip("a", durationMs = 4_000L, inMs = 500L, outMs = 3_000L),
            clip("b", durationMs = 6_000L),
            clip("c", durationMs = 2_000L, inMs = 0L, outMs = 1_250L),
        )
        val withCards = plan(clips)
        assertEquals(2_500L + 6_000L + 1_250L + 3 * 500L, withCards.totalDurationMs)
        assertEquals(withCards.items.sumOf { it.durationMs }, withCards.totalDurationMs)

        val without = plan(clips, titleCards = false)
        assertEquals(2_500L + 6_000L + 1_250L, without.totalDurationMs)
        assertEquals(without.totalDurationMs, PartPlan.totalMs(clips, titleCards = false))
        assertEquals(withCards.totalDurationMs, PartPlan.totalMs(clips, titleCards = true))
    }

    @Test
    fun `the cut's ends are pulled inside the clip, and an empty cut is the whole clip`() = runTest {
        val plan = plan(
            listOf(
                clip("over", durationMs = 3_000L, inMs = -200L, outMs = 9_000L),
                clip("empty", durationMs = 3_000L, inMs = 2_000L, outMs = 2_000L),
            ),
            titleCards = false,
        )
        val (over, empty) = plan.items.map { it as PartItem.Video }
        assertEquals(0L to 3_000L, over.startMs to over.endMs)
        assertEquals(0L to 3_000L, empty.startMs to empty.endMs)
    }

    @Test
    fun `nothing picked is not a part`() = runTest {
        assertFailsWith<IllegalArgumentException> { plan(emptyList()) }
    }

    // --- clip sound ----------------------------------------------------------

    @Test
    fun `clip sound on keeps every clip's sound at full`() = runTest {
        val plan = plan(listOf(clip("a"), clip("b")), sound = ClipSound.ON, track = "content://track")
        plan.items.filterIsInstance<PartItem.Video>().forEach {
            assertEquals(false, it.removeAudio)
            assertEquals(1f, it.gain)
        }
        assertEquals(ClipSound.ON, plan.clipSound)
    }

    @Test
    fun `under the track keeps the clips' sound at a quarter`() = runTest {
        val plan = plan(listOf(clip("a"), clip("b")), sound = ClipSound.UNDER_TRACK, track = "content://track")
        plan.items.filterIsInstance<PartItem.Video>().forEach {
            assertEquals(false, it.removeAudio)
            assertEquals(0.25f, it.gain)
        }
        assertEquals("content://track", plan.trackUri)
        assertTrue(plan.hasTrack)
    }

    @Test
    fun `under the track with no track is clip sound on`() = runTest {
        val plan = plan(listOf(clip("a")), sound = ClipSound.UNDER_TRACK, track = null)
        val video = plan.items.filterIsInstance<PartItem.Video>().single()
        assertEquals(1f, video.gain)
        assertEquals(false, video.removeAudio)
        assertEquals(ClipSound.ON, plan.clipSound)
    }

    @Test
    fun `clip sound off removes every clip's sound, with or without a track`() = runTest {
        listOf(null, "content://track").forEach { track ->
            val plan = plan(listOf(clip("a"), clip("b")), sound = ClipSound.OFF, track = track)
            plan.items.filterIsInstance<PartItem.Video>().forEach {
                assertEquals(true, it.removeAudio)
                assertEquals(1f, it.gain)
            }
        }
    }

    @Test
    fun `the default sound is on with no track and under the track with one`() {
        assertEquals(ClipSound.ON, PartPlan.defaultSound(hasTrack = false))
        assertEquals(ClipSound.UNDER_TRACK, PartPlan.defaultSound(hasTrack = true))
    }

    // --- train-offer offsets --------------------------------------------------

    @Test
    fun `a clip whose file is a whole train is cut from its own range in the file`() = runTest {
        val train = clip("t", durationMs = 3_000L, inMs = 400L, outMs = 2_600L, rangeStartInFileMs = 12_000L)
        val video = plan(listOf(train), titleCards = false).items.single() as PartItem.Video
        assertEquals(12_400L, video.startMs)
        assertEquals(14_600L, video.endMs)
        assertEquals(2_200L, video.durationMs)
        // The trim sheet previews the same range it exports.
        assertEquals(12_400L to 14_600L, train.fileRangeMs)
    }

    @Test
    fun `an ordinary clip is cut from the start of its file`() = runTest {
        val video = plan(listOf(clip("a", inMs = 300L, outMs = 1_800L)), titleCards = false).items.single() as PartItem.Video
        assertEquals(300L, video.startMs)
        assertEquals(1_800L, video.endMs)
        assertEquals("/clips/a.mp4", video.filePath)
    }

    // --- output size ---------------------------------------------------------

    @Test
    fun `the output follows the majority's orientation`() = runTest {
        val portrait = plan(
            listOf(clip("p1", width = 1080, height = 1920), clip("p2", width = 720, height = 1280), clip("l", width = 1920, height = 1080)),
        )
        assertEquals(1080 to 1920, portrait.outputWidth to portrait.outputHeight)

        val landscape = plan(
            listOf(clip("l1"), clip("l2"), clip("p", width = 1080, height = 1920)),
        )
        assertEquals(1920 to 1080, landscape.outputWidth to landscape.outputHeight)
    }

    @Test
    fun `a tie is landscape`() = runTest {
        val plan = plan(listOf(clip("p", width = 1080, height = 1920), clip("l", width = 1920, height = 1080)))
        assertEquals(1920 to 1080, plan.outputWidth to plan.outputHeight)
    }

    @Test
    fun `a square clip votes for neither`() = runTest {
        val plan = plan(listOf(clip("s1", width = 1080, height = 1080), clip("s2", width = 1080, height = 1080), clip("p", width = 1080, height = 1920)))
        assertEquals(1080 to 1920, plan.outputWidth to plan.outputHeight)
    }

    @Test
    fun `the short side is the biggest clip's, never more than 1080, and always even`() = runTest {
        val small = plan(listOf(clip("a", width = 1280, height = 720), clip("b", width = 854, height = 480)))
        assertEquals(1280 to 720, small.outputWidth to small.outputHeight)

        val big = plan(listOf(clip("a", width = 3840, height = 2160)))
        assertEquals(1920 to 1080, big.outputWidth to big.outputHeight)

        val odd = PartPlan.outputSize(listOf(853 to 481))
        assertEquals(0, odd.first % 2)
        assertEquals(0, odd.second % 2)
        assertTrue(minOf(odd.first, odd.second) <= 1080)
    }

    @Test
    fun `nothing measured is 1080p landscape`() = runTest {
        val plan = plan(listOf(clip("a", width = null, height = null)), sizeOf = { null })
        assertEquals(1920 to 1080, plan.outputWidth to plan.outputHeight)
    }

    // --- the null-size hook ----------------------------------------------------

    @Test
    fun `a clip with no recorded size is measured, and only that clip`() = runTest {
        val asked = mutableListOf<String>()
        val plan = plan(
            listOf(
                clip("old1", width = null, height = null),
                clip("old2", width = null, height = null),
                clip("new", width = 1920, height = 1080),
            ),
            sizeOf = { path ->
                asked += path
                1080 to 1920
            },
        )
        assertEquals(listOf("/clips/old1.mp4", "/clips/old2.mp4"), asked)
        // Two measured portrait clips outvote one recorded landscape one.
        assertEquals(1080 to 1920, plan.outputWidth to plan.outputHeight)
    }

    @Test
    fun `a clip that cannot be measured does not vote`() = runTest {
        val plan = plan(
            listOf(clip("old", width = null, height = null), clip("p", width = 1080, height = 1920)),
            sizeOf = { null },
        )
        assertEquals(1080 to 1920, plan.outputWidth to plan.outputHeight)
    }

    // --- the cap ---------------------------------------------------------------

    @Test
    fun `sixty clips is the most for one part`() = runTest {
        assertEquals(60, PartPlan.MAX_CLIPS)
        val sixty = (1..60).map { clip("c$it") }
        assertEquals(120, plan(sixty).items.size)
        assertFailsWith<IllegalArgumentException> { plan(sixty + clip("c61")) }
    }

    @Test
    fun `a pick toggles, and the sixty-first is refused`() {
        val fiftyNine = (1..59).map { "c$it" }
        val sixty = PartPick.toggled(fiftyNine, "c60")
        assertEquals(fiftyNine + "c60", sixty)
        assertNull(PartPick.toggled(sixty!!, "c61"))
        // Taking one off is always allowed, even at the cap.
        assertEquals(fiftyNine, PartPick.toggled(sixty, "c60"))
    }

    @Test
    fun `a quick select that runs over keeps the newest sixty`() {
        val newestFirst = (1..75).map { "c$it" }
        val kept = PartPick.capped(newestFirst)
        assertEquals(newestFirst.take(60), kept)
    }
}
