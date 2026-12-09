package dev.forgesworn.skative.ui.line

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
import dev.forgesworn.skative.core.CatalogueSearch
import dev.forgesworn.skative.core.Context as TrickContext
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.core.Modifier as TrickModifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.LineSaveProgress
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.VideoImporter
import dev.forgesworn.skative.ui.FormDraft
import dev.forgesworn.skative.ui.common.userMessage
import dev.forgesworn.skative.ui.import.RollShelfItem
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

/** The two steps of tagging a line: pick the take, then mark and tag the tricks. */
enum class AddLineStep { PICK, MARK }

/** One trick as the editor holds it, before anything has been cut. */
data class LineDraft(
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val trickId: String? = null,
    val trickName: String = "",
    /** Each trick has its own obstacle: down the stairs, then the rail at the bottom. */
    val contextId: String? = null,
    val modifierIds: Set<String> = emptySet(),
    val outcome: Outcome = Outcome.LANDED,
) {
    val isComplete: Boolean get() = trickId != null && contextId != null && endMs > startMs
}

data class AddLineUiState(
    val sport: Sport,
    val step: AddLineStep = AddLineStep.PICK,
    val busy: Boolean = false,
    val sourceUri: Uri? = null,
    val source: SourceVideo? = null,
    val filmstrip: List<Bitmap> = emptyList(),
    val rotation: Int = ClipRotation.NONE,
    val rolls: List<RollShelfItem> = emptyList(),
    val playheadMs: Long = 0,
    // Where and when, asked once for the whole take.
    val spotName: String = "",
    val spotId: String? = null,
    val spotSuggestions: List<SpotSuggestion> = emptyList(),
    val spotHasLocation: Boolean = false,
    val performedAt: Long = System.currentTimeMillis(),
    // The tricks, in time order.
    val segments: List<LineDraft> = emptyList(),
    /** The trick whose trim handles are showing. */
    val selectedId: String? = null,
    /** The trick the tag sheet is open on. */
    val editing: LineDraft? = null,
    val contexts: List<TrickContext> = emptyList(),
    val trickQuery: String = "",
    val trickResults: List<Trick> = emptyList(),
    val modifierGroups: List<Pair<ModifierGroup, List<TrickModifier>>> = emptyList(),
    val faults: List<Lines.Fault> = emptyList(),
    // Saving.
    val saving: Boolean = false,
    val progress: LineSaveProgress? = null,
    val error: String? = null,
    val savedLineId: String? = null,
) {
    val durationMs: Long get() = source?.durationMs ?: 0

    val turnedSourceSize: Pair<Int, Int>?
        get() = source?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { MediaGeometry.orientedSize(it.width, it.height, rotation) }

    val selectedIndex: Int get() = segments.indexOfFirst { it.id == selectedId }

    /** The marks as the line's own rules read them. */
    private fun asSegments(): List<LineSegment> = segments.mapIndexed { index, draft ->
        LineSegment(
            id = draft.id,
            index = index,
            startMs = draft.startMs,
            endMs = draft.endMs,
            trickId = draft.trickId.orEmpty(),
            contextId = draft.contextId.orEmpty(),
        )
    }

    fun spans(): List<Lines.Span> = segments.map { Lines.Span(it.startMs, it.endMs) }

    /** At least two tricks, each tagged, and the marks make sense. */
    val canSave: Boolean
        get() = sourceUri != null &&
            segments.all { it.isComplete } &&
            Lines.canSave(asSegments(), durationMs)

    fun validate(): List<Lines.Fault> = Lines.validate(asSegments(), durationMs)
}

/**
 * Tagging a line: pick the take once, say where, then add each trick in turn
 * and tag it (decisions-v0.2 §25o, §35 session 12).
 *
 * A train's cousin with one rider. The sport, the spot and the date are asked
 * once; per trick it is the trick, the modifiers, the outcome and the obstacle,
 * which changes along a line.
 */
class AddLineViewModel(
    application: Application,
    private val sport: Sport,
    handle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val importer = VideoImporter(application)
    private val frames = FrameExtractor(application)

    private val draft = FormDraft(handle)

    private val _state = MutableStateFlow(
        AddLineUiState(
            sport = sport,
            spotName = draft.text(SPOT_NAME),
            spotId = draft.choice(SPOT_ID),
        ),
    )
    val state: StateFlow<AddLineUiState> = _state.asStateFlow()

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
                    trickResults = CatalogueSearch.tricks(book, "", limit = SEARCH_LIMIT),
                    modifierGroups = CatalogueSearch.modifiersByGroup(book),
                )
            }
        }
        viewModelScope.launch {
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
            container.spots.observeSpots().collect { spots ->
                allSpots = spots
                refreshSuggestions()
            }
        }
        viewModelScope.launch {
            container.scrapbook.observeAllClaims().collect { claims ->
                recentSpotIds = claims.sortedByDescending { it.claim.performedAt }
                    .mapNotNull { it.claim.spotId }
                    .distinct()
                    .take(SpotSuggestions.RECENT)
                refreshSuggestions()
            }
        }
        viewModelScope.launch { _state.collect(::remember) }
    }

    private fun remember(state: AddLineUiState) {
        draft.put(SPOT_NAME, state.spotName)
        draft.putChoice(SPOT_ID, state.spotId)
    }

    // --- step 1: pick -------------------------------------------------------

    fun onVideoPicked(uri: Uri) {
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { importer.import(uri) }
                .onSuccess { source -> start(uri, source) }
                .onFailure { failure -> _state.update { it.copy(busy = false, error = failure.readable()) } }
        }
    }

    /** A take or a kept roll off the shelf (§25m): already a source video, so nothing to import. */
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
            start(uri, source)
        }
    }

    private fun start(uri: Uri, source: SourceVideo) {
        _state.update {
            it.copy(
                busy = false,
                step = AddLineStep.MARK,
                sourceUri = uri,
                source = source,
                playheadMs = 0,
                // A new source is a new argument about which way is up, and
                // about where its tricks are: nothing carries over.
                rotation = ClipRotation.NONE,
                segments = emptyList(),
                selectedId = null,
                editing = null,
                faults = emptyList(),
                error = null,
                performedAt = SessionGrouper.captureTimeOf(source.capturedAt, System.currentTimeMillis()),
            )
        }
        loadFilmstrip()
    }

    fun onStepSelected(step: AddLineStep) {
        if (step == AddLineStep.PICK || _state.value.sourceUri != null) _state.update { it.copy(step = step) }
    }

    fun onRotateClicked() {
        _state.update { it.copy(rotation = ClipRotation.next(it.rotation)) }
        loadFilmstrip()
    }

    // --- where and when -------------------------------------------------------

    fun onSpotNameChanged(name: String) {
        _state.update { it.copy(spotName = name, spotId = null) }
        refreshSuggestions()
    }

    fun onSpotPicked(suggestion: SpotSuggestion) =
        _state.update { it.copy(spotId = suggestion.id, spotName = suggestion.name, spotSuggestions = emptyList()) }

    fun onKeepSpotAsNew() = _state.update { it.copy(spotId = null, spotSuggestions = emptyList()) }

    fun onSpotLocationPermission(granted: Boolean) {
        if (!granted) return
        viewModelScope.launch {
            here = dev.forgesworn.skative.ui.spots.CoarseLocation.geohash(getApplication())
            _state.update { it.copy(spotHasLocation = here != null) }
            refreshSuggestions()
        }
    }

    fun onPerformedAtChanged(timestamp: Long) = _state.update { it.copy(performedAt = timestamp) }

    // --- the tricks ---------------------------------------------------------

    fun onPlayheadMoved(ms: Long) = _state.update { it.copy(playheadMs = ms.coerceIn(0, it.durationMs)) }

    /**
     * "Add the next trick": a segment from where the last one ended, three
     * seconds long, which the rider then fits with the handles. It starts on
     * the obstacle the last trick was on, because a line mostly stays on one
     * thing for a while.
     */
    fun addNext() {
        val snapshot = _state.value
        val segments = snapshot.segments
        val span = Lines.nextSpan(
            segments.map { LineSegment(it.id, 0, it.startMs, it.endMs, "", "") },
            snapshot.durationMs,
        )
        if (span == null) {
            _state.update { it.copy(error = getApplication<Application>().getString(R.string.line_no_room)) }
            return
        }
        val next = LineDraft(
            id = UUID.randomUUID().toString(),
            startMs = span.startMs,
            endMs = span.endMs,
            contextId = segments.lastOrNull()?.contextId,
        )
        _state.update { current ->
            current.copy(segments = current.segments + next, selectedId = next.id, error = null).withFaults()
        }
    }

    fun select(id: String) = _state.update { it.copy(selectedId = id) }

    /**
     * A trim handle was dragged. [LineMarks] floors it and keeps it inside the
     * room between the neighbours, so the marks always stay valid.
     */
    fun onSelectedRangeChanged(startMs: Long, endMs: Long) = _state.update { current ->
        val index = current.selectedIndex
        if (index < 0) return@update current
        val span = LineMarks.moved(current.spans(), index, startMs, endMs, current.durationMs)
        val updated = current.segments.toMutableList()
        updated[index] = updated[index].copy(startMs = span.startMs, endMs = span.endMs)
        current.copy(segments = updated).withFaults()
    }

    fun editSegment(id: String) = _state.update { current ->
        val target = current.segments.firstOrNull { it.id == id }
        current.copy(editing = target, selectedId = id, trickQuery = target?.trickName.orEmpty())
    }

    fun closeEditor() = _state.update { it.copy(editing = null) }

    fun deleteSegment(id: String) = _state.update { current ->
        val remaining = current.segments.filterNot { it.id == id }
        current.copy(
            segments = remaining,
            editing = null,
            selectedId = if (current.selectedId == id) remaining.lastOrNull()?.id else current.selectedId,
        ).withFaults()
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

    fun onContextSelected(contextId: String) = updateEditing { it.copy(contextId = contextId) }

    fun onModifierToggled(modifierId: String) = updateEditing { draft ->
        draft.copy(
            modifierIds = if (modifierId in draft.modifierIds) draft.modifierIds - modifierId else draft.modifierIds + modifierId,
        )
    }

    fun onOutcomeChanged(outcome: Outcome) = updateEditing { it.copy(outcome = outcome) }

    fun dismissError() = _state.update { it.copy(error = null) }

    // --- save ---------------------------------------------------------------

    /**
     * Writes the line and every trick, then does the cutting.
     *
     * The rows land before the first trim on purpose, like a train's: a save
     * that dies half way through leaves a line the rider can open and finish,
     * not a folder of clips and no record of what they were for.
     */
    fun save() {
        val snapshot = _state.value
        if (!snapshot.canSave || snapshot.saving) return
        val uri = snapshot.sourceUri ?: return
        val source = snapshot.source ?: return
        _state.update { it.copy(saving = true, error = null) }

        viewModelScope.launch {
            runCatching {
                val typedSpot = snapshot.spotName.trim().takeIf { it.isNotEmpty() }
                val spotId = container.scrapbook.spotIdFor(snapshot.spotId, typedSpot, here)
                val spotName = typedSpot ?: spotId?.let { container.spots.spot(it)?.name }
                val sessionId = container.scrapbook.sessionFor(snapshot.performedAt, spotName, spotId)
                val lineId = UUID.randomUUID().toString()
                val line = Line(
                    id = lineId,
                    sport = sport,
                    sourceVideoId = source.id,
                    spotId = spotId,
                    sessionId = sessionId,
                    createdAt = System.currentTimeMillis(),
                    segments = snapshot.segments.mapIndexed { index, draft ->
                        LineSegment(
                            id = draft.id,
                            index = index,
                            startMs = draft.startMs,
                            endMs = draft.endMs,
                            trickId = requireNotNull(draft.trickId),
                            contextId = requireNotNull(draft.contextId),
                            modifierIds = draft.modifierIds.toList().sorted(),
                            outcome = draft.outcome,
                        )
                    },
                    rotation = snapshot.rotation,
                )
                // The row the line names is the one the clips will be filed
                // under: the same video imported before has one already.
                val cutFrom = container.lines.save(line, source)
                container.lineSaver.save(
                    lineId = lineId,
                    sourceUri = uri,
                    source = cutFrom,
                    performedAt = snapshot.performedAt,
                    rotationDegrees = snapshot.rotation,
                    onProgress = { progress -> _state.update { it.copy(progress = progress) } },
                )
                lineId
            }.onSuccess { lineId ->
                // Any trick that failed is on the line screen with a Retry:
                // the line exists either way.
                _state.update { it.copy(saving = false, savedLineId = lineId) }
            }.onFailure { failure ->
                _state.update { it.copy(saving = false, progress = null, error = failure.readable()) }
            }
        }
    }

    // --- helpers ------------------------------------------------------------

    private fun updateEditing(change: (LineDraft) -> LineDraft) = _state.update { current ->
        val editing = current.editing ?: return@update current
        val updated = change(editing)
        current.copy(
            editing = updated,
            segments = current.segments.map { if (it.id == updated.id) updated else it },
        ).withFaults()
    }

    private fun AddLineUiState.withFaults(): AddLineUiState = copy(faults = validate())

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
                    withDistance = false,
                ),
            )
        }
    }

    private fun Throwable.readable(): String = userMessage(getApplication<Application>(), R.string.line_add_failed)

    companion object {
        private const val SPOT_NAME = "line.spotName"
        private const val SPOT_ID = "line.spotId"
        private const val SEARCH_LIMIT = 30

        fun factory(application: Application, sport: Sport): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    AddLineViewModel(application, sport, extras.createSavedStateHandle()) as T
            }
    }
}
