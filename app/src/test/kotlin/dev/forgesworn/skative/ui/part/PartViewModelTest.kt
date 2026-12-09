package dev.forgesworn.skative.ui.part

import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.media.ClipSound
import dev.forgesworn.skative.media.PartExporter
import dev.forgesworn.skative.media.PartItem
import dev.forgesworn.skative.media.PartPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The part editor (§37a.1) against a fake exporter: Transformer needs a real device. */
@OptIn(ExperimentalCoroutinesApi::class)
class PartViewModelTest {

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
    private fun at(year: Int, month: Int, day: Int) = LocalDateTime.of(year, month, day, 12, 0).toInstant(zone).toEpochMilli()

    private fun candidate(
        id: String,
        performedAt: Long,
        landed: Boolean = true,
        inTheBag: Boolean = false,
        durationMs: Long = 4_000L,
        width: Int? = 1920,
        height: Int? = 1080,
        rangeStartInFileMs: Long = 0L,
    ) = PartCandidate(
        claimId = id,
        label = "Trick $id",
        stickerPath = null,
        performedAt = performedAt,
        landed = landed,
        inTheBag = inTheBag,
        filePath = "/clips/$id.mp4",
        rangeStartInFileMs = rangeStartInFileMs,
        durationMs = durationMs,
        width = width,
        height = height,
    )

    /** Records what it was asked to export; parks until [finish] when [park] is set. */
    private class FakeExporter(val park: Boolean = false, val fail: Boolean = false) : PartExporter {
        val plans = mutableListOf<PartPlan>()
        val names = mutableListOf<String>()
        var cancelled = false
        val finish = CompletableDeferred<Unit>()
        var report: ((Float) -> Unit)? = null

        override suspend fun export(plan: PartPlan, fileName: String, onProgress: (Float) -> Unit): File {
            plans += plan
            names += fileName
            report = onProgress
            if (fail) error("the encoder said no")
            if (park) {
                try {
                    finish.await()
                } catch (e: CancellationException) {
                    cancelled = true
                    throw e
                }
            }
            return File("/cache/shared-out/$fileName")
        }
    }

    private val april = candidate("april", at(2026, 4, 2))
    private val bail = candidate("bail", at(2026, 9, 20), landed = false)
    private val bagged = candidate("bagged", at(2026, 10, 1), inTheBag = true)
    private val lastYear = candidate("last-year", at(2025, 10, 3), inTheBag = true)
    private val today = candidate("today", at(2026, 10, 4))

    /** Newest first, as the source gives them. */
    private val all = listOf(today, bagged, bail, april, lastYear)

    private fun viewModel(
        candidates: List<PartCandidate> = all,
        exporter: PartExporter = FakeExporter(),
        sizeOf: suspend (String) -> Pair<Int, Int>? = { null },
        source: MutableStateFlow<List<PartCandidate>> = MutableStateFlow(candidates),
        missing: Int = 0,
        fileExists: (String) -> Boolean = { true },
    ) = PartViewModel(
        source = { source.map { PartCandidates.Found(it, missing) } },
        exporter = exporter,
        sizeOf = sizeOf,
        fileExists = fileExists,
        nowMillis = { now },
        zone = zone,
    )

    private fun PartViewModel.ids() = state.value.rows.map { it.claimId }

    @Test
    fun `saving captures render owner title and source labels without invoking external export`() = runTest(dispatcher) {
        var owner = "a".repeat(64)
        val exporter = FakeExporter(park = true)
        var request: dev.forgesworn.skative.data.PartSaveRequest? = null
        val model = PartViewModel(
            source = { kotlinx.coroutines.flow.flowOf(PartCandidates.Found(listOf(today.copy(trickId = "ollie")), 0)) },
            exporter = exporter, sizeOf = { 1920 to 1080 }, fileExists = { true },
            saver = dev.forgesworn.skative.data.PartSaver { _, captured -> request = captured; "saved-1" },
            owner = { owner }, sportId = "skate",
        )
        model.onToggle(today.claimId); model.setPartTitle("My October part"); model.savePart()
        owner = "b".repeat(64); model.setPartTitle("Changed during render")
        exporter.finish.complete(Unit)
        assertEquals("a".repeat(64), request?.owner)
        assertEquals("My October part", request?.title)
        assertEquals("ollie", request?.sources?.get(today.claimId)?.trickId)
        assertEquals("Trick today", request?.sources?.get(today.claimId)?.label)
        assertEquals(exporter.plans.single(), request?.plan)
        assertEquals("saved-1", model.state.value.savedPartId)
        assertNull(model.state.value.exported)
    }

    @Test
    fun `canceled render saves nothing and signed out save does not start rendering`() = runTest(dispatcher) {
        val exporter = FakeExporter(park = true)
        var saved = false
        var owner: String? = null
        val model = PartViewModel(
            source = { kotlinx.coroutines.flow.flowOf(PartCandidates.Found(listOf(today), 0)) },
            exporter = exporter, sizeOf = { 1920 to 1080 }, fileExists = { true },
            saver = dev.forgesworn.skative.data.PartSaver { _, _ -> saved = true; "saved-1" }, owner = { owner },
        )
        model.onToggle(today.claimId); model.savePart()
        assertTrue(exporter.plans.isEmpty()); assertTrue(model.state.value.saveError != null)
        owner = "a".repeat(64); model.savePart(); model.cancelExport(); exporter.finish.complete(Unit)
        assertFalse(saved); assertNull(model.state.value.savedPartId); assertFalse(model.state.value.exporting)
    }

    // --- pick --------------------------------------------------------------

    @Test
    fun `the chips narrow the grid to the bag, to landed, or show everything`() = runTest(dispatcher) {
        val screen = viewModel()
        assertTrue(screen.state.value.loaded)
        assertEquals(all, screen.state.value.shown)
        screen.onFilter(PartFilter.LANDED)
        assertEquals(listOf(today, bagged, april, lastYear), screen.state.value.shown)
        screen.onFilter(PartFilter.IN_THE_BAG)
        assertEquals(listOf(bagged, lastYear), screen.state.value.shown)
    }

    @Test
    fun `picks go into the part oldest first, whatever order they were tapped in`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onToggle("today")
        screen.onToggle("april")
        screen.onToggle("bagged")
        assertEquals(listOf("april", "bagged", "today"), screen.ids())
        screen.onToggle("bagged")
        assertEquals(listOf("april", "today"), screen.ids())
    }

    @Test
    fun `the sixty-first pick is refused with the line, and taking one off clears it`() = runTest(dispatcher) {
        val many = (1..61).map { candidate("c$it", at(2026, 1, 1) + it) }
        val screen = viewModel(candidates = many)
        many.take(60).forEach { screen.onToggle(it.claimId) }
        assertFalse(screen.state.value.atCap)
        screen.onToggle("c61")
        assertTrue(screen.state.value.atCap)
        assertEquals(60, screen.state.value.rows.size)
        screen.onToggle("c1")
        assertFalse(screen.state.value.atCap)
        assertEquals(59, screen.state.value.rows.size)
    }

    @Test
    fun `this month and this year pick from what the chip shows`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onQuickSelect(PartQuickSelect.THIS_MONTH)
        assertEquals(listOf("bagged", "today"), screen.ids())
        screen.onQuickSelect(PartQuickSelect.THIS_YEAR)
        assertEquals(listOf("april", "bail", "bagged", "today"), screen.ids())
        screen.onFilter(PartFilter.LANDED)
        screen.onQuickSelect(PartQuickSelect.THIS_YEAR)
        assertEquals(listOf("april", "bagged", "today"), screen.ids())
    }

    @Test
    fun `everything in the bag picks the bag and moves the chip there`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onQuickSelect(PartQuickSelect.EVERYTHING_IN_THE_BAG)
        assertEquals(listOf("last-year", "bagged"), screen.ids())
        assertEquals(PartFilter.IN_THE_BAG, screen.state.value.filter)
    }

    @Test
    fun `a quick select past the cap keeps the newest sixty, oldest first`() = runTest(dispatcher) {
        val many = (1..70).map { candidate("c$it", at(2026, 10, 1) + it * 1_000L) }.reversed()
        val screen = viewModel(candidates = many)
        screen.onQuickSelect(PartQuickSelect.THIS_MONTH)
        assertTrue(screen.state.value.atCap)
        assertEquals((11..70).map { "c$it" }, screen.ids())
    }

    @Test
    fun `a quick select keeps the cut of a clip already in the part`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onToggle("today")
        screen.onTrimChanged("today", 1_000L, 4_000L)
        screen.onQuickSelect(PartQuickSelect.THIS_MONTH)
        assertEquals(1_000L, screen.state.value.rows.first { it.claimId == "today" }.inMs)
    }

    @Test
    fun `a claim deleted elsewhere leaves the part`() = runTest(dispatcher) {
        val source = MutableStateFlow(all)
        val screen = viewModel(source = source)
        screen.onToggle("april")
        screen.onToggle("today")
        source.value = all - april
        assertEquals(listOf("today"), screen.ids())
    }

    // --- steps -------------------------------------------------------------

    @Test
    fun `order and finish need something picked, and back steps back`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onStepSelected(PartStep.ORDER)
        assertEquals(PartStep.PICK, screen.state.value.step)
        screen.onToggle("today")
        screen.onStepSelected(PartStep.FINISH)
        assertEquals(PartStep.FINISH, screen.state.value.step)
        assertTrue(screen.onBack())
        assertEquals(PartStep.ORDER, screen.state.value.step)
        screen.openTrim("today")
        assertTrue(screen.onBack())
        assertNull(screen.state.value.trimming)
        assertEquals(PartStep.ORDER, screen.state.value.step)
        assertTrue(screen.onBack())
        assertFalse(screen.onBack())
    }

    // --- order and trim ------------------------------------------------------

    @Test
    fun `arrows move a clip and stop at the ends, and a removed clip goes`() = runTest(dispatcher) {
        val screen = viewModel()
        listOf("april", "bagged", "today").forEach(screen::onToggle)
        screen.moveUp("today")
        assertEquals(listOf("april", "today", "bagged"), screen.ids())
        screen.moveUp("april")
        assertEquals(listOf("april", "today", "bagged"), screen.ids())
        screen.moveDown("bagged")
        assertEquals(listOf("april", "today", "bagged"), screen.ids())
        screen.moveDown("april")
        assertEquals(listOf("today", "april", "bagged"), screen.ids())
        screen.remove("april")
        assertEquals(listOf("today", "bagged"), screen.ids())
    }

    @Test
    fun `removing the last clip goes back to picking`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onToggle("today")
        screen.onStepSelected(PartStep.ORDER)
        screen.remove("today")
        assertEquals(PartStep.PICK, screen.state.value.step)
    }

    @Test
    fun `a new pick after reordering goes before the first clip filmed after it`() = runTest(dispatcher) {
        val screen = viewModel()
        listOf("april", "today").forEach(screen::onToggle)
        screen.moveUp("today")
        screen.onToggle("bagged")
        assertEquals(listOf("bagged", "today", "april"), screen.ids())
    }

    @Test
    fun `a trim moves only the handle that moved, and never under half a second`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.onToggle("today")
        screen.onTrimChanged("today", 1_000L, 4_000L)
        screen.onTrimChanged("today", 1_000L, 1_200L)
        val row = screen.state.value.rows.single()
        assertEquals(1_000L, row.inMs)
        assertEquals(1_500L, row.outMs)
        assertEquals(500L + 500L, screen.state.value.totalMs)
    }

    @Test
    fun `the total counts the cards only while the switch is on`() = runTest(dispatcher) {
        val screen = viewModel()
        listOf("april", "today").forEach(screen::onToggle)
        assertEquals(8_000L + 1_000L, screen.state.value.totalMs)
        screen.setTitleCards(false)
        assertEquals(8_000L, screen.state.value.totalMs)
    }

    // --- finish --------------------------------------------------------------

    @Test
    fun `adding a track puts the clips under it, and taking it off puts them back on`() = runTest(dispatcher) {
        val screen = viewModel()
        assertEquals(ClipSound.ON, screen.state.value.clipSound)
        screen.setClipSound(ClipSound.UNDER_TRACK)
        assertEquals(ClipSound.ON, screen.state.value.clipSound)
        screen.onTrackPicked("content://audio/1", "tune.mp3")
        assertEquals(ClipSound.UNDER_TRACK, screen.state.value.clipSound)
        assertEquals("tune.mp3", screen.state.value.trackName)
        screen.removeTrack()
        assertEquals(ClipSound.ON, screen.state.value.clipSound)
        assertNull(screen.state.value.trackUri)
    }

    @Test
    fun `off stays off when a track comes and goes`() = runTest(dispatcher) {
        val screen = viewModel()
        screen.setClipSound(ClipSound.OFF)
        screen.onTrackPicked("content://audio/1", null)
        assertEquals(ClipSound.OFF, screen.state.value.clipSound)
        screen.removeTrack()
        assertEquals(ClipSound.OFF, screen.state.value.clipSound)
    }

    @Test
    fun `make the part hands the exporter the plan and a part file named for now`() = runTest(dispatcher) {
        val exporter = FakeExporter()
        val screen = viewModel(exporter = exporter)
        listOf("today", "april").forEach(screen::onToggle)
        screen.onTrimChanged("april", 500L, 4_000L)
        screen.onTrackPicked("content://audio/1", "tune.mp3")
        screen.makePart()

        val plan = exporter.plans.single()
        assertEquals("part-20261004-1530.mp4", exporter.names.single())
        assertEquals(
            listOf("Trick april", "april", "Trick today", "today"),
            plan.items.map { if (it is PartItem.Card) it.title else (it as PartItem.Video).claimId },
        )
        assertEquals(500L, (plan.items[1] as PartItem.Video).startMs)
        assertEquals("content://audio/1", plan.trackUri)
        assertEquals(ClipSound.UNDER_TRACK, plan.clipSound)
        assertEquals(File("/cache/shared-out/part-20261004-1530.mp4"), screen.state.value.exported)
        assertFalse(screen.state.value.exporting)

        screen.onExportedHandled()
        assertNull(screen.state.value.exported)
    }

    @Test
    fun `older clips with no size are measured for the plan`() = runTest(dispatcher) {
        val exporter = FakeExporter()
        val old = candidate("old", at(2026, 1, 1), width = null, height = null)
        val screen = viewModel(candidates = listOf(old), exporter = exporter, sizeOf = { 1080 to 1920 })
        screen.onToggle("old")
        screen.makePart()
        assertEquals(1080 to 1920, exporter.plans.single().let { it.outputWidth to it.outputHeight })
    }

    @Test
    fun `progress shows while it exports, and cancel stops the exporter`() = runTest(dispatcher) {
        val exporter = FakeExporter(park = true)
        val screen = viewModel(exporter = exporter)
        screen.onToggle("today")
        screen.makePart()
        assertTrue(screen.state.value.exporting)
        assertNull(screen.state.value.progress)
        exporter.report!!(0.4f)
        assertEquals(0.4f, screen.state.value.progress)

        screen.cancelExport()
        assertTrue(exporter.cancelled)
        assertFalse(screen.state.value.exporting)
        assertNull(screen.state.value.exported)
        assertFalse(screen.state.value.failed)
    }

    @Test
    fun `a failed export says so and can be tried again`() = runTest(dispatcher) {
        val screen = viewModel(exporter = FakeExporter(fail = true))
        screen.onToggle("today")
        screen.makePart()
        assertTrue(screen.state.value.failed)
        assertFalse(screen.state.value.exporting)
        screen.dismissError()
        assertFalse(screen.state.value.failed)
    }

    @Test
    fun `nothing picked makes nothing`() = runTest(dispatcher) {
        val exporter = FakeExporter()
        val screen = viewModel(exporter = exporter)
        screen.makePart()
        assertTrue(exporter.plans.isEmpty())
        assertFalse(screen.state.value.exporting)
    }

    @Test
    fun `the number of clips left out for a missing file is on the state`() = runTest(dispatcher) {
        assertEquals(0, viewModel().state.value.missing)
        assertEquals(3, viewModel(missing = 3).state.value.missing)
    }

    @Test
    fun `a picked clip that has vanished since fails the part by name, and nothing is exported`() = runTest(dispatcher) {
        val exporter = FakeExporter()
        val screen = viewModel(exporter = exporter, fileExists = { it != "/clips/april.mp4" })
        listOf("today", "april").forEach(screen::onToggle)
        screen.makePart()

        assertTrue(exporter.plans.isEmpty())
        assertTrue(screen.state.value.failed)
        assertEquals("Trick april", screen.state.value.missingClip)
        assertFalse(screen.state.value.exporting)

        screen.dismissError()
        assertFalse(screen.state.value.failed)
        assertNull(screen.state.value.missingClip)
    }

    @Test
    fun `another failure carries no clip name`() = runTest(dispatcher) {
        val screen = viewModel(exporter = FakeExporter(fail = true))
        screen.onToggle("today")
        screen.makePart()
        assertTrue(screen.state.value.failed)
        assertNull(screen.state.value.missingClip)
    }

    @Test
    fun `making the part while it is being made is ignored`() = runTest(dispatcher) {
        val exporter = FakeExporter(park = true)
        val screen = viewModel(exporter = exporter)
        screen.onToggle("today")
        screen.makePart()
        screen.makePart()
        assertEquals(1, exporter.plans.size)
        exporter.finish.complete(Unit)
    }

    @Test
    fun `a flagged source clip reaches the save with its under-18 flag`() = runTest(dispatcher) {
        val exporter = FakeExporter(park = true)
        var request: dev.forgesworn.skative.data.PartSaveRequest? = null
        val flagged = today.copy(notForU18 = true)
        val model = PartViewModel(
            source = { kotlinx.coroutines.flow.flowOf(PartCandidates.Found(listOf(flagged, bagged), 0)) },
            exporter = exporter, sizeOf = { 1920 to 1080 }, fileExists = { true },
            saver = dev.forgesworn.skative.data.PartSaver { _, captured -> request = captured; "saved-1" },
            owner = { "a".repeat(64) }, sportId = "skate",
        )
        model.onToggle(today.claimId); model.onToggle(bagged.claimId); model.setPartTitle("Mixed"); model.savePart()
        exporter.finish.complete(Unit)
        assertTrue(request!!.sources.getValue(today.claimId).notForU18)
        assertFalse(request!!.sources.getValue(bagged.claimId).notForU18)
    }

    private fun job(id: String, type: String, state: String, createdAt: Long, error: String? = null) =
        OutboxEntity(id, type, "p1", "{}", state, 0, error, 0, createdAt, createdAt, "a".repeat(64))

    @Test
    fun `the part screen shows and retries the failed withdrawal ahead of the publish it blocks`() {
        val withdrawal = job("w", "UNPUBLISH_PART", "FAILED", createdAt = 10)
        val publish = job("p", "PUBLISH_PART", "FAILED", createdAt = 11)
        assertEquals("w", SavedPartJobs.blocking(listOf(publish, withdrawal))?.id)
        // The same millisecond: the withdrawal still wins, since the publish is queued behind it.
        assertEquals("w", SavedPartJobs.blocking(listOf(publish.copy(createdAt = 10), withdrawal))?.id)
        // Retry puts every failed job back, withdrawal first, so the publish is not left failing on "Waiting...".
        assertEquals(listOf("w", "p"), SavedPartJobs.failed(listOf(publish, withdrawal)).map { it.id })
        // Finished jobs are never shown.
        assertNull(SavedPartJobs.blocking(listOf(job("d", "PUBLISH_PART", "DONE", 1))))
    }

    @Test
    fun `a failure never shows a class name`() {
        assertEquals("No relay accepted this part. It will retry.", SavedPartJobs.plain("No relay accepted this part. It will retry."))
        assertNull(SavedPartJobs.plain("java.net.SocketTimeoutException: timeout"))
        assertNull(SavedPartJobs.plain("SocketTimeoutException"))
        assertNull(SavedPartJobs.plain("kotlin.IllegalStateException"))
        assertNull(SavedPartJobs.plain(null))
        assertNull(SavedPartJobs.plain("  "))
    }
}
