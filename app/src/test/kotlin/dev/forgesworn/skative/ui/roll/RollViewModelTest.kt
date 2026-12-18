package dev.forgesworn.skative.ui.roll

import android.view.Surface
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollSession
import dev.forgesworn.skative.media.roll.RollZoom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two things the roll screen decides for itself (decisions-v0.2 §16): what
 * order a restart happens in, and whose scope a Keep finishes on. Neither
 * needs a camera, which is the whole reason [RollSession] is an interface.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RollViewModelTest {

    @Test fun `low storage does not promise a successful keep or expose a private path`() {
        val failed = IllegalStateException("write failed", java.io.IOException("/private/file.mp4: ENOSPC"))
        val message = failed.keepFailureMessage(quick = true)
        assertTrue(message.contains("To sort"))
        assertFalse(message.contains("private"))
        assertFalse(failed.keepFailureMessage(quick = false).contains("To sort"))
        assertEquals("Camera stopped", java.io.IOException("Camera stopped").keepFailureMessage(true))
    }

    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun useTestMain() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun releaseMain() {
        Dispatchers.resetMain()
    }

    // --- fakes --------------------------------------------------------------

    /** A camera that records what it was asked to do, and never opens one. */
    private class FakeRoll(
        private val keepGate: CompletableDeferred<Unit>? = null,
        /** When set, the next `start()` waits on it -- a camera still opening. */
        var startGate: CompletableDeferred<Unit>? = null,
        /** The recorder still reports rolling until camera teardown completes. */
        var stopGate: CompletableDeferred<Unit>? = null,
        /** Every take comes back as this row, as the scrapbook does for byte-identical footage. */
        private val sameRow: String? = null,
    ) : RollSession {

        val calls = mutableListOf<String>()
        val recorded = mutableListOf<SourceVideo>()
        var lastWindowSeconds: Int? = null
            private set

        override var isRolling: Boolean = false
            private set

        override var quality: RollQuality = RollQuality.P1080
            private set

        override val recordingAudio: Boolean get() = false

        /** A fake always has somewhere to draw. */
        override val hasPreview: Boolean get() = true

        /** Set by a test to play the camera going away mid-roll. */
        override var cameraLost: String? = null

        override fun attachPreview(preview: Surface?) = Unit

        /** The rotation each `start()` opened with, in call order (§43). */
        val startRotations = mutableListOf<Int>()

        /** Every `setSurfaceRotation` call, in order (§43). */
        val setSurfaceRotationCalls = mutableListOf<Int>()

        /** The rotation the recorder would write the next Keep's hint from. */
        var hintRotation: Int = 0
            private set

        /** [hintRotation] at each `hold()`: what each take's file would carry. */
        val heldRotations = mutableListOf<Int>()

        override suspend fun start(
            quality: RollQuality,
            windowSeconds: Int,
            withAudio: Boolean,
            surfaceRotation: Int,
        ) {
            check(!isRolling) { "already rolling" }
            startGate?.let { gate ->
                startGate = null
                gate.await()
            }
            this.quality = quality
            hintRotation = surfaceRotation
            isRolling = true
            // A session that has just been configured is at 1x: the framing
            // only survives a restart because someone puts it back (§25j).
            zoomRatio = RollZoom.NO_ZOOM
            startRotations += surfaceRotation
            calls += "start:${quality.name}"
        }

        override suspend fun stop() {
            stopGate?.await()
            isRolling = false
            calls += "stop"
        }

        override fun setWindow(windowSeconds: Int) {
            lastWindowSeconds = windowSeconds
        }

        override fun setSurfaceRotation(surfaceRotation: Int) {
            setSurfaceRotationCalls += surfaceRotation
            hintRotation = surfaceRotation
        }

        /** A fake camera that reaches 4x, so a clamp has something to clamp to. */
        var zoomRatio: Float = RollZoom.NO_ZOOM
            private set

        override fun setZoom(ratio: Float): Float {
            zoomRatio = RollZoom.clamp(ratio, RollZoom.NO_ZOOM, MAX_ZOOM)
            return zoomRatio
        }

        companion object {
            const val MAX_ZOOM = 4f
        }

        /** What each Keep was filed under: §38's roll id, or null for an ordinary Keep. */
        val quickKeepRolls = mutableListOf<String?>()

        /** When each take was captured, which a queued Keep must not move (§38a). */
        val heldAt = mutableListOf<Long>()

        override fun hold(windowSeconds: Int): dev.forgesworn.skative.media.roll.HeldTake {
            calls += "hold:$windowSeconds"
            heldRotations += hintRotation
            return dev.forgesworn.skative.media.roll.HeldTake { keptAtMillis, quickKeepRoll ->
                heldAt += keptAtMillis
                keep(windowSeconds, keptAtMillis, quickKeepRoll)
            }
        }

        override suspend fun keep(windowSeconds: Int, keptAtMillis: Long, quickKeepRoll: String?): SourceVideo {
            calls += "keep:$windowSeconds"
            keepGate?.await()
            quickKeepRolls += quickKeepRoll
            val source = SourceVideo(
                id = sameRow ?: "roll-${recorded.size + 1}",
                sha256 = "sha",
                durationMs = windowSeconds * 1_000L,
                width = 1920,
                height = 1080,
                origin = SourceOrigin.ROLL,
            )
            recorded += source
            return source
        }
    }

    private class FakeSettings(
        override val windowSeconds: Flow<Int> = MutableStateFlow(20),
        override val quality: Flow<RollQuality> = MutableStateFlow(RollQuality.P1080),
        override val customWindowSeconds: Flow<Int?> = MutableStateFlow(null),
    ) : RollSettings {
        var written: RollQuality? = null
            private set
        var writtenWindow: Int? = null
            private set
        var writtenCustomWindow: Int? = null
            private set

        override suspend fun setWindowSeconds(seconds: Int) {
            writtenWindow = seconds
        }

        override suspend fun setQuality(quality: RollQuality) {
            written = quality
        }

        override suspend fun setCustomWindowSeconds(seconds: Int) {
            writtenCustomWindow = seconds
        }
    }

    private fun viewModel(
        roll: RollSession,
        settings: RollSettings = FakeSettings(),
        keepScope: CoroutineScope = CoroutineScope(dispatcher),
    ) = RollViewModel(
        roll = roll,
        settings = settings,
        keepScope = keepScope,
        cameraScope = CoroutineScope(dispatcher),
        elapsedRealtimeMs = { elapsed },
        nowMillis = { clock },
        rollId = "roll-a",
    )

    /** The wall clock a Keep reads when it is tapped. */
    private var clock = 1_000L

    /** The monotonic clock the tap gate reads (§38a). */
    private var elapsed = 0L

    // --- a change of resolution ---------------------------------------------

    /**
     * The ticker the view model runs while rolling is a `while (true)` with a
     * `delay` in it, so `advanceUntilIdle` would advance virtual time forever
     * and never come back. Everything here is unconfined and therefore already
     * done by the time the call returns; [runCurrent] is only the belt to the
     * braces, and the one test that needs the clock moved says how far.
     */
    @Test
    fun `a change of resolution stops the camera before it starts it again`() = runTest(dispatcher) {
        // The stop used to be posted and the start posted behind it, so the
        // start's "already rolling" guard fired on a camera the stop had not
        // closed yet: a dead session and a black preview, from tapping 720p.
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.onQualityChosen(RollQuality.P720, withAudio = false)
        runCurrent()

        assertEquals(listOf("start:P1080", "stop", "start:P720"), roll.calls)
        assertTrue(roll.isRolling)
        assertTrue(screen.state.value.rolling)
        assertEquals(RollQuality.P720, screen.state.value.quality)
        screen.onCleared()
    }

    @Test
    fun `a camera lost mid-roll stops the roll and says so`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertTrue(screen.state.value.rolling)

        roll.cameraLost = "The camera was taken by another app."
        advanceTimeBy(RollViewModel.TICK_MS + 1)
        runCurrent()

        assertFalse(screen.state.value.rolling)
        assertEquals("The camera was taken by another app.", screen.state.value.error)
        assertEquals(listOf("start:P1080", "stop"), roll.calls)
        screen.onCleared()
    }

    @Test
    fun `the same resolution twice is not a restart`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.onQualityChosen(RollQuality.P1080, withAudio = false)
        runCurrent()

        assertEquals(listOf("start:P1080"), roll.calls)
        screen.onCleared()
    }

    @Test
    fun `the chip restarts a camera that is not running what the chip says`() = runTest(dispatcher) {
        // The stored preference can land after the surface does, so the picker
        // and the encoder disagree; comparing the tap against the picker alone
        // made the tap that would have fixed it a no-op.
        val quality = MutableSharedFlow<RollQuality>(replay = 1)
        quality.emit(RollQuality.P1080)
        val roll = FakeRoll()
        val screen = viewModel(roll, FakeSettings(quality = quality))
        screen.resumeRolling(withAudio = false)
        runCurrent()

        quality.emit(RollQuality.P720)
        runCurrent()
        assertEquals(RollQuality.P720, screen.state.value.quality)
        assertEquals(RollQuality.P1080, roll.quality)

        screen.onQualityChosen(RollQuality.P720, withAudio = false)
        runCurrent()

        assertEquals(listOf("start:P1080", "stop", "start:P720"), roll.calls)
        screen.onCleared()
    }

    // --- the stored preference ----------------------------------------------

    @Test
    fun `the camera waits for the stored resolution rather than opening at the default`() = runTest(dispatcher) {
        val quality = MutableSharedFlow<RollQuality>(replay = 1)
        val roll = FakeRoll()
        val screen = viewModel(roll, FakeSettings(quality = quality))

        screen.resumeRolling(withAudio = false)
        runCurrent()

        assertEquals(emptyList(), roll.calls)

        quality.emit(RollQuality.P720)
        runCurrent()

        assertEquals(listOf("start:P720"), roll.calls)
        screen.onCleared()
    }

    @Test
    fun `a preference that never arrives is a late camera, not no camera`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll, FakeSettings(quality = MutableSharedFlow()))

        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertEquals(emptyList(), roll.calls)

        // Past the wait the start gives DataStore, and no further.
        advanceTimeBy(RollViewModel.SETTINGS_WAIT_MS + 1)
        runCurrent()

        assertEquals(listOf("start:P1080"), roll.calls)
        screen.onCleared()
    }

    // --- a Keep that outlives the screen -------------------------------------

    @Test
    fun `a keep that finishes after the screen is gone still records the roll`() = runTest(dispatcher) {
        // On the screen's own scope the gallery file was written and the source
        // row never was, so the roll was unusable by the flow it exists to feed.
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = gate)
        val keepScope = CoroutineScope(dispatcher)
        val screen = viewModel(roll, keepScope = keepScope)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keep()
        assertTrue(screen.state.value.keeping)

        // The rider walked away mid-mux.
        screen.viewModelScope.cancel()
        screen.onCleared()
        runCurrent()
        assertEquals(emptyList(), roll.recorded)

        gate.complete(Unit)
        runCurrent()

        assertEquals(1, roll.recorded.size)
        assertEquals("roll-1", screen.state.value.kept?.sourceVideoId)
        assertEquals(false, screen.state.value.keeping)
    }

    @Test
    fun `a second keep and tag while the first is on its way is not a second trip to trim`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = gate)
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keep()
        screen.keep()
        runCurrent()

        assertEquals(listOf("start:P1080", "hold:20", "keep:20"), roll.calls)
        assertNull(screen.state.value.error)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, roll.recorded.size)
        assertEquals(false, screen.state.value.tagPending)
        screen.onCleared()
    }

    // --- Keep & roll on (§38a) ----------------------------------------------

    @Test
    fun `a foreground return during teardown restarts once and preserves a pending keep`() = runTest(dispatcher) {
        val stop = CompletableDeferred<Unit>()
        val save = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = save, stopGate = stop)
        val screen = viewModel(roll)
        try {
            screen.resumeRolling(withAudio = false)
            screen.keepAndRollOn()
            screen.onSurfaceLost()
            screen.stopRolling(byRider = false)
            screen.resumeRolling(withAudio = false)
            runCurrent()
            assertTrue(roll.isRolling)
            assertTrue(screen.state.value.starting)
            assertEquals(1, screen.state.value.quickPending)
            assertEquals(0, screen.state.value.quickKept)

            stop.complete(Unit)
            save.complete(Unit)
            runCurrent()
            assertTrue(roll.isRolling && screen.state.value.rolling)
            assertEquals(2, roll.startRotations.size)
            assertEquals(1, screen.state.value.quickKept)
            assertEquals(1, screen.state.value.pendingBuzzes)
            assertEquals(0, screen.state.value.quickPending)
        } finally {
            stop.complete(Unit)
            save.complete(Unit)
            screen.onCleared()
        }
    }

    @Test
    fun `a rider stop cancels a foreground restart waiting for teardown`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(stopGate = gate)
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        screen.stopRolling(byRider = false)
        screen.resumeRolling(withAudio = false)
        screen.stopRolling()
        gate.complete(Unit)
        runCurrent()
        assertFalse(roll.isRolling)
        assertFalse(screen.state.value.starting)
        assertTrue(screen.state.value.stopped)
        assertEquals(1, roll.startRotations.size)
        screen.onCleared()
    }

    @Test
    fun `a keep and roll on is filed under this roll and leaves the camera rolling`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keepAndRollOn()
        runCurrent()

        assertEquals(listOf<String?>("roll-a"), roll.quickKeepRolls)
        assertTrue(roll.isRolling)
        assertTrue(screen.state.value.rolling)
        assertEquals(1, screen.state.value.quickKept)
        assertEquals(0, screen.state.value.quickPending)
        // Not a trip to trim: nothing for the screen to navigate on.
        assertNull(screen.state.value.kept)
        assertEquals(listOf("start:P1080", "hold:20", "keep:20"), roll.calls)
        screen.onCleared()
    }

    @Test
    fun `a second tap while the first is writing is queued, and keeps the moment it was tapped`() =
        runTest(dispatcher) {
            val gate = CompletableDeferred<Unit>()
            val roll = FakeRoll(keepGate = gate)
            val screen = viewModel(roll)
            try {
                screen.resumeRolling(withAudio = false)
                runCurrent()

                clock = 5_000L
                screen.keepAndRollOn()
                clock = 7_000L
                elapsed += 2_000L
                screen.keepAndRollOn()
                runCurrent()

                // Both taken at the tap; only the first is being written.
                assertEquals(listOf("start:P1080", "hold:20", "keep:20", "hold:20"), roll.calls)
                assertEquals(2, screen.state.value.quickPending)
                assertNull(screen.state.value.error)

                clock = 30_000L
                gate.complete(Unit)
                runCurrent()

                assertEquals(2, roll.recorded.size)
                assertEquals(listOf(5_000L, 7_000L), roll.heldAt)
                assertEquals(2, screen.state.value.quickKept)
                assertEquals(0, screen.state.value.quickPending)
                // One buzz each, announced once.
                assertEquals(2, screen.state.value.pendingBuzzes)
                screen.onBuzzed()
                screen.onBuzzed()
                screen.onBuzzed()
                assertEquals(0, screen.state.value.pendingBuzzes)
            } finally {
                screen.onCleared()
            }
        }

    @Test
    fun `a second tap within the bounce gap is the same tap`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keepAndRollOn()
        elapsed += QuickKeepGate.MIN_GAP_MS - 1
        screen.keepAndRollOn()
        runCurrent()
        assertEquals(1, roll.recorded.size)

        elapsed += 1
        screen.keepAndRollOn()
        runCurrent()
        assertEquals(2, roll.recorded.size)
        assertEquals(2, screen.state.value.quickKept)
        screen.onCleared()
    }

    @Test
    fun `a tap past the queue's cap is refused, and the screen is told`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = gate)
        val screen = viewModel(roll)
        try {
            screen.resumeRolling(withAudio = false)
            runCurrent()

            repeat(QuickKeepGate.MAX_PENDING + 1) {
                elapsed += 1_000L
                screen.keepAndRollOn()
            }
            runCurrent()

            assertEquals(QuickKeepGate.MAX_PENDING, screen.state.value.quickPending)
            assertTrue(screen.state.value.queueFull)
            screen.onQueueFullShown()
            assertEquals(false, screen.state.value.queueFull)

            gate.complete(Unit)
            runCurrent()
            assertEquals(QuickKeepGate.MAX_PENDING, roll.recorded.size)
        } finally {
            screen.onCleared()
        }
    }

    @Test
    fun `two takes that land on one row count once, as to sort will show them`() = runTest(dispatcher) {
        val roll = FakeRoll(sameRow = "roll-same")
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keepAndRollOn()
        elapsed += 1_000L
        screen.keepAndRollOn()
        runCurrent()

        assertEquals(1, screen.state.value.quickKept)
        assertEquals(1, screen.state.value.pendingBuzzes)
        assertEquals(0, screen.state.value.quickPending)
        screen.onCleared()
    }

    @Test
    fun `the tap gate`() {
        assertEquals(QuickKeepGate.Verdict.ACCEPT, QuickKeepGate.verdict(0L, null, 0))
        assertEquals(QuickKeepGate.Verdict.TOO_SOON, QuickKeepGate.verdict(699L, 0L, 0))
        assertEquals(QuickKeepGate.Verdict.ACCEPT, QuickKeepGate.verdict(700L, 0L, 2))
        assertEquals(QuickKeepGate.Verdict.QUEUE_FULL, QuickKeepGate.verdict(700L, 0L, 3))
    }

    @Test
    fun `a keep and tag and a keep and roll on are told apart`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.keepAndRollOn()
        screen.keep()
        runCurrent()

        assertEquals(listOf("roll-a", null), roll.quickKeepRolls)
        assertEquals("roll-2", screen.state.value.kept?.sourceVideoId)
        assertEquals(1, screen.state.value.quickKept)
        screen.onCleared()
    }

    @Test
    fun `stop on a roll with quick keeps opens to sort on this roll`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        screen.keepAndRollOn()
        runCurrent()

        screen.stopRolling()
        runCurrent()

        assertEquals("roll-a", screen.state.value.openToSort)
        screen.onToSortShown()
        assertNull(screen.state.value.openToSort)
        screen.onCleared()
    }

    @Test
    fun `stop with a quick keep still writing opens to sort too`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = gate)
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        screen.keepAndRollOn()
        runCurrent()

        screen.stopRolling()
        runCurrent()

        assertEquals("roll-a", screen.state.value.openToSort)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, roll.recorded.size)
        screen.onCleared()
    }

    @Test
    fun `stop with nothing quick kept, or the lifecycle's stop, does not open to sort`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        screen.keep()
        runCurrent()
        screen.stopRolling()
        runCurrent()
        assertNull(screen.state.value.openToSort)

        screen.rollAgain(withAudio = false)
        runCurrent()
        screen.keepAndRollOn()
        runCurrent()
        screen.stopRolling(byRider = false)
        runCurrent()
        assertNull(screen.state.value.openToSort)
        screen.onCleared()
    }

    @Test
    fun `nothing is kept when nothing is rolling`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)

        screen.keep()
        runCurrent()

        assertEquals(emptyList(), roll.calls)
        assertNull(screen.state.value.kept)
        screen.onCleared()
    }

    // --- the custom window (§25k) --------------------------------------------

    @Test
    fun `a custom window applies to the live ring and is remembered as both the window and the custom value`() =
        runTest(dispatcher) {
            val roll = FakeRoll()
            val settings = FakeSettings()
            val screen = viewModel(roll, settings)
            runCurrent()

            screen.onCustomWindowChosen(25)
            runCurrent()

            assertEquals(25, roll.lastWindowSeconds)
            assertEquals(25, screen.state.value.windowSeconds)
            assertEquals(25, screen.state.value.customWindowSeconds)
            assertEquals(25, settings.writtenWindow)
            assertEquals(25, settings.writtenCustomWindow)
            screen.onCleared()
        }

    @Test
    fun `a custom window outside 5 to 120 is clamped, not rejected`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val settings = FakeSettings()
        val screen = viewModel(roll, settings)
        runCurrent()

        screen.onCustomWindowChosen(500)
        runCurrent()
        assertEquals(120, screen.state.value.windowSeconds)
        assertEquals(120, settings.writtenCustomWindow)

        screen.onCustomWindowChosen(1)
        runCurrent()
        assertEquals(5, screen.state.value.windowSeconds)
        assertEquals(5, settings.writtenCustomWindow)
        screen.onCleared()
    }

    // --- zoom (§25j) --------------------------------------------------------

    @Test
    fun `a pinch multiplies the ratio and the two controls share one value`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        runCurrent()

        screen.onZoomBy(2f)
        assertEquals(2f, screen.state.value.zoomRatio)
        // A pinch reports the scale since its last frame, so the ratios compound.
        screen.onZoomBy(1.5f)
        assertEquals(3f, screen.state.value.zoomRatio)
        assertEquals(3f, roll.zoomRatio, "the camera and the label must not disagree")

        // The minus button works off whatever the pinch left behind.
        screen.onZoomStep(-1)
        assertEquals(3f - RollZoom.STEP, screen.state.value.zoomRatio)
        screen.onCleared()
    }

    @Test
    fun `the label follows what the camera could do, not what it was asked for`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        runCurrent()

        screen.onZoomBy(100f)
        assertEquals(FakeRoll.MAX_ZOOM, screen.state.value.zoomRatio)
        assertTrue(screen.state.value.zoomed)

        // And never below 1x: §25j is digital zoom, not the ultra-wide lens.
        screen.onZoomBy(0.001f)
        assertEquals(RollZoom.NO_ZOOM, screen.state.value.zoomRatio)
        assertTrue(!screen.state.value.zoomed, "1x is not worth a label")
        screen.onCleared()
    }

    @Test
    fun `the zoom is re-applied to the camera the restart opens`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        runCurrent()
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.onZoomStep(1)
        assertEquals(1f + RollZoom.STEP, screen.state.value.zoomRatio)

        // A resolution change is a stop and a start; the framing must survive it.
        screen.onQualityChosen(RollQuality.P720, withAudio = false)
        runCurrent()

        assertEquals(1f + RollZoom.STEP, roll.zoomRatio, "the new session opened at 1x")
        assertEquals(1f + RollZoom.STEP, screen.state.value.zoomRatio)
        screen.onCleared()
    }

    @Test
    fun `the last custom value survives a tap back to a preset`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        runCurrent()

        screen.onCustomWindowChosen(25)
        runCurrent()
        assertEquals(25, screen.state.value.customWindowSeconds)

        screen.onWindowChosen(15)
        runCurrent()

        assertEquals(15, screen.state.value.windowSeconds)
        assertEquals(25, screen.state.value.customWindowSeconds, "the preset tap must not clear the remembered custom value")
        screen.onCleared()
    }

    // --- the phone turns mid-roll (§43) --------------------------------------

    @Test
    fun `a turn before rolling starts reaches the recorder, and the next start opens with it`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        runCurrent()

        screen.onRotationChanged(1)
        runCurrent()
        assertEquals(listOf(1), roll.setSurfaceRotationCalls)

        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertEquals(listOf(1), roll.startRotations)
        assertEquals(false, screen.state.value.showResetOrientation, "just opened at the current rotation")
        screen.onCleared()
    }

    @Test
    fun `a keep after a turn mid-roll carries the new hint, and the reset is offered`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertEquals(listOf(0), roll.startRotations)
        screen.keepAndRollOn()
        runCurrent()

        screen.onRotationChanged(1)
        runCurrent()
        elapsed += 10_000L
        screen.keepAndRollOn()
        runCurrent()

        // §43: the hint follows the phone, so a take filmed after the turn
        // plays the right way up; the one before it keeps its own.
        assertEquals(listOf(0, 1), roll.heldRotations)
        assertEquals(true, roll.isRolling, "a turn is not a restart")
        assertEquals(listOf("start:P1080"), roll.calls.filter { it.startsWith("start") || it == "stop" })
        assertEquals(true, screen.state.value.showResetOrientation)
        screen.onCleared()
    }

    @Test
    fun `a half turn mid-roll still offers the reset`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.onRotationChanged(1)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.onRotationChanged(3)
        assertEquals(true, screen.state.value.showResetOrientation)
        assertEquals(3, roll.hintRotation)
        screen.onCleared()
    }

    @Test
    fun `a turn while the camera is opening reaches the recorder once it is running`() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(startGate = gate)
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertEquals(true, screen.state.value.starting)

        screen.onRotationChanged(1)
        runCurrent()
        assertEquals(listOf(1), roll.setSurfaceRotationCalls, "straight to the recorder, even while it opens")

        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(0), roll.startRotations)
        assertEquals(1, roll.hintRotation, "squared up once the session is running")
        assertEquals(true, screen.state.value.showResetOrientation)
        screen.onCleared()
    }

    @Test
    fun `a stop while a reset is still opening the camera is not undone by it`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        screen.onRotationChanged(1)

        val gate = CompletableDeferred<Unit>()
        roll.startGate = gate
        screen.resetOrientation(withAudio = false)
        runCurrent()
        // The app leaves the foreground while the new session is opening.
        screen.onSurfaceLost()
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(false, roll.isRolling, "the camera the late start opened is closed again")
        assertEquals(false, screen.state.value.rolling)
        assertEquals(false, screen.state.value.starting)

        // And coming back picks the roll up as usual.
        screen.resumeRolling(withAudio = false)
        runCurrent()
        assertEquals(true, roll.isRolling)
        assertEquals(true, screen.state.value.rolling)
        screen.onCleared()
    }

    @Test
    fun `a stop while a resolution change is still opening the camera is not undone by it`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        roll.startGate = gate
        screen.onQualityChosen(RollQuality.P720, withAudio = false)
        runCurrent()
        screen.stopRolling()
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(false, roll.isRolling)
        assertEquals(false, screen.state.value.rolling)
        assertEquals(true, screen.state.value.stopped)
        screen.onCleared()
    }

    @Test
    fun `the button stays while the ring holds footage from before a turn, and goes once it has aged out`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        elapsed += 5_000L
        screen.onRotationChanged(1)
        assertEquals(true, screen.state.value.showResetOrientation)

        // Back again, but the sideways seconds are still in the ring.
        elapsed += 1_000L
        screen.onRotationChanged(0)
        assertEquals(true, screen.state.value.showResetOrientation)

        // A whole window after the last turn, nothing in the ring was filmed
        // the other way up: every Keep plays upright, so nothing to reset.
        val window = screen.state.value.windowSeconds * 1_000L
        elapsed += window - 1_000L
        advanceTimeBy(RollViewModel.TICK_MS + 1)
        assertEquals(true, screen.state.value.showResetOrientation, "one second of it left")
        elapsed += 1_000L
        advanceTimeBy(RollViewModel.TICK_MS + 1)
        assertEquals(false, screen.state.value.showResetOrientation)
        screen.onCleared()
    }

    @Test
    fun `reset to this way up is a stop and a start at the phone's current rotation`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        screen.onRotationChanged(2)
        runCurrent()
        assertEquals(true, screen.state.value.showResetOrientation)

        screen.resetOrientation(withAudio = false)
        runCurrent()

        assertEquals(listOf("start:P1080", "stop", "start:P1080"), roll.calls)
        assertEquals(listOf(0, 2), roll.startRotations)
        assertEquals(true, roll.isRolling)
        assertEquals(true, screen.state.value.rolling)
        assertEquals(false, screen.state.value.showResetOrientation, "the fresh session opened at the new rotation")
        screen.onCleared()
    }

    @Test
    fun `reset to this way up drops what was buffered, not what was already kept`() = runTest(dispatcher) {
        // §43: the stop that clears the ring is the same one onQualityChosen
        // already relies on to empty it -- this only asserts the take taken
        // before the reset still landed, i.e. a Keep in flight is untouched
        // by a reset that follows it.
        val gate = CompletableDeferred<Unit>()
        val roll = FakeRoll(keepGate = gate)
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()
        screen.keep()
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, roll.recorded.size)

        screen.onRotationChanged(1)
        runCurrent()
        screen.resetOrientation(withAudio = false)
        runCurrent()

        assertEquals(1, roll.recorded.size, "the take already kept is untouched by the reset")
        assertEquals(true, roll.isRolling)
        screen.onCleared()
    }

    @Test
    fun `reset to this way up does nothing while the button is not offered`() = runTest(dispatcher) {
        val roll = FakeRoll()
        val screen = viewModel(roll)
        screen.resumeRolling(withAudio = false)
        runCurrent()

        // Not turned yet.
        screen.resetOrientation(withAudio = false)
        runCurrent()
        assertEquals(listOf("start:P1080"), roll.calls)

        screen.stopRolling()
        runCurrent()
        // Turned, but nothing is rolling to reset.
        screen.onRotationChanged(1)
        screen.resetOrientation(withAudio = false)
        runCurrent()
        assertEquals(listOf("start:P1080", "stop"), roll.calls)
        screen.onCleared()
    }
}
