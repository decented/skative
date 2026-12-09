package dev.forgesworn.skative.ui.part

import dev.forgesworn.skative.media.ClipSpeed
import dev.forgesworn.skative.media.LookUnavailableException
import dev.forgesworn.skative.media.PartExporter
import dev.forgesworn.skative.media.PartItem
import dev.forgesworn.skative.media.PartLook
import dev.forgesworn.skative.media.PartPlan
import dev.forgesworn.skative.media.TextPosition
import dev.forgesworn.skative.media.TextStyle
import dev.forgesworn.skative.media.Transition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The part editor's phases 2 and 3 (§37a.2, §37a.3) in the view model, against a fake exporter. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartEditsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun useTestMain() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun releaseMain() {
        Dispatchers.resetMain()
    }

    private val zone = ZoneOffset.UTC
    private val now = LocalDateTime.of(2026, 10, 4, 15, 30).toInstant(zone).toEpochMilli()
    private fun at(day: Int) = LocalDateTime.of(2026, 10, day, 12, 0).toInstant(zone).toEpochMilli()

    private fun candidate(id: String, day: Int, spot: String? = null) = PartCandidate(
        claimId = id,
        label = "Trick $id",
        stickerPath = null,
        performedAt = at(day),
        landed = true,
        inTheBag = false,
        filePath = "/clips/$id.mp4",
        rangeStartInFileMs = 0L,
        durationMs = 4_000L,
        width = 1920,
        height = 1080,
        spotLabel = spot,
    )

    /** Newest first, as the source gives them. */
    private val all = listOf(candidate("c", 3, spot = "Southbank"), candidate("b", 2, spot = "Southbank"), candidate("a", 1, spot = "Stockwell"))

    private class Exporter(private val refuseLooks: Int = 0) : PartExporter {
        val plans = mutableListOf<PartPlan>()
        private var refused = 0

        override suspend fun export(plan: PartPlan, fileName: String, onProgress: (Float) -> Unit): File {
            plans += plan
            if (plan.look != PartLook.NONE && refused < refuseLooks) {
                refused++
                throw LookUnavailableException(plan.look)
            }
            return File("/cache/shared-out/$fileName")
        }
    }

    private fun viewModel(exporter: PartExporter = Exporter()) = PartViewModel(
        source = { MutableStateFlow(all).map { PartCandidates.Found(it) } },
        exporter = exporter,
        sizeOf = { null },
        fileExists = { true },
        nowMillis = { now },
        zone = zone,
        openingTitle = "Sam · Skateboarding",
    ).also { screen -> listOf("a", "b", "c").forEach(screen::onToggle) }

    // --- slow motion ------------------------------------------------------------------

    @Test
    fun `the speed chip goes 1x, half, quarter and back, and the total follows`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.setTitleCards(false)
        assertEquals(12_000L, screen.state.value.totalMs)
        screen.cycleSpeed("b")
        assertEquals(ClipSpeed.HALF, screen.state.value.rows[1].speed)
        assertEquals(16_000L, screen.state.value.totalMs)
        screen.cycleSpeed("b")
        assertEquals(ClipSpeed.QUARTER, screen.state.value.rows[1].speed)
        assertEquals(8_000L + 16_000L, screen.state.value.totalMs)
        screen.cycleSpeed("b")
        assertEquals(ClipSpeed.NORMAL, screen.state.value.rows[1].speed)
        screen.setSpeed("a", ClipSpeed.HALF)
        assertEquals(8_000L, screen.state.value.rows[0].playedMs)
    }

    @Test
    fun `a slowed row reaches the plan muted`() = runTest(dispatcher) {
        val exporter = Exporter()
        val screen = viewModel(exporter)
        screen.setSpeed("b", ClipSpeed.HALF)
        screen.makePart()
        val videos = exporter.plans.single().items.filterIsInstance<PartItem.Video>()
        assertEquals(listOf(false, true, false), videos.map { it.removeAudio })
        assertEquals(listOf(1, 2, 1), videos.map { it.slowdown })
    }

    // --- transitions ------------------------------------------------------------------

    @Test
    fun `each gap cycles cut, crossfade, dip, and there is one gap fewer than rows`() = runTest(dispatcher) {
        val screen = viewModel()
        assertEquals(listOf(Transition.CUT, Transition.CUT), screen.state.value.gaps)
        screen.cycleTransition(1)
        assertEquals(listOf(Transition.CUT, Transition.CROSSFADE), screen.state.value.gaps)
        screen.cycleTransition(1)
        assertEquals(Transition.DIP_TO_BLACK, screen.state.value.gaps[1])
        screen.cycleTransition(1)
        assertEquals(Transition.CUT, screen.state.value.gaps[1])
        screen.cycleTransition(5) // no such gap
        assertEquals(2, screen.state.value.gaps.size)
    }

    @Test
    fun `all gaps sets every gap, the part's start, and gaps made later`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.setTransition(0, Transition.CROSSFADE)
        screen.setAllGaps(Transition.DIP_TO_BLACK)
        assertEquals(listOf(Transition.DIP_TO_BLACK, Transition.DIP_TO_BLACK), screen.state.value.gaps)
        assertEquals(Transition.DIP_TO_BLACK, screen.state.value.options.leadTransition)
        screen.onToggle("b")
        screen.onToggle("b")
        assertEquals(listOf(Transition.DIP_TO_BLACK, Transition.DIP_TO_BLACK), screen.state.value.gaps)
    }

    @Test
    fun `taking a row out takes its gap with it`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.setTransition(0, Transition.DIP_TO_BLACK) // a | b
        screen.setTransition(1, Transition.CROSSFADE) // b | c
        screen.remove("a")
        assertEquals(listOf(Transition.CROSSFADE), screen.state.value.gaps)
        screen.remove("c")
        assertEquals(emptyList(), screen.state.value.gaps)
    }

    @Test
    fun `the gaps reach the plan, cards and all`() = runTest(dispatcher) {
        val exporter = Exporter()
        val screen = viewModel(exporter)
        screen.setTransition(0, Transition.DIP_TO_BLACK)
        screen.makePart()
        val timings = exporter.plans.single().timings
        // card a, a, card b, b, card c, c: the a | b gap dips both joins into b's group.
        assertEquals(listOf(0L, 200L, 200L, 0L, 0L, 0L), timings.map { it.dipOutMs })
    }

    // --- opening card -----------------------------------------------------------------

    @Test
    fun `the opening card is off until asked for, then says rider and sport`() = runTest(dispatcher) {
        val exporter = Exporter()
        val screen = viewModel(exporter)
        assertFalse(screen.state.value.openingCard)
        val without = screen.state.value.totalMs
        screen.setOpeningCard(true)
        assertEquals(without + PartPlan.CARD_MS, screen.state.value.totalMs)
        screen.makePart()
        assertEquals("Sam · Skateboarding", (exporter.plans.single().items.first() as PartItem.Card).title)
    }

    @Test
    fun `the opening title is rider and sport, or the sport alone`() {
        assertEquals("Sam · Skateboarding", PartViewModel.openingTitle("Sam", "Skateboarding"))
        assertEquals("Skateboarding", PartViewModel.openingTitle(null, "Skateboarding"))
        assertEquals("Skateboarding", PartViewModel.openingTitle("  ", "Skateboarding"))
    }

    // --- text ---------------------------------------------------------------------------

    @Test
    fun `text is added, edited, placed, styled and timed`() = runTest(dispatcher) {
        val screen = viewModel()
        val index = screen.addText()
        assertEquals(0, index)
        val added = screen.state.value.texts.single()
        assertEquals(0L to 3_000L, added.startMs to added.endMs)
        assertEquals(TextPosition.BOTTOM, added.position)
        assertEquals(TextStyle.STICKER, added.style)

        screen.updateText(0, "x".repeat(80))
        assertEquals(60, screen.state.value.texts[0].text.length)
        screen.setTextPosition(0, TextPosition.TOP)
        screen.setTextStyle(0, TextStyle.PLAIN)
        screen.setTextTiming(0, 0L, 9_000L)
        with(screen.state.value.texts[0]) {
            assertEquals(TextPosition.TOP, position)
            assertEquals(TextStyle.PLAIN, style)
            assertEquals(9_000L, endMs)
        }
        // A handle never closes in under half a second.
        screen.setTextTiming(0, 8_900L, 9_000L)
        assertEquals(8_500L, screen.state.value.texts[0].startMs)
        screen.removeText(0)
        assertTrue(screen.state.value.texts.isEmpty())
    }

    @Test
    fun `eight texts at most`() = runTest(dispatcher) {
        val screen = viewModel()
        repeat(8) { assertNotNull(screen.addText("t$it")) }
        assertNull(screen.addText("ninth"))
        assertEquals(8, screen.state.value.texts.size)
    }

    @Test
    fun `a spot is one tap, over the first clip filmed there`() = runTest(dispatcher) {
        val screen = viewModel()
        assertEquals(listOf("Stockwell", "Southbank"), screen.state.value.spots)
        screen.addSpotText("Southbank")
        val spot = screen.state.value.texts.single()
        assertEquals("Southbank", spot.text)
        // card a 0-500, a 500-4500, card b 4500-5000, b 5000-9000
        assertEquals(5_000L to 9_000L, spot.startMs to spot.endMs)
    }

    @Test
    fun `closing the sheet drops empty text`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.openTextSheet()
        assertTrue(screen.state.value.textSheet)
        screen.addText()
        screen.addText("Kept")
        screen.closeTextSheet()
        assertFalse(screen.state.value.textSheet)
        assertEquals(listOf("Kept"), screen.state.value.texts.map { it.text })
    }

    @Test
    fun `the texts reach the plan`() = runTest(dispatcher) {
        val exporter = Exporter()
        val screen = viewModel(exporter)
        screen.addText("Hello")
        screen.makePart()
        assertEquals(listOf("Hello"), exporter.plans.single().texts.map { it.text })
    }

    // --- looks ---------------------------------------------------------------------------

    @Test
    fun `the look reaches the plan, ANALOG at 4 by 3 with the capture dates`() = runTest(dispatcher) {
        val exporter = Exporter()
        val screen = viewModel(exporter)
        screen.setLook(PartLook.ANALOG)
        screen.makePart()
        val plan = exporter.plans.single()
        assertEquals(PartLook.ANALOG, plan.look)
        assertEquals(1440 to 1080, plan.outputWidth to plan.outputHeight)
        assertEquals(listOf("OCT 01 2026", "OCT 02 2026", "OCT 03 2026"), plan.items.filterIsInstance<PartItem.Video>().map { it.dateStamp })
    }

    @Test
    fun `a look that will not compile here makes the part without it, once, and says so`() = runTest(dispatcher) {
        val exporter = Exporter(refuseLooks = 1)
        val screen = viewModel(exporter)
        screen.setLook(PartLook.FISHEYE)
        screen.makePart()
        assertEquals(listOf(PartLook.FISHEYE, PartLook.NONE), exporter.plans.map { it.look })
        with(screen.state.value) {
            assertTrue(lookDropped)
            assertEquals(PartLook.NONE, look)
            assertFalse(failed)
            assertNotNull(exported)
        }
        // Choosing a look again clears the line.
        screen.setLook(PartLook.ANALOG)
        assertFalse(screen.state.value.lookDropped)
    }

    @Test
    fun `a part that fails without its look as well is a failed part, not a loop`() = runTest(dispatcher) {
        val failing = object : PartExporter {
            var calls = 0
            override suspend fun export(plan: PartPlan, fileName: String, onProgress: (Float) -> Unit): File {
                calls++
                if (plan.look != PartLook.NONE) throw LookUnavailableException(plan.look)
                error("the encoder said no")
            }
        }
        val screen = viewModel(failing)
        screen.setLook(PartLook.ANALOG)
        screen.makePart()
        assertEquals(2, failing.calls)
        assertTrue(screen.state.value.failed)
        assertFalse(screen.state.value.exporting)
    }
}
