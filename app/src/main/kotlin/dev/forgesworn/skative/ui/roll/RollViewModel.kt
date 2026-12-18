package dev.forgesworn.skative.ui.roll

import android.app.Application
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.RollPreferences
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.roll.DeviceRollSession
import dev.forgesworn.skative.media.roll.RollOrientation
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollRecorder
import dev.forgesworn.skative.media.roll.RollRing
import dev.forgesworn.skative.media.roll.RollSession
import dev.forgesworn.skative.media.roll.RollZoom
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Keep: the take that has just been written, and when.
 *
 * Since §25m the screen does not offer to tag it -- it goes -- so the take's
 * length is not part of this any more; [at] is what tells the screen that a
 * *new* Keep has landed rather than the same one recomposing.
 */
data class KeptRoll(val sourceVideoId: String, val at: Long)

/**
 * The window and the resolution the roll opens with, remembered between
 * sessions (§16). An interface only so the view model can be exercised
 * without DataStore; [RollPreferences] is the one that matters.
 */
interface RollSettings {
    val windowSeconds: Flow<Int>
    val quality: Flow<RollQuality>
    /** The rider's last custom Keep length (§25k), or `null` if never set. */
    val customWindowSeconds: Flow<Int?>
    suspend fun setWindowSeconds(seconds: Int)
    suspend fun setQuality(quality: RollQuality)
    suspend fun setCustomWindowSeconds(seconds: Int)
}

/** [RollPreferences] seen as [RollSettings]. */
fun RollPreferences.asRollSettings(): RollSettings = object : RollSettings {
    override val windowSeconds: Flow<Int> get() = this@asRollSettings.windowSeconds
    override val quality: Flow<RollQuality> get() = this@asRollSettings.quality
    override val customWindowSeconds: Flow<Int?> get() = this@asRollSettings.customWindowSeconds
    override suspend fun setWindowSeconds(seconds: Int) = this@asRollSettings.setWindowSeconds(seconds)
    override suspend fun setQuality(quality: RollQuality) = this@asRollSettings.setQuality(quality)
    override suspend fun setCustomWindowSeconds(seconds: Int) =
        this@asRollSettings.setCustomWindowSeconds(seconds)
}

data class RollUiState(
    val windowSeconds: Int = RollPreferences.DEFAULT_WINDOW_SECONDS,
    val quality: RollQuality = RollQuality.P1080,
    val rolling: Boolean = false,
    val starting: Boolean = false,
    /** The rider tapped Stop; the surface coming back must not start it again. */
    val stopped: Boolean = false,
    val elapsedMs: Long = 0L,
    val withAudio: Boolean = false,
    /** A **Keep & tag** is being written; the screen leaves for trim when it lands. */
    val tagPending: Boolean = false,
    /** **Keep & roll on** taps still being written, in the queue or at its head (§38a). */
    val quickPending: Int = 0,
    /** How many **Keep & roll on** takes this roll has written: §38a's "3 kept". */
    val quickKept: Int = 0,
    /**
     * Quick keeps that have landed and not been buzzed for yet (§38a). Held
     * here rather than read off [quickKept], so a screen coming back from
     * trim does not buzz again for takes it already announced.
     */
    val pendingBuzzes: Int = 0,
    /** A Keep & roll on was refused because [QuickKeepGate.MAX_PENDING] are already waiting. */
    val queueFull: Boolean = false,
    val kept: KeptRoll? = null,
    /**
     * Stop, on a roll with quick keeps in it: the screen opens To sort on
     * this roll (§38b). The roll's id, set once and cleared when shown.
     */
    val openToSort: String? = null,
    val error: String? = null,
    /** The rider's last custom Keep length (§25k), shown on the Custom chip. */
    val customWindowSeconds: Int? = null,
    /** How far the camera is zoomed in (§25j); 1x is not zoomed. */
    val zoomRatio: Float = RollZoom.NO_ZOOM,
    /** The live `Display.getRotation()` (§43), updated on every turn. */
    val currentRotation: Int = 0,
    /**
     * The rotation this roll's session opened with, or `null` while nothing
     * is rolling (§43). The hint a Keep writes follows the phone, but the
     * ring may still hold seconds filmed the other way up from before a turn,
     * and one file cannot carry two hints: this is what tells the screen to
     * offer a fresh start.
     */
    val sessionRotation: Int? = null,
    /**
     * When, on the [elapsedMs] clock, the phone last turned mid-roll, or
     * `null` if it has not (§43). Once a whole window has passed since, the
     * ring holds nothing filmed the other way up and the reset has nothing
     * left to put right.
     */
    val lastTurnElapsedMs: Long? = null,
) {
    /** The factor is only worth screen space while it is saying something. */
    val zoomed: Boolean get() = zoomRatio > RollZoom.NO_ZOOM

    /**
     * "Reset to this way up" (§43): offered only while the ring still holds
     * seconds filmed the other way up -- a turn within the last window -- so
     * a Keep would span it. Past that, every Keep already plays the right way
     * up and the button would only be clutter over the picture. A reset opens
     * a fresh session, which clears it.
     */
    val showResetOrientation: Boolean
        get() = rolling && lastTurnElapsedMs != null && elapsedMs - lastTurnElapsedMs < windowSeconds * 1_000L

    /** Any take at all still being written. */
    val keeping: Boolean get() = tagPending || quickPending > 0

    /** Battery and heat, after twenty minutes of continuous rolling (§16). */
    val heatWarning: Boolean get() = rolling && elapsedMs >= HEAT_WARNING_MS

    /**
     * How many seconds a Keep would really produce.
     *
     * §16 offers a 60-second window, and at 1080p the ring is capped long
     * before it: memory, not the chip, has the last word. The button says this
     * number rather than the one the rider tapped, because a button that
     * promises 60 and hands back 34 is the app lying about what it did.
     */
    val effectiveWindowSeconds: Int
        get() = RollRing.effectiveWindowSeconds(
            windowSeconds = windowSeconds,
            videoBitrate = quality.videoBitrate,
            audioBitrate = if (withAudio) RollRecorder.AUDIO_BITRATE else 0,
        )

    /** Whether the window the rider picked is wider than this phone can hold. */
    val windowCapped: Boolean get() = effectiveWindowSeconds < windowSeconds

    companion object {
        const val HEAT_WARNING_MS = 20L * 60L * 1_000L
    }
}

/**
 * The roll recorder's screen state (decisions-v0.2 §16).
 *
 * The camera lives here rather than in the composable because a configuration
 * change must not drop it, and because a Keep has to outlive the tap that
 * started it: the file is still being written after the screen that started
 * it is gone. Since §25m a Keep hands off to trim rather than staying on this
 * screen, so the roll itself ends there -- the preview surface is lost with
 * it, and the ring only starts filling again once the rider comes back and
 * opens a new roll.
 *
 * §38's **Keep & roll on** is the other kind of Keep: the take is written
 * the same way and the screen simply stays, so the ring never stops filling.
 */
class RollViewModel(
    private val roll: RollSession,
    private val settings: RollSettings,
    /**
     * Where a Keep runs.
     *
     * Not [viewModelScope] and not [cameraScope]: a rider taps Keep and walks
     * away, and the mux, the gallery write and the scrapbook row all happen
     * after that. On the screen's scope the file appeared in the gallery and
     * the source row never did, so the roll was unusable by the very flow it
     * exists to feed.
     */
    private val keepScope: CoroutineScope,
    /**
     * Where opening and closing the camera happen.
     *
     * Not [viewModelScope]: that runs on the main thread and is cancelled the
     * moment the screen goes, and both halves of this are wrong there --
     * opening a camera and two encoders is a few hundred milliseconds of
     * blocking work, and a teardown that is cancelled leaves the camera open
     * for whatever opens next.
     */
    private val cameraScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /**
     * `elapsedRealtime`, not the wall clock: a roll's length must not jump
     * when the network corrects the phone's clock. Injectable in the same way
     * [dev.forgesworn.skative.data.TrainSaver]'s is, so the sequencing above
     * can be exercised without a device.
     */
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    /** When a Keep was tapped, as the take's row will record it. */
    private val nowMillis: () -> Long = System::currentTimeMillis,
    /**
     * This visit to the roll camera (§38b's "this roll"): what the quick
     * keeps made here are filed under, and what Stop opens To sort on. A
     * Keep & tag's round trip through trim comes back to the same view model
     * and so the same roll; leaving the screen for good starts a new one.
     */
    val rollId: String = UUID.randomUUID().toString(),
) : ViewModel() {

    private val _state = MutableStateFlow(RollUiState())
    val state: StateFlow<RollUiState> = _state.asStateFlow()

    private var ticker: Job? = null
    private var startedAtMs: Long = 0L

    /** The lock that makes a restart a stop *then* a start rather than a race. */
    private val cameraLock = Mutex()

    // A short interruption can return to the foreground before the previous
    // session has even started closing on the camera dispatcher.
    private var pendingStop: Job? = null

    /**
     * Moved on by every Stop. A start remembers the value it was asked for
     * under and gives up if it has moved by the time it holds the camera, so
     * a Stop is never undone by a start that was already queued (§43).
     */
    private val generation = AtomicInteger(0)

    /**
     * One take written at a time (§38a). A tap takes its seconds out of the
     * ring at once ([RollSession.hold]) and waits here for its turn, so the
     * queue never costs a rider the moment they tapped for; it only stops two
     * muxers and two sha256 passes competing with the encoder that is still
     * rolling.
     */
    private val writeLock = Mutex()

    /** Completed once the stored window and resolution have been read. */
    private val settingsRead = CompletableDeferred<Unit>()

    init {
        viewModelScope.launch {
            combine(settings.windowSeconds, settings.quality, settings.customWindowSeconds) { window, quality, custom ->
                Triple(window, quality, custom)
            }.collect { (window, quality, custom) ->
                _state.update { it.copy(windowSeconds = window, quality = quality, customWindowSeconds = custom) }
                roll.setWindow(window)
                settingsRead.complete(Unit)
            }
        }
    }

    // --- the roll ----------------------------------------------------------

    fun onSurfaceReady(surface: Surface, rotation: Int, withAudio: Boolean) {
        roll.attachPreview(surface)
        // Read off the display as the surface arrives, so the first session
        // opens the way the phone is held even if no turn has been reported
        // yet (§43); later turns come from the screen's display listener.
        onRotationChanged(rotation)
        val snapshot = _state.value
        if (snapshot.rolling || snapshot.starting || snapshot.stopped) return
        startRolling(withAudio)
    }

    fun onSurfaceLost() {
        roll.attachPreview(null)
        stopRolling(byRider = false)
    }

    /**
     * The app came back to the foreground.
     *
     * Not the same as [rollAgain]: a rider who tapped Stop meant it, and
     * coming back from a phone call must not undo that. This only picks up the
     * roll the lifecycle put down.
     */
    fun resumeRolling(withAudio: Boolean) {
        val snapshot = _state.value
        if (snapshot.stopped || snapshot.rolling || snapshot.starting) return
        startRolling(withAudio)
    }

    fun rollAgain(withAudio: Boolean) {
        _state.update { it.copy(stopped = false) }
        if (roll.hasPreview) startRolling(withAudio)
    }

    private fun startRolling(withAudio: Boolean) {
        if (!roll.hasPreview || _state.value.rolling || _state.value.starting) return
        _state.update { it.copy(starting = true, error = null) }
        val wanted = generation.get()
        val closing = pendingStop
        cameraScope.launch {
            closing?.join()
            cameraLock.withLock { startLocked(withAudio, wanted) }
        }
    }

    /**
     * The start itself, with the camera lock already held.
     *
     * Waits for DataStore before it reads the resolution: the surface arrives
     * within a frame of the screen opening and the stored preference does not,
     * so a roll started ahead of it came up at the default while the chip said
     * otherwise -- and then tapping the chip did nothing, because the picker
     * already agreed with itself.
     */
    private suspend fun startLocked(withAudio: Boolean, wanted: Int) {
        // A Stop since this start was asked for: it is the Stop's screen now
        // (§43 review -- a reset or a resolution change whose start was still
        // queued behind the lock when the app left the foreground came back
        // up as "rolling" on a camera the Stop then closed).
        if (wanted != generation.get()) return
        if (roll.isRolling) {
            _state.update { it.copy(starting = false) }
            return
        }
        withTimeoutOrNull(SETTINGS_WAIT_MS) { settingsRead.await() }
        val snapshot = _state.value
        // Whatever the phone is turned to right now opens this session
        // (§43): the rider who opened the screen in portrait and turned it
        // sideways before the camera was ready wants the sideways hint.
        val rotation = snapshot.currentRotation
        runCatching {
            roll.start(
                quality = snapshot.quality,
                windowSeconds = snapshot.windowSeconds,
                withAudio = withAudio,
                surfaceRotation = rotation,
            )
        }.onSuccess {
            if (wanted != generation.get()) {
                // Stopped while the camera was opening: close it again, and
                // leave the screen to the Stop that already spoke for it.
                runCatching { roll.stop() }
                return
            }
            // A turn while the session was opening was held back from the
            // recorder (see [onRotationChanged]); square it up now.
            val now = _state.value.currentRotation
            if (now != rotation) roll.setSurfaceRotation(now)
            startedAtMs = elapsedRealtimeMs()
            // The camera that just opened re-applies the rider's zoom, and may
            // not reach as far as the last one did (§25j). The label follows
            // the clamped value that will be requested, not what was asked.
            val zoom = roll.setZoom(_state.value.zoomRatio)
            _state.update {
                it.copy(
                    starting = false,
                    rolling = true,
                    withAudio = roll.recordingAudio,
                    elapsedMs = 0L,
                    zoomRatio = zoom,
                    sessionRotation = rotation,
                    // Turned while the session was opening: the first seconds
                    // are already the other way up from the last ones.
                    lastTurnElapsedMs = if (RollOrientation.turned(rotation, now)) 0L else null,
                )
            }
            startTicker()
        }.onFailure { failure ->
            Log.e(TAG, "the camera would not roll", failure)
            runCatching { roll.stop() }
            if (wanted != generation.get()) return
            _state.update { it.copy(starting = false, rolling = false, error = failure.readable(), sessionRotation = null, lastTurnElapsedMs = null) }
        }
    }

    /**
     * Stop is the rider's; the lifecycle's version leaves the screen able to
     * start again.
     *
     * The screen is told at once and the camera is closed behind it. Closing
     * a `CameraDevice`, joining the audio thread and releasing two codecs is
     * the better part of a second of blocking work, and doing it inline was a
     * frozen frame every time the app left the foreground.
     */
    fun stopRolling(byRider: Boolean = true) {
        generation.incrementAndGet()
        ticker?.cancel()
        ticker = null
        _state.update {
            it.copy(
                rolling = false,
                starting = false,
                stopped = it.stopped || byRider,
                elapsedMs = 0L,
                // No session is rolling any more, so there is nothing left to
                // offer a reset from (§43).
                sessionRotation = null, lastTurnElapsedMs = null,
                // §38b: the rider's Stop on a roll with quick keeps in it is
                // the end of the session, and To sort is where it goes next.
                // Counted with the ones still writing: they land in To sort
                // on their own, on a scope that outlives this screen.
                openToSort = if (byRider && (it.quickKept > 0 || it.quickPending > 0)) rollId else it.openToSort,
            )
        }
        // Surface loss and lifecycle stop can both arrive. A subsequent
        // resume must wait for both, even if the dispatcher reorders them.
        val previous = pendingStop
        pendingStop = cameraScope.launch {
            previous?.join()
            cameraLock.withLock { runCatching { roll.stop() } }
        }
    }

    fun onToSortShown() = _state.update { it.copy(openToSort = null) }

    fun onBuzzed() = _state.update { it.copy(pendingBuzzes = (it.pendingBuzzes - 1).coerceAtLeast(0)) }

    /**
     * The phone was turned (§16's orientation hint, §43).
     *
     * The activity handles its own configuration changes, so nothing here is
     * recreated when the rider turns the phone sideways to film -- which is
     * exactly when they do it. Only the hint the next Keep writes moves; the
     * seconds already in the ring are untouched, so a take filmed wholly
     * after the turn plays the right way up. One that spans the turn cannot
     * (one file, one hint), which is what "Reset to this way up" is for.
     *
     * Not while a session is being opened: that start was handed a rotation
     * and will set the hint from it, so a turn landing now is squared up by
     * [startLocked] once the session is running rather than racing it.
     */
    fun onRotationChanged(rotation: Int) {
        val snapshot = _state.value
        if (rotation == snapshot.currentRotation) return
        val turnedMidRoll = snapshot.rolling && RollOrientation.turned(snapshot.currentRotation, rotation)
        val turnAt = elapsedRealtimeMs() - startedAtMs
        _state.update {
            if (turnedMidRoll) {
                // Brought up to the turn at once, so the button does not wait
                // for the ticker to catch up with the clock.
                it.copy(currentRotation = rotation, lastTurnElapsedMs = turnAt, elapsedMs = maxOf(it.elapsedMs, turnAt))
            } else {
                it.copy(currentRotation = rotation)
            }
        }
        // Always, even while the session is opening: it is one field write,
        // and holding it back left a gap between the start's own square-up
        // and `starting` clearing where a turn was lost. A turn the opening
        // session overwrites is squared up in [startLocked].
        roll.setSurfaceRotation(rotation)
    }

    /**
     * "Reset to this way up" (§43): the phone has turned since this roll's
     * session opened, so the ring holds footage filmed both ways up, and a
     * Keep that spans the turn would play half of it on its side.
     *
     * A stop and a start, exactly like [onQualityChosen]'s -- which also
     * means whatever was buffered and not yet kept is dropped: that is the
     * trade the button is offering, not a side effect of it. Takes already
     * kept were taken out of the ring at their tap and are written from that
     * copy, so nothing here touches them.
     */
    fun resetOrientation(withAudio: Boolean) {
        if (!_state.value.showResetOrientation) return
        restart(withAudio)
    }

    /**
     * Stop then start as one job under [cameraLock], for a change the running
     * session cannot take (resolution, §43's reset). The screen is told at
     * once; the start carries the generation it was asked for in, so a Stop
     * that lands while it is queued wins ([startLocked]).
     */
    private fun restart(withAudio: Boolean) {
        ticker?.cancel()
        ticker = null
        _state.update {
            it.copy(rolling = false, starting = true, elapsedMs = 0L, error = null, sessionRotation = null, lastTurnElapsedMs = null)
        }
        val wanted = generation.get()
        cameraScope.launch {
            cameraLock.withLock {
                if (wanted != generation.get()) return@withLock
                runCatching { roll.stop() }
                startLocked(withAudio, wanted)
            }
        }
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (true) {
                // The camera went away mid-roll (another app took it, the
                // service died): say so and close what is left, rather than
                // go on showing "rolling" over a ring that stopped filling.
                roll.cameraLost?.let { reason ->
                    stopRolling(byRider = false)
                    _state.update { it.copy(error = reason) }
                    return@launch
                }
                _state.update { it.copy(elapsedMs = elapsedRealtimeMs() - startedAtMs) }
                delay(TICK_MS)
            }
        }
    }

    // --- zoom (§25j) -------------------------------------------------------

    /**
     * A pinch on the preview. [factor] is the gesture's scale since the last
     * frame of it, so the ratios multiply -- which is what makes a pinch feel
     * like one continuous movement rather than a series of jumps.
     */
    fun onZoomBy(factor: Float) = applyZoom(_state.value.zoomRatio * factor)

    /** One tap of the + / - pair: [steps] is +1 or -1. */
    fun onZoomStep(steps: Int) = applyZoom(_state.value.zoomRatio + steps * RollZoom.STEP)

    /**
     * Sent to the camera first and to the screen second, and the screen takes
     * the value that will be requested rather than the one asked for: a label
     * that runs past the phone's reported reach is the app claiming a framing
     * nothing will even ask the camera for.
     */
    private fun applyZoom(target: Float) {
        val applied = roll.setZoom(target)
        _state.update { it.copy(zoomRatio = applied) }
    }

    // --- the settings ------------------------------------------------------

    fun onWindowChosen(seconds: Int) {
        // Applied to the live ring first, remembered second: the rider who
        // moves the chip mid-roll means *this* roll.
        roll.setWindow(seconds)
        _state.update { it.copy(windowSeconds = seconds) }
        viewModelScope.launch { settings.setWindowSeconds(seconds) }
    }

    /**
     * A new value from the Custom chip's entry dialog (§25k), clamped to
     * 5..120 the same way [RollPreferences] validates it. Unlike
     * [onWindowChosen], this also remembers the value itself -- re-tapping
     * the Custom chip afterwards re-applies it without reopening the dialog.
     */
    fun onCustomWindowChosen(seconds: Int) {
        val clamped = seconds.coerceIn(RollPreferences.MIN_WINDOW_SECONDS, RollPreferences.MAX_WINDOW_SECONDS)
        roll.setWindow(clamped)
        _state.update { it.copy(windowSeconds = clamped, customWindowSeconds = clamped) }
        viewModelScope.launch {
            settings.setWindowSeconds(clamped)
            settings.setCustomWindowSeconds(clamped)
        }
    }

    /**
     * Resolution cannot change under a running encoder, so this restarts the
     * roll -- and says so by emptying the ring, which is honest: the seconds
     * buffered at the old size are not what the next Keep would write.
     *
     * Compared against what the encoder is running at rather than what the
     * chip says, because those can differ until the stored preference lands;
     * and the stop and the start are one coroutine under one lock, because
     * posting them separately let the start's "already rolling" guard fire on
     * a camera the stop had not closed yet -- a dead session and a black
     * preview, from tapping 720p.
     */
    fun onQualityChosen(quality: RollQuality, withAudio: Boolean) {
        // The screen's word as well as the recorder's: after a Stop the
        // recorder still reports rolling until the queued stop has run, and a
        // chip tapped in that second must not reopen the camera.
        val running = roll.isRolling && _state.value.let { it.rolling || it.starting }
        if (quality == _state.value.quality && (!running || quality == roll.quality)) return
        viewModelScope.launch { settings.setQuality(quality) }
        _state.update { it.copy(quality = quality) }
        if (!running) return
        restart(withAudio)
    }

    // --- Keep --------------------------------------------------------------

    /**
     * **Keep & tag** (§16, §25m, §38a): the last seconds, then straight into
     * trim on the whole of them. A second tap while one is on its way is
     * ignored -- the screen is about to leave for trim, and a second take
     * landing behind it would open trim again when the rider came back.
     */
    fun keep() {
        if (_state.value.tagPending) return
        startKeep(quick = false)
    }

    /**
     * **Keep & roll on** (§38a): the last seconds, and the camera keeps
     * rolling. Two quick taps are a rider who landed it twice, so a tap is
     * queued behind whatever is writing -- within [QuickKeepGate]'s limits:
     * a tap inside [QuickKeepGate.MIN_GAP_MS] of the last is a bounce, not a
     * second land, and at most [QuickKeepGate.MAX_PENDING] wait at once.
     *
     * **A queued tap lives in memory only.** Its seconds are held from the
     * ring at the tap, but nothing is on disk until its turn comes, so a
     * process that dies with taps still queued loses them. The note that
     * guards a take (QuickKeep) is written when its write starts.
     */
    fun keepAndRollOn() {
        val snapshot = _state.value
        if (!snapshot.rolling) return
        val now = elapsedRealtimeMs()
        when (QuickKeepGate.verdict(now, lastQuickTapMs, snapshot.quickPending)) {
            QuickKeepGate.Verdict.TOO_SOON -> return
            QuickKeepGate.Verdict.QUEUE_FULL -> {
                _state.update { it.copy(queueFull = true) }
                return
            }
            QuickKeepGate.Verdict.ACCEPT -> Unit
        }
        if (startKeep(quick = true)) lastQuickTapMs = now
    }

    fun onQueueFullShown() = _state.update { it.copy(queueFull = false) }

    /** When the last Keep & roll on was accepted, on [elapsedRealtimeMs]; null before the first. */
    private var lastQuickTapMs: Long? = null

    /** The takes this roll has quick-kept, by the row that holds each: the "N kept" count. */
    private val quickKeptIds = mutableSetOf<String>()

    /** Returns whether the tap was taken. */
    private fun startKeep(quick: Boolean): Boolean {
        val snapshot = _state.value
        if (!snapshot.rolling) return false
        val keptAt = nowMillis()
        // The seconds are taken now, at the tap, and written in turn.
        val held = runCatching { roll.hold(snapshot.windowSeconds) }.getOrElse { failure ->
            Log.e(TAG, "nothing to keep yet", failure)
            _state.update { it.copy(error = failure.readable()) }
            return false
        }
        _state.update {
            if (quick) it.copy(quickPending = it.quickPending + 1, error = null) else it.copy(tagPending = true, error = null)
        }
        keepScope.launch {
            runCatching { writeLock.withLock { held.write(keptAt, rollId.takeIf { quick }) } }
                .onSuccess { source ->
                    // StateFlow can retry an update if the ticker races it.
                    // Deduplicate once so the retry still counts the take.
                    val isNew = quick && synchronized(quickKeptIds) { quickKeptIds.add(source.id) }
                    _state.update {
                        if (quick) {
                            // A take whose bytes were already kept comes back
                            // as that row: it is one take in To sort, so it
                            // is one on the count and one buzz, not two.
                            it.copy(
                                quickPending = it.quickPending - 1,
                                quickKept = if (isNew) it.quickKept + 1 else it.quickKept,
                                pendingBuzzes = if (isNew) it.pendingBuzzes + 1 else it.pendingBuzzes,
                            )
                        } else {
                            it.copy(
                                tagPending = false,
                                kept = KeptRoll(sourceVideoId = source.id, at = nowMillis()),
                            )
                        }
                    }
                }
                .onFailure { failure ->
                    Log.e(TAG, "Keeping the roll failed (${failure.javaClass.simpleName})")
                    val message = failure.keepFailureMessage(quick)
                    _state.update {
                        if (quick) {
                            it.copy(quickPending = it.quickPending - 1, error = message)
                        } else {
                            it.copy(tagPending = false, error = message)
                        }
                    }
                }
        }
        return true
    }

    fun onKeptShown() = _state.update { it.copy(kept = null) }

    fun dismissError() = _state.update { it.copy(error = null) }

    public override fun onCleared() {
        ticker?.cancel()
        ticker = null
        // Not stopRolling(): that posts the teardown and returns, and this
        // object is on its way out. The camera is released on a scope that
        // outlives it, and the scope is closed once it has. A Keep in flight
        // is on [keepScope] and is not affected.
        cameraScope.launch {
            cameraLock.withLock { runCatching { roll.stop() } }
            cameraScope.cancel()
        }
        super.onCleared()
    }

    private fun Throwable.readable(): String = userMessage("That didn't work. Try again.")

    companion object {
        private const val TAG = "RollViewModel"
        internal const val TICK_MS = 500L

        /**
         * How long a start will wait for DataStore before opening the camera
         * on the defaults. Long enough for a disk read, short enough that a
         * DataStore that never answers is a slow preview rather than none.
         */
        internal const val SETTINGS_WAIT_MS = 500L

        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val container = SkativeContainer.get(application)
                return RollViewModel(
                    roll = DeviceRollSession(
                        recorder = RollRecorder(application),
                        writer = container.rollWriter,
                        library = container.rollLibrary,
                        deviceMake = Build.MANUFACTURER,
                        deviceModel = Build.MODEL,
                        record = { source, quickKeepRoll ->
                            if (quickKeepRoll == null) {
                                source.also { container.scrapbook.saveSourceVideo(it) }
                            } else {
                                container.scrapbook.saveQuickKeep(source, quickKeepRoll)
                            }
                        },
                        // §25m: a Keep is a take in the app's own storage, not
                        // a file in the rider's gallery. What becomes of it is
                        // one choice on the save step of the flow this drops
                        // them into.
                        takesDir = { container.mediaStorage.takesDir },
                    ),
                    settings = container.rollPreferences.asRollSettings(),
                    keepScope = container.appScope,
                ) as T
            }
        }
    }
}

/** A database write can fail after the footage was saved. Avoid promising either success or loss. */
internal fun Throwable.keepFailureMessage(quick: Boolean): String {
    val full = generateSequence(this) { it.cause }.take(12).any {
        it is android.database.sqlite.SQLiteFullException ||
            (it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC) ||
            (it is java.io.IOException && (it.message?.contains("ENOSPC") == true ||
                it.message?.contains("no space left on device", ignoreCase = true) == true))
    }
    if (!full) return userMessage("Couldn't save this take. Try again.")
    return if (quick) {
        "Storage is full. Free up space, reopen Skative and check To sort for this take."
    } else {
        "Storage is full. Free up space before saving another take."
    }
}

/**
 * Which Keep & roll on taps are taken (§38a, review 2026-09-23).
 *
 * A rider who lands it twice taps twice, seconds apart; a thumb that bounces
 * taps twice within a frame or two, and two takes of the same instant would
 * be the same footage twice. And every waiting tap holds its seconds of the
 * ring in memory, so the queue is capped -- with the screen saying so, not
 * a silent drop.
 */
internal object QuickKeepGate {

    /** Taps closer than this to the last one taken are the same tap. */
    const val MIN_GAP_MS = 700L

    /** How many takes may wait to be written at once. */
    const val MAX_PENDING = 3

    enum class Verdict { ACCEPT, TOO_SOON, QUEUE_FULL }

    fun verdict(nowMs: Long, lastAcceptedMs: Long?, pending: Int): Verdict = when {
        lastAcceptedMs != null && nowMs - lastAcceptedMs < MIN_GAP_MS -> Verdict.TOO_SOON
        pending >= MAX_PENDING -> Verdict.QUEUE_FULL
        else -> Verdict.ACCEPT
    }
}
