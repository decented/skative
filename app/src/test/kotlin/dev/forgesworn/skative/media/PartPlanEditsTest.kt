package dev.forgesworn.skative.media

import kotlinx.coroutines.test.runTest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The part editor's phases 2 and 3 (§37a.2, §37a.3) in the plan: text, transitions, slow motion, looks. */
class PartPlanEditsTest {

    private fun clip(
        id: String,
        durationMs: Long = 4_000L,
        inMs: Long = 0L,
        outMs: Long = durationMs,
        width: Int? = 1920,
        height: Int? = 1080,
        speed: ClipSpeed = ClipSpeed.NORMAL,
        performedAt: Long? = null,
    ) = PartClip(
        claimId = id,
        label = "Trick $id",
        filePath = "/clips/$id.mp4",
        rangeStartInFileMs = 0L,
        claimDurationMs = durationMs,
        inMs = inMs,
        outMs = outMs,
        width = width,
        height = height,
        speed = speed,
        performedAt = performedAt,
    )

    private suspend fun plan(
        clips: List<PartClip>,
        titleCards: Boolean = false,
        sound: ClipSound = ClipSound.ON,
        track: String? = null,
        options: PartOptions = PartOptions(),
        zone: ZoneId = ZoneOffset.UTC,
        overlaps: Boolean = true,
    ) = PartPlan.build(clips, titleCards, sound, track, { null }, options = options, zone = zone, crossfadeOverlaps = overlaps)

    private fun cuts(n: Int, transition: Transition) = List(n) { transition }

    // --- slow motion -------------------------------------------------------------

    @Test
    fun `a slowed clip runs its cut times the slowdown`() = runTest {
        val clips = listOf(
            clip("n", inMs = 500L, outMs = 2_500L),
            clip("h", inMs = 500L, outMs = 2_500L, speed = ClipSpeed.HALF),
            clip("q", inMs = 0L, outMs = 1_250L, speed = ClipSpeed.QUARTER),
        )
        val plan = plan(clips)
        val videos = plan.items.map { it as PartItem.Video }
        assertEquals(listOf(2_000L, 4_000L, 5_000L), videos.map { it.durationMs })
        assertEquals(listOf(2_000L, 2_000L, 1_250L), videos.map { it.sourceMs })
        assertEquals(listOf(1, 2, 4), videos.map { it.slowdown })
        assertEquals(11_000L, plan.totalDurationMs)
        assertEquals(plan.totalDurationMs, PartPlan.totalMs(clips, titleCards = false))
        // The file range is the cut, whatever the speed.
        assertEquals(500L to 2_500L, videos[1].startMs to videos[1].endMs)
    }

    @Test
    fun `a slowed clip's own sound is muted, and only that clip's`() = runTest {
        val plan = plan(listOf(clip("n"), clip("h", speed = ClipSpeed.HALF), clip("q", speed = ClipSpeed.QUARTER)))
        val videos = plan.items.map { it as PartItem.Video }
        assertEquals(listOf(false, true, true), videos.map { it.removeAudio })
    }

    @Test
    fun `a slowed clip under a track is muted too, and the others keep the quarter gain`() = runTest {
        val plan = plan(listOf(clip("n"), clip("h", speed = ClipSpeed.HALF)), sound = ClipSound.UNDER_TRACK, track = "content://t")
        val (normal, slowed) = plan.items.map { it as PartItem.Video }
        assertFalse(normal.removeAudio)
        assertEquals(0.25f, normal.gain)
        assertTrue(slowed.removeAudio)
    }

    @Test
    fun `the played length of a clip counts its speed`() {
        assertEquals(8_000L, clip("q", durationMs = 2_000L, speed = ClipSpeed.QUARTER).playedMs)
        assertEquals(2_000L, clip("q", durationMs = 2_000L, speed = ClipSpeed.QUARTER).lengthMs)
    }

    // --- transitions ---------------------------------------------------------------

    @Test
    fun `cuts butt the items end to end`() = runTest {
        val plan = plan(listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L)), titleCards = true)
        assertEquals(listOf(0L, 500L, 2_500L, 3_000L), plan.timings.map { it.startMs })
        assertEquals(6_000L, plan.totalDurationMs)
        assertTrue(plan.timings.all { it.dipInMs == 0L && it.dipOutMs == 0L && it.sequence == 0 })
        assertEquals(1, plan.sequenceCount)
    }

    @Test
    fun `a dip fades the outgoing item out and the incoming one in, and does not shorten the part`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L)),
            options = PartOptions(transitions = listOf(Transition.DIP_TO_BLACK)),
        )
        val (a, b) = plan.timings
        assertEquals(200L, a.dipOutMs)
        assertEquals(200L, b.dipInMs)
        assertEquals(0L, a.dipInMs)
        assertEquals(0L, b.dipOutMs)
        // The sound fades with the picture.
        assertEquals(200L, a.soundOutMs)
        assertEquals(200L, b.soundInMs)
        assertEquals(2_000L, b.startMs)
        assertEquals(5_000L, plan.totalDurationMs)
        assertTrue(plan.crossfades.isEmpty())
    }

    @Test
    fun `a gap's transition applies to both joins when a title card sits in it`() = runTest {
        val plan = plan(
            listOf(clip("a"), clip("b")),
            titleCards = true,
            options = PartOptions(transitions = listOf(Transition.DIP_TO_BLACK)),
        )
        // card a, clip a, card b, clip b
        val t = plan.timings
        assertEquals(0L, t[0].dipOutMs) // card a -> clip a is the lead join, a cut
        assertEquals(0L, t[1].dipInMs)
        assertEquals(200L, t[1].dipOutMs) // clip a -> card b
        assertEquals(200L, t[2].dipInMs)
        assertEquals(200L, t[2].dipOutMs) // card b -> clip b
        assertEquals(200L, t[3].dipInMs)
    }

    @Test
    fun `the lead transition covers the joins before the first clip`() = runTest {
        val plan = plan(
            listOf(clip("a")),
            titleCards = true,
            options = PartOptions(openingTitle = "Sam · Skateboarding", leadTransition = Transition.DIP_TO_BLACK),
        )
        assertEquals(listOf("Sam · Skateboarding", "Trick a"), plan.items.filterIsInstance<PartItem.Card>().map { it.title })
        assertEquals(listOf(200L, 200L, 0L), plan.timings.map { it.dipOutMs })
        assertEquals(listOf(0L, 200L, 200L), plan.timings.map { it.dipInMs })
    }

    @Test
    fun `a ramp is held to half its item, so a card can dip in and out`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 300L), clip("b", durationMs = 300L), clip("c", durationMs = 300L)),
            options = PartOptions(transitions = cuts(2, Transition.DIP_TO_BLACK)),
        )
        val middle = plan.timings[1]
        assertEquals(150L, middle.dipInMs)
        assertEquals(150L, middle.dipOutMs)
        assertTrue(middle.dipInMs + middle.dipOutMs <= middle.durationMs)
    }

    @Test
    fun `a crossfade overlaps the pair, moves the incoming item to the other sequence and shortens the part`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L), clip("c", durationMs = 1_000L)),
            options = PartOptions(transitions = listOf(Transition.CROSSFADE, Transition.CROSSFADE)),
        )
        val (a, b, c) = plan.timings
        assertEquals(1_700L, b.startMs)
        assertEquals(4_400L, c.startMs)
        assertEquals(listOf(0, 1, 0), plan.timings.map { it.sequence })
        assertEquals(2_000L + 3_000L + 1_000L - 600L, plan.totalDurationMs)
        assertEquals(
            listOf(Crossfade(1_700L, 2_000L, 0, 1), Crossfade(4_400L, 4_700L, 1, 0)),
            plan.crossfades,
        )
        // No dip: the blend is the compositor's. The sound crosses over the overlap.
        assertTrue(plan.timings.all { it.dipInMs == 0L && it.dipOutMs == 0L })
        assertEquals(300L, a.soundOutMs)
        assertEquals(300L, b.soundInMs)
        assertEquals(300L, b.soundOutMs)
        assertEquals(300L, c.soundInMs)
        assertEquals(2, plan.sequenceCount)
        assertEquals(plan.totalDurationMs, PartPlan.totalMs(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L), clip("c", durationMs = 1_000L)),
            titleCards = false,
            options = PartOptions(transitions = listOf(Transition.CROSSFADE, Transition.CROSSFADE)),
        ))
    }

    @Test
    fun `a crossfade next to a card overlaps at most half the card`() = runTest {
        val plan = plan(
            listOf(clip("a"), clip("b")),
            titleCards = true,
            options = PartOptions(transitions = listOf(Transition.CROSSFADE)),
        )
        // card a, clip a, card b (500 ms), clip b
        assertEquals(listOf(Crossfade(4_250L, 4_500L, 0, 1), Crossfade(4_500L, 4_750L, 1, 0)), plan.crossfades)
        assertEquals(500L + 4_000L + 500L + 4_000L - 500L, plan.totalDurationMs)
    }

    @Test
    fun `items on one sequence never overlap one another`() = runTest {
        val plan = plan(
            (1..6).map { clip("c$it", durationMs = 600L + it * 100L) },
            titleCards = true,
            options = PartOptions(
                transitions = listOf(Transition.CROSSFADE, Transition.CUT, Transition.CROSSFADE, Transition.DIP_TO_BLACK, Transition.CROSSFADE),
                leadTransition = Transition.CROSSFADE,
            ),
        )
        (0..1).forEach { sequence ->
            val on = plan.timings.filter { it.sequence == sequence }
            on.zipWithNext().forEach { (first, second) -> assertTrue(second.startMs >= first.endMs, "$first then $second") }
        }
        // Only a crossfade changes sequence.
        assertEquals(plan.timings.zipWithNext().count { (x, y) -> x.sequence != y.sequence }, plan.crossfades.size)
    }

    @Test
    fun `without overlapping crossfades a crossfade is a quick fade`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L)),
            options = PartOptions(transitions = listOf(Transition.CROSSFADE)),
            overlaps = false,
        )
        val (a, b) = plan.timings
        assertEquals(150L, a.dipOutMs)
        assertEquals(150L, b.dipInMs)
        assertEquals(5_000L, plan.totalDurationMs)
        assertEquals(1, plan.sequenceCount)
        assertTrue(plan.crossfades.isEmpty())
    }

    @Test
    fun `missing gaps are cuts`() = runTest {
        val plan = plan(listOf(clip("a"), clip("b"), clip("c")), options = PartOptions(transitions = listOf(Transition.DIP_TO_BLACK)))
        assertEquals(listOf(200L, 0L, 0L), plan.timings.map { it.dipOutMs })
    }

    @Test
    fun `the ramp rises, holds and falls`() {
        assertEquals(0f, PartPlan.rampLevel(0.0, 2_000L, 200L, 200L))
        assertEquals(0.5f, PartPlan.rampLevel(100.0, 2_000L, 200L, 200L))
        assertEquals(1f, PartPlan.rampLevel(1_000.0, 2_000L, 200L, 200L))
        assertEquals(0.5f, PartPlan.rampLevel(1_900.0, 2_000L, 200L, 200L))
        assertEquals(0f, PartPlan.rampLevel(2_000.0, 2_000L, 200L, 200L))
        assertEquals(1f, PartPlan.rampLevel(0.0, 2_000L, 0L, 0L))
        assertEquals(0f, PartPlan.rampLevel(-10.0, 2_000L, 200L, 0L))
    }

    @Test
    fun `the compositor's alpha hands the picture across a crossfade`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L), clip("c", durationMs = 1_000L)),
            options = PartOptions(transitions = listOf(Transition.CROSSFADE, Transition.CROSSFADE)),
        )
        // Sequence 0 is drawn on top; sequence 1 is always drawn whole underneath.
        assertEquals(0, PartPlan.COMPOSITOR_TOP_SEQUENCE)
        listOf(0.0, 1_000.0, 2_500.0, 5_000.0).forEach { assertEquals(1f, plan.sequenceAlpha(1, it)) }
        assertEquals(1f, plan.sequenceAlpha(0, 1_000.0)) // a showing
        assertEquals(0.5f, plan.sequenceAlpha(0, 1_850.0)) // halfway from a to b
        assertEquals(0f, plan.sequenceAlpha(0, 3_000.0)) // b showing, on sequence 1
        assertEquals(0.5f, plan.sequenceAlpha(0, 4_550.0)) // halfway from b back to c
        assertEquals(1f, plan.sequenceAlpha(0, 5_000.0)) // c showing
    }

    // --- text ------------------------------------------------------------------------

    @Test
    fun `a text overlay is split across the items it falls on, in each item's own time`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 3_000L)),
            titleCards = true,
            options = PartOptions(texts = listOf(PartText("Hello", startMs = 1_500L, endMs = 3_200L))),
        )
        // card a 0-500, clip a 500-2500, card b 2500-3000, clip b 3000-6000
        assertEquals(emptyList(), plan.timings[0].texts)
        assertEquals(listOf(ItemText(0, 1_000L, 2_000L)), plan.timings[1].texts)
        assertEquals(listOf(ItemText(0, 0L, 500L)), plan.timings[2].texts)
        assertEquals(listOf(ItemText(0, 0L, 200L)), plan.timings[3].texts)
    }

    @Test
    fun `a text overlay follows the items through a crossfade and slow motion`() = runTest {
        val plan = plan(
            listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 1_000L, speed = ClipSpeed.HALF)),
            options = PartOptions(
                transitions = listOf(Transition.CROSSFADE),
                texts = listOf(PartText("Over", startMs = 1_800L, endMs = 2_500L)),
            ),
        )
        // a 0-2000, b (2000 ms played) starts at 1700.
        assertEquals(1_700L, plan.timings[1].startMs)
        assertEquals(listOf(ItemText(0, 1_800L, 2_000L)), plan.timings[0].texts)
        assertEquals(listOf(ItemText(0, 100L, 800L)), plan.timings[1].texts)
        assertEquals(3_700L, plan.totalDurationMs)
    }

    @Test
    fun `each clip's window on the part's timeline counts cards, the opening card, speed and crossfades`() {
        val clips = listOf(clip("a", durationMs = 2_000L), clip("b", durationMs = 1_000L, speed = ClipSpeed.HALF))
        val options = PartOptions(openingTitle = "Sam · Skateboarding", transitions = listOf(Transition.CROSSFADE))
        // opening 0-500, card a 500-1000, clip a 1000-3000, card b 2750-3250, clip b 3000-5000
        assertEquals(listOf(1_000L to 3_000L, 3_000L to 5_000L), PartPlan.clipWindowsMs(clips, titleCards = true, options = options))
        assertEquals(emptyList(), PartPlan.clipWindowsMs(emptyList(), titleCards = true))
    }

    @Test
    fun `texts are capped at eight, sixty characters, the part's length, and dropped when empty or too short`() = runTest {
        val long = "x".repeat(80)
        val texts = listOf(
            PartText(long, 0L, 1_000L),
            PartText("   ", 0L, 1_000L),
            PartText("late", 3_950L, 9_000L),
            PartText("past", 5_000L, 6_000L),
        ) + (1..8).map { PartText("t$it", 0L, 500L) }
        val plan = plan(listOf(clip("a")), options = PartOptions(texts = texts))
        assertEquals(60, plan.texts.first().text.length)
        // Eight considered; the blank one, the 50 ms one and the one past the end are dropped.
        assertEquals(listOf(long.take(60), "t1", "t2", "t3", "t4"), plan.texts.map { it.text })
        assertTrue(plan.texts.all { it.endMs <= plan.totalDurationMs })
        assertEquals(8, PartPlan.MAX_TEXTS)
        assertEquals(60, PartPlan.MAX_TEXT_CHARS)
    }

    // --- looks -----------------------------------------------------------------------

    @Test
    fun `analog is a 4 by 3 frame, 1440 by 1080 or its portrait equivalent`() = runTest {
        val landscape = plan(listOf(clip("a")), options = PartOptions(look = PartLook.ANALOG))
        assertEquals(1440 to 1080, landscape.outputWidth to landscape.outputHeight)
        val portrait = plan(listOf(clip("p", width = 1080, height = 1920)), options = PartOptions(look = PartLook.ANALOG))
        assertEquals(1080 to 1440, portrait.outputWidth to portrait.outputHeight)
        val small = plan(listOf(clip("s", width = 1280, height = 720)), options = PartOptions(look = PartLook.ANALOG))
        assertEquals(960 to 720, small.outputWidth to small.outputHeight)
        // The other looks keep 16:9.
        val fisheye = plan(listOf(clip("a")), options = PartOptions(look = PartLook.FISHEYE))
        assertEquals(1920 to 1080, fisheye.outputWidth to fisheye.outputHeight)
        assertEquals(PartLook.FISHEYE, fisheye.look)
    }

    @Test
    fun `analog crops the clips that are the frame's way round and fits the others`() = runTest {
        val plan = plan(
            listOf(clip("l"), clip("l2"), clip("p", width = 1080, height = 1920), clip("s", width = 1080, height = 1080)),
            options = PartOptions(look = PartLook.ANALOG),
        )
        assertEquals(listOf(true, true, false, true), plan.items.map { (it as PartItem.Video).fillFrame })
        val plain = plan(listOf(clip("l")))
        assertFalse((plain.items.single() as PartItem.Video).fillFrame)
        assertFalse(PartPlan.fillsFrame(null, 1440, 1080))
    }

    @Test
    fun `the date stamp is the clip's capture date in the rider's zone`() = runTest {
        // 23:30 UTC on 4 October is already 5 October in Tokyo.
        val at = LocalDateTime.of(2026, 10, 4, 23, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals("OCT 04 2026", PartPlan.dateStamp(at, ZoneOffset.UTC))
        assertEquals("OCT 05 2026", PartPlan.dateStamp(at, ZoneId.of("Asia/Tokyo")))
        assertEquals("MAR 09 2025", PartPlan.dateStamp(LocalDateTime.of(2025, 3, 9, 12, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), ZoneOffset.UTC))

        val analog = plan(
            listOf(clip("a", performedAt = at), clip("b", performedAt = null)),
            titleCards = true,
            options = PartOptions(look = PartLook.ANALOG),
            zone = ZoneId.of("Asia/Tokyo"),
        )
        val (a, b) = analog.items.filterIsInstance<PartItem.Video>()
        assertEquals("OCT 05 2026", a.dateStamp)
        assertNull(b.dateStamp)
        // No stamp without the look.
        val none = plan(listOf(clip("a", performedAt = at)))
        assertNull((none.items.single() as PartItem.Video).dateStamp)
    }
}
