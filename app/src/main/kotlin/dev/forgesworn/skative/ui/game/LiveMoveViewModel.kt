package dev.forgesworn.skative.ui.game

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.CatalogueSearch
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.ClipTrimmer
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.roll.DeviceRollSession
import dev.forgesworn.skative.media.roll.LiveTake
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollRecorder
import dev.forgesworn.skative.media.roll.RollRing
import dev.forgesworn.skative.media.roll.RollSession
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

data class LiveMoveUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    /** What the rider owes: a set, or a match of a named trick. */
    val role: MoveRole = MoveRole.SET,
    val setLabel: String? = null,
    /**
     * The trick the game picked for this set (§19a), rendered: the set is
     * not a choice either, so the screen names it and offers no search.
     */
    val pickedLabel: String? = null,
    val sport: Sport = Sport.entries.first(),
    val previewing: Boolean = false,
    val recording: Boolean = false,
    val elapsedMs: Long = 0L,
    val withAudio: Boolean = false,
    val quality: RollQuality = RollQuality.P1080,
    /** The take, once Stop has written it. Its presence is what ends the recording half. */
    val take: SourceVideo? = null,
    val outcome: Outcome? = null,
    /** A live set has to name its own trick: the app cannot invent one. */
    val trickQuery: String = "",
    val trickResults: List<Trick> = emptyList(),
    val trickId: String? = null,
    val contextId: String? = null,
    /**
     * The modifiers of the trick that was set (§19).
     *
     * A match has to carry the *same variant* -- trick, context and modifiers
     * as tagged -- and [dev.forgesworn.skative.core.TrickVariantKey] counts
     * modifiers in its equality, so a switch nollie set answered by a claim
     * with no modifiers on it is not a match at all. The screen never asks the
     * rider for these: they belong to the set, and they are carried through so
     * the claim this screen writes is the one the game will accept. A live set
     * of the rider's own carries none, because the screen has room for a trick
     * and a context and §19's live move is one screen.
     */
    val modifierIds: List<String> = emptyList(),
    val sending: Boolean = false,
    val sent: Boolean = false,
    val error: String? = null,
) {
    /** Whether Send would produce a legal move. */
    val canSend: Boolean
        get() = take != null && outcome != null && !sending &&
            (role == MoveRole.MATCH || (trickId != null && contextId != null))

    /**
     * The screen as the game opens it.
     *
     * Pure, and separate from the ViewModel's `init`, because everything that
     * can be got wrong here is a reading of the game rather than a camera: a
     * match's trick is not a choice, it is the set's, down to the modifiers.
     */
    fun openedOn(
        game: GameWithState,
        me: String,
        tricks: List<Trick>,
        /** [GameState.pickedVariant] rendered, for a set the game picked (§19a). */
        pickedLabel: String? = null,
    ): LiveMoveUiState {
        val state = game.state
        val role = state.turnRole ?: MoveRole.SET
        // A both-bags set is pre-filled exactly as a match is: the trick is
        // the game's pick, down to the modifiers, or it is off the pick.
        val owed = if (role == MoveRole.SET && state.pickActive) state.pickedVariant else state.setVariant
        return copy(
            loading = false,
            role = role,
            setLabel = state.setLabel,
            pickedLabel = if (role == MoveRole.SET && owed != null) pickedLabel ?: owed.trickId else null,
            sport = game.game.sport,
            // Pre-filled for a match: the trick is not a choice, and the claim has
            // to carry the same variant or the move is not a match at all.
            trickId = owed?.trickId,
            contextId = owed?.contextId,
            modifierIds = owed?.modifierIds.orEmpty(),
            trickResults = tricks,
            // Not this rider's turn is not an error the camera should discover:
            // the screen closes and the game says why. Nor is a both-bags set
            // whose trick is not known yet, or a game this rider has not
            // accepted.
            missing = !state.isTurnOf(me) || state.finished || blockedByPick(game, me),
        )
    }

    /** Whether the trick is the game's to name rather than the rider's. */
    val trickFixed: Boolean get() = role == MoveRole.MATCH || pickedLabel != null

    /**
     * The screen after the rider names the trick for a set of their own.
     *
     * [contexts] is what the catalogue lists for that trick. Its first is the
     * default, exactly as the add-clip flow does it: a live move has no room
     * for a second picker and the rider can re-tag the clip afterwards.
     */
    fun trickChosen(trickId: String, contexts: List<Context>): LiveMoveUiState = copy(
        trickId = trickId,
        // A trick the catalogue lists no context for still has to be
        // sendable. Leaving this null greyed Send out for ever with nothing
        // on the screen saying why; the empty string is what a claim with no
        // context has always carried.
        contextId = contexts.firstOrNull()?.id ?: NO_CONTEXT,
        // Naming a trick is naming a *set*, and a set is this rider's own:
        // whatever modifiers the last set carried are not inherited by it.
        modifierIds = emptyList(),
    )

    internal companion object {
        /** The context a trick the catalogue lists none for gets. */
        const val NO_CONTEXT: String = ""
    }
}

/**
 * §19's live move: one take of the roll recorder's camera, sent the moment
 * recording stops.
 *
 * It is the same camera, the same ring buffer and the same writer as §16 --
 * §19 says "reused, not a new camera" and this class holds a [RollSession]
 * exactly as [dev.forgesworn.skative.ui.roll.RollViewModel] does. What is
 * different is everything around it:
 *
 * - **the ring rolls from the moment the preview appears, and Record marks a
 *   point in it.** Opening the camera on the Record tap would give the rider a
 *   black screen to aim with; rolling from the start and keeping "the seconds
 *   since Record" gives them a viewfinder and the same file either way. It is
 *   also why the take can never be longer than the ring holds, which the
 *   screen says out loud rather than quietly truncating;
 * - **there is no window picker and no Keep-and-continue.** One take. Stop
 *   ends it;
 * - **no trim and no sticker scrub.** The clip is the whole take and the
 *   sticker is a middle frame, because a live move that could be trimmed
 *   afterwards would not be evidence of anything;
 * - **there is no retake.** Leaving abandons the take and goes back to the
 *   game. The file is not deleted -- it is in the gallery and in the bag as an
 *   untagged roll, because footage is never deleted (§1451 of the product
 *   spec) -- it simply is not sent.
 *
 * The one thing §19 does not say and the app cannot guess: what trick a *set*
 * was. A match's trick is the one that was set, so the screen names it; a set
 * has to be named by the rider, on the same screen as the outcome, before it
 * can go.
 */
class LiveMoveViewModel(
    application: Application,
    private val gameId: String,
    private val roll: RollSession,
    private val cameraScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val trimmer = ClipTrimmer(application)
    private val frames = FrameExtractor(application)

    private val _state = MutableStateFlow(LiveMoveUiState())
    val state: StateFlow<LiveMoveUiState> = _state.asStateFlow()

    private var surfaceRotation: Int = 0
    private var ticker: Job? = null
    private var recordingStartedAt: Long = 0L
    private val cameraLock = Mutex()

    /**
     * Bumped by every camera stop, so a preview start that was still opening
     * when the surface went away does not mark the screen "previewing" over a
     * camera the queued stop is about to close -- which left the next surface
     * black, because a screen that thinks it is previewing never starts one.
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger()

    /**
     * The claim a failed Send already wrote, with what it was written from,
     * so a retry sends that claim rather than writing another clip each tap.
     */
    private var sentClaim: Pair<LiveMoveUiState, String>? = null

    init {
        viewModelScope.launch {
            val game = container.games.game(gameId)
            if (game == null) {
                _state.update { it.copy(loading = false, missing = true) }
                return@launch
            }
            val me = container.games.me()
            val book = container.catalogue.catalogue(game.game.sport)
            val tricks = CatalogueSearch.tricks(book, "", limit = TRICK_LIMIT)
            val picked = game.state.pickedVariant?.let {
                ClaimLabel.build(book, it.trickId, it.contextId, it.modifierIds)
            }
            _state.update { it.openedOn(game, me, tricks, picked) }
        }
    }

    // ---- the camera --------------------------------------------------------

    fun onSurfaceReady(surface: Surface, rotation: Int, withAudio: Boolean) {
        roll.attachPreview(surface)
        surfaceRotation = rotation
        if (_state.value.previewing || _state.value.take != null) return
        val wanted = generation.get()
        cameraScope.launch { cameraLock.withLock { startPreview(withAudio, wanted) } }
    }

    fun onSurfaceLost() {
        roll.attachPreview(null)
        // A take that was running when the phone went to the home screen, or
        // took a call, is over: the camera is gone and §19's live move is one
        // take. Saying so is the whole of the fix -- the rider came back to a
        // preview that had quietly reset, with the seconds they had just
        // filmed nowhere on the screen and nothing to explain it.
        val wasRecording = _state.value.recording
        stopCamera()
        if (wasRecording) {
            val message = getApplication<Application>().getString(R.string.live_move_backgrounded)
            _state.update { it.copy(error = message) }
        }
    }

    private suspend fun startPreview(withAudio: Boolean, wanted: Int) {
        if (wanted != generation.get() || roll.isRolling) return
        val quality = _state.value.quality
        runCatching {
            roll.start(
                quality = quality,
                // The widest window there is, because a take runs from Record
                // to Stop and the ring's own cap is the only real limit. The
                // recorder already handles a full ring as the same case as a
                // roll younger than the window.
                windowSeconds = MAX_TAKE_SECONDS,
                withAudio = withAudio,
                surfaceRotation = surfaceRotation,
            )
        }.onSuccess {
            // Stopped while the camera was opening: the stop queued behind
            // this start closes it, and the screen must not say otherwise.
            if (wanted != generation.get()) {
                runCatching { roll.stop() }
                return
            }
            _state.update { it.copy(previewing = true, withAudio = roll.recordingAudio, error = null) }
        }.onFailure { failure ->
            Log.e(TAG, "the camera would not roll", failure)
            runCatching { roll.stop() }
            _state.update { it.copy(previewing = false, error = failure.readable()) }
        }
    }

    private fun stopCamera() {
        generation.incrementAndGet()
        ticker?.cancel()
        ticker = null
        _state.update { it.copy(previewing = false, recording = false) }
        cameraScope.launch { cameraLock.withLock { runCatching { roll.stop() } } }
    }

    fun onRotationChanged(rotation: Int) {
        if (rotation == surfaceRotation) return
        surfaceRotation = rotation
        roll.setSurfaceRotation(rotation)
    }

    /** Marks the start of the take. Nothing is written yet; the ring is already full of seconds. */
    fun record() {
        if (!_state.value.previewing || _state.value.recording) return
        recordingStartedAt = elapsedRealtimeMs()
        _state.update { it.copy(recording = true, elapsedMs = 0L, error = null) }
        ticker?.cancel()
        ticker = viewModelScope.launch {
            while (true) {
                _state.update { it.copy(elapsedMs = elapsedRealtimeMs() - recordingStartedAt) }
                delay(TICK_MS)
            }
        }
    }

    /**
     * Ends the take and writes it.
     *
     * The seconds asked for are the seconds since Record, rounded up so the
     * frame the rider stopped on is inside the file. The ring gives back what
     * it actually holds, which is the honest answer when a take outran it.
     */
    fun stop() {
        if (!_state.value.recording) return
        val seconds = LiveTake.seconds(recordingStartedAt, elapsedRealtimeMs(), MAX_TAKE_SECONDS)
        ticker?.cancel()
        ticker = null
        _state.update { it.copy(recording = false) }
        // On the container's scope, not this one: the write outlives the tap,
        // and a rider who leaves mid-write must still end up with the file in
        // their gallery.
        container.appScope.launch {
            runCatching { roll.keep(seconds, System.currentTimeMillis()) }
                .onSuccess { source ->
                    _state.update { it.copy(take = source) }
                    cameraLock.withLock { runCatching { roll.stop() } }
                    _state.update { it.copy(previewing = false) }
                }
                .onFailure { failure ->
                    Log.e(TAG, "keeping the live take failed", failure)
                    _state.update { it.copy(error = failure.readable()) }
                }
        }
    }

    // ---- the one screen after Stop -----------------------------------------

    fun chooseOutcome(outcome: Outcome) = _state.update { it.copy(outcome = outcome) }

    fun onTrickQueryChanged(query: String) {
        _state.update { it.copy(trickQuery = query) }
        viewModelScope.launch {
            val book = container.catalogue.catalogue(_state.value.sport)
            _state.update {
                it.copy(trickResults = CatalogueSearch.tricks(book, query, limit = TRICK_LIMIT))
            }
        }
    }

    fun chooseTrick(trickId: String) {
        viewModelScope.launch {
            val contexts = container.catalogue.contextsFor(_state.value.sport, trickId)
            _state.update { it.trickChosen(trickId, contexts) }
        }
    }

    /**
     * Writes the claim and sends it as the move.
     *
     * The order matters and is the same as the add-clip flow's: the file, the
     * sticker, the row, and only then the queue. If anything fails the take is
     * still in the gallery and the game is untouched -- which is the whole
     * reason this is not one atomic "record and send".
     */
    fun send() {
        val snapshot = _state.value
        if (!snapshot.canSend) return
        _state.update { it.copy(sending = true, error = null) }
        container.appScope.launch {
            runCatching { writeAndSend(snapshot) }
                .onSuccess {
                    container.outbox.kick()
                    _state.update { it.copy(sending = false, sent = true) }
                }
                .onFailure { failure ->
                    Log.e(TAG, "sending the live move failed", failure)
                    _state.update { it.copy(sending = false, error = failure.readable()) }
                }
        }
    }

    private suspend fun writeAndSend(snapshot: LiveMoveUiState) {
        // A retry after the claim was written but the move was not queued:
        // the same claim again, not another copy of the clip.
        sentClaim?.let { (from, claimId) ->
            if (from.take == snapshot.take && from.trickId == snapshot.trickId && from.contextId == snapshot.contextId &&
                from.modifierIds == snapshot.modifierIds && from.outcome == snapshot.outcome
            ) {
                withContext(Dispatchers.IO) { container.games.makeMove(gameId, claimId, MoveMode.LIVE) }
                return
            }
        }
        val source = requireNotNull(snapshot.take) { "there is no take to send" }
        val uri = requireNotNull(source.contentUri) { "the take has no file" }
        val trickId = requireNotNull(snapshot.trickId) { "a move has to name a trick" }
        val contextId = snapshot.contextId.orEmpty()
        val storage = container.mediaStorage
        val clipId = UUID.randomUUID().toString()
        val clipFile = storage.clipFile(clipId)

        // The whole take, start to end. §19 is explicit that there is no trim
        // beyond the roll's own window -- the file is copied through the same
        // encoder every other clip goes through so that what is published is
        // the same shape as everything else, and nothing is cut.
        trimmer.trim(
            sourceUri = Uri.parse(uri),
            startMs = 0,
            endMs = source.durationMs,
            output = clipFile,
            sourceWidth = source.width,
            sourceHeight = source.height,
            rotationDegrees = 0,
        )

        withContext(Dispatchers.IO) {
            val written = frames.sizeOf(clipFile)
            // The sticker is a middle frame: no scrub, because a live move is
            // one screen and a rider choosing the flattering frame of their
            // own slam is not what §19 is for.
            val stickerMs = source.durationMs / 2
            frames.writeStickerAndThumbnail(
                video = clipFile,
                frameMs = stickerMs,
                cropX = STICKER_CROP_EDGE,
                cropY = STICKER_CROP_EDGE,
                cropSize = STICKER_CROP_SIZE,
                thumbnail = storage.thumbFile(clipId),
                sticker = storage.stickerFile(clipId),
            )

            val book = container.catalogue.catalogue(snapshot.sport)
            val clip = Clip(
                id = clipId,
                sourceVideoId = source.id,
                trimStartMs = 0,
                trimEndMs = source.durationMs,
                filePath = clipFile.absolutePath,
                thumbnailPath = storage.thumbFile(clipId).absolutePath,
                stickerFrameMs = stickerMs,
                stickerCropX = STICKER_CROP_EDGE,
                stickerCropY = STICKER_CROP_EDGE,
                stickerCropSize = STICKER_CROP_SIZE,
                sha256 = FileHash.sha256(clipFile),
                createdAt = System.currentTimeMillis(),
                width = written?.first,
                height = written?.second,
            )
            val claimId = container.scrapbook.saveNewClip(
                NewClipRequest(
                    source = source,
                    clip = clip,
                    sport = snapshot.sport,
                    trickId = trickId,
                    contextId = contextId,
                    modifierIds = snapshot.modifierIds,
                    label = ClaimLabel.build(book, trickId, contextId, snapshot.modifierIds),
                    outcome = requireNotNull(snapshot.outcome),
                    // The take's own capture time, which is what §19's
                    // ordering evidence rests on -- and which for a live move
                    // is a few seconds ago by construction.
                    performedAt = source.capturedAt ?: System.currentTimeMillis(),
                ),
            )
            sentClaim = snapshot to claimId
            container.games.makeMove(gameId, claimId, MoveMode.LIVE)
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    public override fun onCleared() {
        ticker?.cancel()
        ticker = null
        cameraScope.launch {
            cameraLock.withLock { runCatching { roll.stop() } }
            cameraScope.cancel()
        }
        super.onCleared()
    }

    private fun Throwable.readable(): String = userMessage(getApplication<Application>(), R.string.live_move_failed)

    companion object {
        private const val TAG = "LiveMove"
        private const val TICK_MS = 200L
        private const val TRICK_LIMIT = 40

        /** The sticker's square, as the add-clip flow defaults it. */
        private const val STICKER_CROP_EDGE = 0.2f
        private const val STICKER_CROP_SIZE = 0.6f

        /**
         * The longest a take may run: sixty seconds, §16's widest window.
         *
         * The ring will usually hold less than that at 1080p and says so
         * ([RollRing.effectiveWindowSeconds]); a take that outruns it keeps
         * its last seconds, which is the same case the roll recorder has
         * always handled. A trick in a game of SKATE is a few seconds long.
         */
        const val MAX_TAKE_SECONDS = 60

        fun factory(application: Application, gameId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val container = SkativeContainer.get(application)
                    return LiveMoveViewModel(
                        application = application,
                        gameId = gameId,
                        roll = DeviceRollSession(
                            recorder = RollRecorder(application),
                            writer = container.rollWriter,
                            library = container.rollLibrary,
                            deviceMake = Build.MANUFACTURER,
                            deviceModel = Build.MODEL,
                            record = { source, _ -> source.also { container.scrapbook.saveSourceVideo(it) } },
                            // §19: the claim's source video says it was one
                            // take, sent as it stopped.
                            origin = SourceOrigin.LIVE,
                        ),
                    ) as T
                }
            }
    }
}
