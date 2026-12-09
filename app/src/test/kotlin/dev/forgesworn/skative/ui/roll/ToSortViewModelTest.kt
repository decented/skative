package dev.forgesworn.skative.ui.roll

import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** To sort (decisions-v0.2 §38b): what it lists, what a discard takes, and a "same trick" run. */
@OptIn(ExperimentalCoroutinesApi::class)
class ToSortViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun useTestMain() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun releaseMain() {
        Dispatchers.resetMain()
    }

    private fun item(id: String, roll: String, size: Long = 10L) = ToSortItem(
        source = SourceVideo(
            id = id,
            sha256 = "sha-$id",
            durationMs = 15_000L,
            width = 1920,
            height = 1080,
            origin = SourceOrigin.ROLL,
        ),
        rollId = roll,
        thumbnail = null,
        sizeBytes = size,
    )

    /** To sort as the scrapbook would have it: tagging or discarding a take takes it off. */
    private class FakeSource(initial: List<ToSortItem>) : ToSortSource {
        val items = MutableStateFlow(initial)
        val tricks = mutableMapOf<String, String>()
        val discarded = mutableListOf<String>()

        override fun observe(): Flow<List<ToSortItem>> = items

        override suspend fun stillToSort(): Set<String> = items.value.mapTo(mutableSetOf()) { it.source.id }

        override suspend fun trickCutFrom(sourceVideoId: String): String? = tricks[sourceVideoId]

        override suspend fun discard(sourceVideoId: String) {
            discarded += sourceVideoId
            items.value = items.value.filterNot { it.source.id == sourceVideoId }
        }

        /** The rider saved a clip of [id] as [trick] in the tagging flow. */
        fun tag(id: String, trick: String) {
            tricks[id] = trick
            items.value = items.value.filterNot { it.source.id == id }
        }
    }

    // --- the list ------------------------------------------------------------

    @Test
    fun `opened from stop it shows this roll, and the space is every roll's`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1", 5), item("b", "roll-2", 7), item("c", "roll-1", 11)))
        val screen = ToSortViewModel(rollId = "roll-1", source = source)

        assertEquals(listOf("a", "c"), screen.state.value.visible.map { it.source.id })
        assertEquals(23L, screen.state.value.spaceBytes)
        assertEquals(1, screen.state.value.elsewhere)

        screen.onShowAll(true)
        assertEquals(listOf("a", "b", "c"), screen.state.value.visible.map { it.source.id })
    }

    @Test
    fun `opened from the shelf it shows every quick keep`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-2")))
        val screen = ToSortViewModel(rollId = null, source = source)

        assertEquals(2, screen.state.value.visible.size)
        assertEquals(0, screen.state.value.elsewhere)
    }

    // --- discarding ------------------------------------------------------------

    @Test
    fun `discard with nothing selected is the rest of this roll, and only after asking`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-2"), item("c", "roll-1")))
        val screen = ToSortViewModel(rollId = "roll-1", source = source)

        screen.onDiscard()
        assertEquals(listOf("a", "c"), screen.state.value.confirmDiscard)
        assertEquals(emptyList(), source.discarded)

        screen.onDiscardConfirmed()
        assertEquals(listOf("a", "c"), source.discarded)
        assertNull(screen.state.value.confirmDiscard)
        assertEquals(listOf("b"), source.items.value.map { it.source.id })
    }

    @Test
    fun `discard with a selection takes only the selection`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-1")))
        val screen = ToSortViewModel(rollId = "roll-1", source = source)

        screen.onToggleSelected("b")
        screen.onDiscard()
        screen.onDiscardCancelled()
        assertEquals(emptyList(), source.discarded)

        screen.onDiscard()
        screen.onDiscardConfirmed()
        assertEquals(listOf("b"), source.discarded)
    }

    @Test
    fun `with every roll showing, the rest is still only this roll's`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-2")))
        val screen = ToSortViewModel(rollId = "roll-1", source = source)
        screen.onShowAll(true)

        screen.onDiscard()

        assertEquals(listOf("a"), screen.state.value.confirmDiscard)
        assertEquals(1, screen.state.value.restOfRoll)
    }

    @Test
    fun `opened on every roll, a discard needs a selection`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-2")))
        val screen = ToSortViewModel(rollId = null, source = source)

        screen.onDiscard()
        assertNull(screen.state.value.confirmDiscard)
        assertEquals(0, screen.state.value.restOfRoll)

        screen.onToggleSelected("b")
        screen.onDiscard()
        assertEquals(listOf("b"), screen.state.value.confirmDiscard)
    }

    @Test
    fun `a take that leaves the list leaves the selection`() {
        val kept = ToSortList.prune(setOf("a", "b"), listOf(item("a", "r")))
        assertEquals(setOf("a"), kept)
    }

    // --- tagging -----------------------------------------------------------------

    @Test
    fun `tagging one take opens the ordinary flow with no trick chosen`() = runTest(dispatcher) {
        val screen = ToSortViewModel(rollId = "roll-1", source = FakeSource(listOf(item("a", "roll-1"))))

        screen.onTag("a")

        assertEquals("a", screen.state.value.tagRequest?.sourceVideoId)
        assertNull(screen.state.value.tagRequest?.trickId)
        assertNull(screen.state.value.run)
    }

    @Test
    fun `several tagged as one trick open one after another, the rest on the first one's trick`() =
        runTest(dispatcher) {
            val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-1"), item("c", "roll-1")))
            val screen = ToSortViewModel(rollId = "roll-1", source = source)
            screen.onToggleSelected("a")
            screen.onToggleSelected("c")

            screen.onTagSelectedAsOne()
            assertEquals("a", screen.state.value.tagRequest?.sourceVideoId)
            assertNull(screen.state.value.tagRequest?.trickId)
            screen.onTagShown()
            source.tag("a", "kickflip")
            screen.onResumed()

            assertEquals("c", screen.state.value.tagRequest?.sourceVideoId)
            assertEquals("kickflip", screen.state.value.tagRequest?.trickId)
            screen.onTagShown()
            source.tag("c", "kickflip")
            screen.onResumed()

            assertNull(screen.state.value.tagRequest)
            assertNull(screen.state.value.run)
            assertEquals(listOf("b"), source.items.value.map { it.source.id })
        }

    @Test
    fun `backing out of one take of a run stops the run there`() = runTest(dispatcher) {
        val source = FakeSource(listOf(item("a", "roll-1"), item("b", "roll-1")))
        val screen = ToSortViewModel(rollId = "roll-1", source = source)
        screen.onToggleSelected("a")
        screen.onToggleSelected("b")

        screen.onTagSelectedAsOne()
        screen.onTagShown()
        screen.onResumed()

        assertNull(screen.state.value.tagRequest)
        assertNull(screen.state.value.run)
        assertTrue(screen.state.value.runStopped)
    }

    @Test
    fun `a resume that is not a return from tagging does nothing`() = runTest(dispatcher) {
        val screen = ToSortViewModel(rollId = null, source = FakeSource(listOf(item("a", "roll-1"))))
        screen.onResumed()
        assertNull(screen.state.value.tagRequest)
    }

    @Test
    fun `a run skips a take that left to sort some other way meanwhile`() {
        val run = TagRun(listOf("a", "b", "c"))
        val step = TagRuns.afterReturn(run, stillToSort = setOf("c"), trickOfCurrent = "ollie")

        assertEquals(TagStep.Open(TagRun(listOf("a", "b", "c"), index = 2, trickId = "ollie"), "c", "ollie"), step)
    }

    @Test
    fun `a run keeps the first trick even if a later lookup finds none`() {
        val run = TagRun(listOf("a", "b", "c"), index = 1, trickId = "ollie")
        val step = TagRuns.afterReturn(run, stillToSort = setOf("c"), trickOfCurrent = null)

        assertEquals("ollie", (step as TagStep.Open).trickId)
    }

    @Test
    fun `the last take of a run is the end of it`() {
        val run = TagRun(listOf("a", "b"), index = 1, trickId = "ollie")
        assertEquals(TagStep.Done, TagRuns.afterReturn(run, stillToSort = emptySet(), trickOfCurrent = "ollie"))
        assertEquals(TagStep.Done, TagRuns.start(emptyList()))
    }
}
