package dev.forgesworn.skative.ui.train

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Context as TrickContext
import dev.forgesworn.skative.core.Modifier as TrickModifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.TrainSaveProgress
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.VideoImporter
import dev.forgesworn.skative.protocol.TrainSegments
import dev.forgesworn.skative.ui.FormDraft
import dev.forgesworn.skative.ui.import.RollShelfItem
import dev.forgesworn.skative.social.Trains
import dev.forgesworn.skative.ui.spots.SpotSuggestion
import dev.forgesworn.skative.ui.spots.SpotSuggestions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/** The steps of the tag-a-train stepper, in order. */
enum class AddTrainStep { PICK, DETAILS, SEGMENTS }

/**
 * One rider the segment editor can attribute a segment to.
 *
 * The rider themselves is always first and always present, because the
 * commonest train is "me and one mate" and the filmer is usually in it.
 */
data class RiderOption(val pubkey: String?, val name: String) {
    val isMe: Boolean get() = pubkey == null
}

/** A segment as the editor holds it, before anything has been cut. */
data class SegmentDraft(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val riderPubkey: String? = null,
    val riderName: String = "",
    val trickId: String? = null,
    val trickName: String = "",
    val modifierIds: Set<String> = emptySet(),
    val outcome: Outcome = Outcome.LANDED,
) {
    val durationMs: Long get() = endMs - startMs
    val isComplete: Boolean get() = trickId != null && endMs > startMs
}

data class AddTrainUiState(
    val sport: Sport,
    val step: AddTrainStep = AddTrainStep.PICK,
    val busy: Boolean = false,
    val sourceUri: Uri? = null,
    val source: SourceVideo? = null,
    val filmstrip: List<Bitmap> = emptyList(),
    /**
     * The filmer's own quarter turn, clockwise, on top of whatever the file
     * claims (§25g).
     *
     * A run filmed on a phone that guessed its orientation wrong produces
     * sideways segments for every rider in the train, and until this the clip
     * sheet's per-segment edit had no way to fix any of them -- only the
     * single-clip flow had the button. One control for the whole train,
     * because every segment is cut from the same source and the source is
     * either upside down or it is not: asking the question once, here, is
     * what [dev.forgesworn.skative.data.TrainSaver] applies to every segment
     * at save, the same way the single-clip flow applies its own.
     */
    val rotation: Int = ClipRotation.NONE,
    /**
     * §16's "Your rolls" shelf, on the train's pick step too (§25m).
     *
     * A train is several segments out of one take and the roll camera is
     * exactly how a filmer films one -- but since §25m a take is the app's,
     * not the gallery's, so the system picker cannot see it. Without this the
     * commonest way to shoot a train could not start one.
     */
    val rolls: List<RollShelfItem> = emptyList(),
    val playheadMs: Long = 0,
    /** Where "Mark in" was tapped, waiting for its "Mark out". */
    val markInMs: Long? = null,
    // The train's one-off answers.
    val contexts: List<TrickContext> = emptyList(),
    val contextId: String? = null,
    val spotName: String = "",
    val spotId: String? = null,
    val spotSuggestions: List<SpotSuggestion> = emptyList(),
    val spotHasLocation: Boolean = false,
    /** The brands the filmer tagged on the whole run (§17). Asked once, like the spot. */
    val brandIds: List<String> = emptyList(),
    val brandQuery: String = "",
    val brandListings: List<dev.forgesworn.skative.core.Spot> = emptyList(),
    val performedAt: Long = System.currentTimeMillis(),
    // The segments.
    val riders: List<RiderOption> = emptyList(),
    val segments: List<SegmentDraft> = emptyList(),
    val faults: List<TrainSegments.Fault> = emptyList(),
    /** The segment the editor sheet is open on. */
    val editing: SegmentDraft? = null,
    val trickQuery: String = "",
    val trickResults: List<Trick> = emptyList(),
    val modifierGroups: List<Pair<ModifierGroup, List<TrickModifier>>> = emptyList(),
    // Saving.
    val saving: Boolean = false,
    val progress: TrainSaveProgress? = null,
    val error: String? = null,
    val savedTrainId: String? = null,
    val savedWithFailures: Int = 0,
) {
    val durationMs: Long get() = source?.durationMs ?: 0

    /**
     * The source as the filmer has turned it: what the segments step's
     * preview is shaped like, and what every exported segment will be
     * shaped like too (§25g).
     */
    val turnedSourceSize: Pair<Int, Int>?
        get() = source?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { MediaGeometry.orientedSize(it.width, it.height, rotation) }

    /** The brands already tagged, resolved to listings so a chip has a name (§17). */
    val taggedBrands: List<dev.forgesworn.skative.core.Spot>
        get() = brandIds.mapNotNull { id -> brandListings.firstOrNull { it.id == id } }

    /** What the brand picker offers, minus what is already tagged. */
    val brandSuggestions: List<dev.forgesworn.skative.core.Spot>
        get() {
            val needle = brandQuery.trim()
            if (needle.isEmpty()) return emptyList()
            return brandListings
                .filter { it.id !in brandIds && it.name.contains(needle, ignoreCase = true) }
                .sortedBy { it.name.lowercase() }
                .take(8)
        }

    /** Whether what has been typed is a brand with no listing yet (§17). */
    val canAddTypedBrand: Boolean
        get() = brandQuery.trim().isNotEmpty() &&
            brandSuggestions.none { it.name.equals(brandQuery.trim(), ignoreCase = true) } &&
            taggedBrands.none { it.name.equals(brandQuery.trim(), ignoreCase = true) }

    /** Every segment has a trick, the marks make sense, and there is at least one. */
    val canSave: Boolean
        get() = sourceUri != null &&
            contextId != null &&
            segments.isNotEmpty() &&
            segments.all { it.isComplete } &&
            faults.isEmpty()
}

/**
 * Tagging a train: pick the video once, say where and on what once, then mark
 * in and out and say who (decisions-v0.2 §15).
 *
 * The shape is deliberately not the add-clip stepper repeated N times. A train
 * is one run at one obstacle, so the sport, the spot, the obstacle and the date
 * are asked for exactly once, and the per-rider part is reduced to the two
 * things that actually differ: who, and what they did.
 */
class AddTrainViewModel(
    application: Application,
    private val sport: Sport,
    private val initialSpotId: String? = null,
    handle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val importer = VideoImporter(application)
    private val frames = FrameExtractor(application)

    private val draft = FormDraft(handle)

    /**
     * Whether this view model is a rebuild rather than a first visit.
     *
     * Read before the writer below starts, because once it has run the draft
     * is never empty again. Only the answers a rider *typed* are kept: the
     * picked video, its filmstrip and the segments cut out of it are far too
     * big for saved state, so a train that is killed mid-edit comes back at
     * the pick step with its spot and obstacle still filled in.
     */
    private val restored = !draft.isEmpty()

    private val _state = MutableStateFlow(
        AddTrainUiState(
            sport = sport,
            spotName = draft.text(SPOT_NAME),
            spotId = draft.choice(SPOT_ID),
            contextId = draft.choice(CONTEXT_ID),
            brandIds = draft.chips(BRAND_IDS).toList(),
        ),
    )
    val state: StateFlow<AddTrainUiState> = _state.asStateFlow()

    private var filmstripJob: Job? = null
    private var allSpots: List<dev.forgesworn.skative.core.Spot> = emptyList()
    private var recentSpotIds: List<String> = emptyList()
    private var here: String? = null

    init {
        viewModelScope.launch {
            val book = container.catalogue.catalogue(sport)
            _state.update {
                it.copy(
                    contexts = book.contexts,
                    trickResults = dev.forgesworn.skative.core.CatalogueSearch.tricks(book, "", limit = SEARCH_LIMIT),
                    modifierGroups = dev.forgesworn.skative.core.CatalogueSearch.modifiersByGroup(book),
                )
            }
        }
        viewModelScope.launch {
            // The same shelf the add-clip pick step draws, read the same way:
            // a roll whose file has gone is a row, not something to offer.
            container.scrapbook.observeRolls().collect { rolls ->
                val shelf = withContext(Dispatchers.IO) {
                    rolls.filter { container.rollLibrary.stillThere(it.contentUri) }
                        .map { source ->
                            RollShelfItem(
                                source = source,
                                thumbnail = container.rollLibrary.thumbnailFor(source.id).takeIf { it.exists() },
                                durationMs = source.durationMs,
                                capturedAt = source.capturedAt,
                            )
                        }
                }
                _state.update { it.copy(rolls = shelf) }
            }
        }
        viewModelScope.launch {
            container.friends.observeFriends().collect { friends ->
                val me = RiderOption(pubkey = null, name = MY_NAME)
                _state.update { current ->
                    current.copy(
                        riders = listOf(me) + friends.map { RiderOption(it.pubkey, it.displayName) },
                    )
                }
            }
        }
        viewModelScope.launch {
            container.spots.observeSpots().collect { spots ->
                allSpots = spots
                // §17's picker reads the same scan: a brand is a spot-model
                // record, so there is no second query to fall out of step.
                _state.update { it.copy(brandListings = dev.forgesworn.skative.core.SpotBrands.brands(spots)) }
                refreshSuggestions()
            }
        }
        viewModelScope.launch {
            container.scrapbook.observeAllClaims().collect { claims ->
                recentSpotIds = claims.sortedByDescending { it.claim.performedAt }
                    .mapNotNull { it.claim.spotId }
                    .distinct()
                    .take(RECENT_SPOTS)
                refreshSuggestions()
            }
        }
        // The spot the rider arrived from is a suggestion; the spot they had
        // already chosen before the process was killed is an answer, so a
        // restored draft is not overwritten with it.
        initialSpotId?.takeIf { !restored }?.let { id ->
            viewModelScope.launch {
                container.spots.spot(id)?.let { spot ->
                    _state.update { it.copy(spotId = spot.id, spotName = spot.name, spotSuggestions = emptyList()) }
                }
            }
        }
        viewModelScope.launch { _state.collect(::remember) }
    }

    private fun remember(state: AddTrainUiState) {
        draft.put(SPOT_NAME, state.spotName)
        draft.putChoice(SPOT_ID, state.spotId)
        draft.putChoice(CONTEXT_ID, state.contextId)
        draft.put(BRAND_IDS, state.brandIds.toSet())
    }

    // --- step 1: pick -------------------------------------------------------

    fun onVideoPicked(uri: Uri) {
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { importer.import(uri) }
                .onSuccess { source ->
                    _state.update {
                        it.copy(
                            busy = false,
                            step = AddTrainStep.DETAILS,
                            sourceUri = uri,
                            source = source,
                            playheadMs = 0,
                            markInMs = null,
                            // A new source is a new argument about which way
                            // is up; the last one's answer does not carry.
                            rotation = ClipRotation.NONE,
                            performedAt = SessionGrouper.captureTimeOf(source.capturedAt, System.currentTimeMillis()),
                        )
                    }
                    loadFilmstrip()
                }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.readable()) } }
        }
    }

    /**
     * A take or a kept roll off the shelf (§25m): already a source video, so
     * there is nothing to import and no second row to mint.
     *
     * The whole of it, as §16 and §25m both want -- a train is cut out of the
     * run the filmer kept, and the marks are made on the segment editor below.
     */
    fun onRollPicked(item: RollShelfItem) {
        val source = item.source
        val uri = source.contentUri?.let(Uri::parse)
        viewModelScope.launch {
            val there = uri != null && withContext(Dispatchers.IO) {
                container.rollLibrary.stillThere(source.contentUri)
            }
            if (uri == null || !there || source.durationMs <= 0) {
                val gone = getApplication<Application>().getString(R.string.roll_missing)
                _state.update { it.copy(error = gone) }
                return@launch
            }
            _state.update {
                it.copy(
                    busy = false,
                    step = AddTrainStep.DETAILS,
                    sourceUri = uri,
                    source = source,
                    playheadMs = 0,
                    markInMs = null,
                    rotation = ClipRotation.NONE,
                    error = null,
                    performedAt = SessionGrouper.captureTimeOf(source.capturedAt, System.currentTimeMillis()),
                )
            }
            loadFilmstrip()
        }
    }

    // --- step 2: the train's own answers ------------------------------------

    fun onContextSelected(contextId: String) = _state.update { current ->
        // The obstacle is the train's, so changing it moves every segment with
        // it: they are all the same run at the same thing.
        current.copy(contextId = contextId)
    }

    fun onSpotNameChanged(name: String) {
        _state.update { it.copy(spotName = name, spotId = null) }
        refreshSuggestions()
    }

    fun onSpotPicked(suggestion: SpotSuggestion) =
        _state.update { it.copy(spotId = suggestion.id, spotName = suggestion.name, spotSuggestions = emptyList()) }

    fun onKeepSpotAsNew() = _state.update { it.copy(spotId = null, spotSuggestions = emptyList()) }

    // ---- brands (§17) ----------------------------------------------------

    fun onBrandQuery(value: String) = _state.update { it.copy(brandQuery = value) }

    fun addBrand(brandId: String) = _state.update {
        if (brandId in it.brandIds) it else it.copy(brandIds = it.brandIds + brandId, brandQuery = "")
    }

    fun removeBrand(brandId: String) = _state.update { it.copy(brandIds = it.brandIds - brandId) }

    /** Tags a brand nobody has a listing for; the id is a slug of the name (§17). */
    fun addTypedBrand() {
        val typed = _state.value.brandQuery.trim()
        val id = dev.forgesworn.skative.core.SpotBrands.slugId(typed) ?: return
        viewModelScope.launch {
            runCatching { container.spots.ensureBrandListing(id, typed) }
            _state.update {
                if (id in it.brandIds) it.copy(brandQuery = "") else it.copy(brandIds = it.brandIds + id, brandQuery = "")
            }
        }
    }

    fun onSpotLocationPermission(granted: Boolean) {
        if (!granted) return
        viewModelScope.launch {
            here = dev.forgesworn.skative.ui.spots.CoarseLocation.geohash(getApplication())
            _state.update { it.copy(spotHasLocation = here != null) }
            refreshSuggestions()
        }
    }

    fun onPerformedAtChanged(timestamp: Long) = _state.update { it.copy(performedAt = timestamp) }

    fun onStepSelected(step: AddTrainStep) {
        if (step == AddTrainStep.PICK || _state.value.sourceUri != null) {
            _state.update { it.copy(step = step) }
        }
    }

    /**
     * One tap of the rotate button: a quarter turn clockwise, the same
     * control the single-clip flow has had since 0.2.2 (§25g).
     *
     * One turn for the whole source, because a train is one take: every
     * segment is cut from the same file, so there is one question about
     * which way is up, not one per rider. [dev.forgesworn.skative.data.TrainSaver]
     * applies it to every segment's trim at save.
     */
    fun onRotateClicked() {
        _state.update { it.copy(rotation = ClipRotation.next(it.rotation)) }
        loadFilmstrip()
    }

    // --- step 3: the timeline -----------------------------------------------

    fun onPlayheadMoved(ms: Long) = _state.update { it.copy(playheadMs = ms.coerceIn(0, it.durationMs)) }

    /** Drops a mark at the playhead. Tapping it again moves it rather than nesting. */
    fun markIn() = _state.update { it.copy(markInMs = it.playheadMs) }

    fun clearMarkIn() = _state.update { it.copy(markInMs = null) }

    /**
     * Closes the open mark at the playhead and opens the editor on the new
     * segment.
     *
     * A mark-out before the mark-in is read as the rider having dragged the
     * playhead backwards, so the two are simply put in order rather than
     * refused -- the alternative is an error message about something the app
     * can work out for itself.
     */
    fun markOut() {
        val snapshot = _state.value
        val from = snapshot.markInMs ?: return
        val start = minOf(from, snapshot.playheadMs)
        val end = maxOf(from, snapshot.playheadMs)
        if (end - start < MIN_SEGMENT_MS) {
            _state.update { it.copy(error = "That segment is too short to cut.") }
            return
        }
        val draft = SegmentDraft(
            id = UUID.randomUUID().toString(),
            startMs = start,
            endMs = end,
            riderPubkey = null,
            riderName = MY_NAME,
        )
        _state.update { current ->
            current.copy(
                markInMs = null,
                segments = (current.segments + draft).sortedBy { it.startMs },
                editing = draft,
                trickQuery = "",
            ).withFaults()
        }
    }

    fun editSegment(id: String) = _state.update { current ->
        val draft = current.segments.firstOrNull { it.id == id }
        current.copy(editing = draft, trickQuery = draft?.trickName.orEmpty())
    }

    fun closeEditor() = _state.update { it.copy(editing = null) }

    fun deleteSegment(id: String) = _state.update { current ->
        current.copy(segments = current.segments.filterNot { it.id == id }, editing = null).withFaults()
    }

    fun onRiderSelected(rider: RiderOption) = updateEditing {
        it.copy(riderPubkey = rider.pubkey, riderName = rider.name)
    }

    fun onTrickQueryChanged(query: String) {
        _state.update { it.copy(trickQuery = query) }
        viewModelScope.launch {
            val results = container.catalogue.searchTricks(sport, query, SEARCH_LIMIT)
            _state.update { it.copy(trickResults = results) }
        }
    }

    fun onTrickSelected(trick: Trick) {
        _state.update { it.copy(trickQuery = trick.name) }
        updateEditing { it.copy(trickId = trick.id, trickName = trick.name) }
    }

    fun onModifierToggled(modifierId: String) = updateEditing { draft ->
        draft.copy(
            modifierIds = if (modifierId in draft.modifierIds) {
                draft.modifierIds - modifierId
            } else {
                draft.modifierIds + modifierId
            },
        )
    }

    fun onOutcomeChanged(outcome: Outcome) = updateEditing { it.copy(outcome = outcome) }

    fun dismissError() = _state.update { it.copy(error = null) }

    // --- save ---------------------------------------------------------------

    /**
     * Writes the train and every segment, then does the cutting.
     *
     * The rows land before the first trim on purpose: a save that dies half way
     * through leaves a train the rider can open and retry rather than a folder
     * of clips and no record of what they were for.
     */
    fun save() {
        val snapshot = _state.value
        if (!snapshot.canSave || snapshot.saving) return
        val uri = snapshot.sourceUri ?: return
        val source = snapshot.source ?: return
        val contextId = snapshot.contextId ?: return
        _state.update { it.copy(saving = true, error = null) }

        viewModelScope.launch {
            runCatching {
                val me = container.signers.requirePubkey()
                val typedSpot = snapshot.spotName.trim().takeIf { it.isNotEmpty() }
                // §1/§2 of the fix (bug sweep 2026-09-15): the fix already held
                // for ranking suggestions also stamps or back-fills the spot.
                val spotId = container.scrapbook.spotIdFor(snapshot.spotId, typedSpot, here)
                val spotName = typedSpot ?: spotId?.let { container.spots.spot(it)?.name }
                val sessionId = container.scrapbook.sessionFor(snapshot.performedAt, spotName, spotId)
                val trainId = UUID.randomUUID().toString()
                val train = Train(
                    id = trainId,
                    sourceVideoId = source.id,
                    sport = sport,
                    spotId = spotId,
                    contextId = contextId,
                    sessionId = sessionId,
                    createdAt = System.currentTimeMillis(),
                    brandIds = snapshot.brandIds,
                    rotation = snapshot.rotation,
                )
                val segments = snapshot.segments.map { draft ->
                    TrainSegment(
                        id = draft.id,
                        trainId = trainId,
                        startMs = draft.startMs,
                        endMs = draft.endMs,
                        riderPubkey = draft.riderPubkey,
                        trickId = requireNotNull(draft.trickId),
                        contextId = contextId,
                        modifierIds = draft.modifierIds.toList().sorted(),
                        outcome = draft.outcome,
                        state = if (draft.riderPubkey == null) {
                            TrainSegmentState.OWN
                        } else {
                            TrainSegmentState.OFFERED
                        },
                    )
                }
                // The row the train names is the one the clips will be filed
                // under: the same video imported before has one already.
                val cutFrom = container.trains.save(train, segments, source)

                val names = snapshot.riders.mapNotNull { rider ->
                    rider.pubkey?.let { it.lowercase() to rider.name }
                }.toMap()
                val result = container.trainSaver.save(
                    trainId = trainId,
                    sourceUri = uri,
                    source = cutFrom,
                    me = me,
                    performedAt = snapshot.performedAt,
                    riderNames = names,
                    rotationDegrees = snapshot.rotation,
                    onProgress = { progress -> _state.update { it.copy(progress = progress) } },
                )
                trainId to result
            }.onSuccess { (trainId, result) ->
                _state.update {
                    it.copy(saving = false, savedTrainId = trainId, savedWithFailures = result.failed.size)
                }
            }.onFailure { failure ->
                _state.update { it.copy(saving = false, progress = null, error = failure.readable()) }
            }
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun updateEditing(change: (SegmentDraft) -> SegmentDraft) = _state.update { current ->
        val editing = current.editing ?: return@update current
        val updated = change(editing)
        current.copy(
            editing = updated,
            segments = current.segments.map { if (it.id == updated.id) updated else it }.sortedBy { it.startMs },
        ).withFaults()
    }

    private fun AddTrainUiState.withFaults(): AddTrainUiState = copy(
        faults = Trains.validate(
            segments.map { draft ->
                TrainSegment(
                    id = draft.id,
                    trainId = "",
                    startMs = draft.startMs,
                    endMs = draft.endMs,
                    riderPubkey = draft.riderPubkey,
                    trickId = draft.trickId.orEmpty(),
                    contextId = contextId.orEmpty(),
                )
            },
            durationMs = durationMs,
            me = ME,
        ),
    )

    private fun loadFilmstrip() {
        val snapshot = _state.value
        val uri = snapshot.sourceUri ?: return
        filmstripJob?.cancel()
        filmstripJob = viewModelScope.launch {
            val strip = runCatching {
                frames.filmstrip(
                    uri,
                    0,
                    snapshot.durationMs,
                    FrameExtractor.DEFAULT_FILMSTRIP_FRAMES,
                    rotationDegrees = snapshot.rotation,
                )
            }.getOrDefault(emptyList())
            _state.update { it.copy(filmstrip = strip) }
        }
    }

    private fun refreshSuggestions() {
        _state.update {
            it.copy(
                spotSuggestions = SpotSuggestions.of(
                    spots = allSpots,
                    typed = it.spotName,
                    here = here,
                    recentSpotIds = recentSpotIds,
                    // The train form's subtitle is the town on its own: this
                    // screen is filled in at home off a video the rider has
                    // already shot, so "1.2 km" would be the distance from the
                    // sofa rather than from the session.
                    withDistance = false,
                ),
            )
        }
    }

    private fun Throwable.readable(): String = message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

    companion object {
        private const val SPOT_NAME = "train.spotName"
        private const val SPOT_ID = "train.spotId"
        private const val CONTEXT_ID = "train.contextId"
        private const val BRAND_IDS = "train.brandIds"

        private const val SEARCH_LIMIT = 30
        private const val RECENT_SPOTS = SpotSuggestions.RECENT

        /** A cut shorter than this is a mis-tap, not a segment. */
        const val MIN_SEGMENT_MS = 300L

        /** What the rider is called in their own rider picker. */
        const val MY_NAME = "Me"

        /**
         * A stand-in pubkey for the filmer while validating drafts.
         *
         * The real one is not needed and asking for it would make validation
         * suspend: what matters is that all the filmer's own segments resolve
         * to the *same* rider, so two of theirs overlapping is caught.
         */
        private const val ME = "me"

        fun factory(application: Application, sport: Sport, spotId: String? = null): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    AddTrainViewModel(application, sport, spotId, extras.createSavedStateHandle()) as T
            }
    }
}
