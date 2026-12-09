package dev.forgesworn.skative.ui.tutorial

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TutorialVariantDefault
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.VideoImporter
import dev.forgesworn.skative.ui.import.RollShelfItem
import dev.forgesworn.skative.ui.trick.TutorialOptionUi
import dev.forgesworn.skative.ui.trick.TutorialUploads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The steps of the upload flow, in order (the plan's UI list: pick, trim, then the tag, title and share together). */
enum class AddTutorialStep { PICK, TRIM, DETAILS }

data class AddTutorialUiState(
    val sport: Sport,
    val trickId: String,
    val trickName: String = "",
    val step: AddTutorialStep = AddTutorialStep.PICK,
    val busy: Boolean = false,
    val sourceUri: Uri? = null,
    val source: SourceVideo? = null,
    val filmstrip: List<Bitmap> = emptyList(),
    /** The filmer's own quarter turn, on top of whatever the file claims (as the clip flow has it). */
    val rotation: Int = ClipRotation.NONE,
    val rolls: List<RollShelfItem> = emptyList(),
    val playheadMs: Long = 0,
    val cut: TutorialTrim.Cut? = null,
    val contexts: List<TutorialOptionUi> = emptyList(),
    val modifiers: List<TutorialOptionUi> = emptyList(),
    /** Null for a trick that lists no context. */
    val contextId: String? = null,
    val modifierIds: Set<String> = emptySet(),
    val title: String = "",
    /** The title was asked for and left empty: "Give it a title." */
    val titleMissing: Boolean = false,
    val shared: Boolean = false,
    val notForU18: Boolean = false,
    val saving: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null,
    val savedId: String? = null,
) {
    val durationMs: Long get() = source?.durationMs ?: 0

    /** The source as the filmer has turned it: what the preview and the cut are shaped like. */
    val turnedSourceSize: Pair<Int, Int>?
        get() = source?.takeIf { it.width > 0 && it.height > 0 }
            ?.let { MediaGeometry.orientedSize(it.width, it.height, rotation) }

    /** The cut is long enough to keep and inside the cap: the trim step may go on. */
    val canContinue: Boolean
        get() = cut != null && cut.lengthMs > 0 && cut.lengthMs <= TutorialUploads.MAX_LENGTH_MS

    /** The plan's "Tutorials can be up to 3 minutes" line: the bar stopped a handle at the cap. */
    val showsCapNotice: Boolean get() = cut?.capped == true
}

/**
 * Uploading a video as a tutorial (§29a): pick it, trim it to at most three
 * minutes, then tag it (the trick is fixed by the page the rider came from),
 * title it and choose whether to share it. Saving cuts and transcodes it into
 * the rider's tutorials and, if shared, queues the send.
 */
class AddTutorialViewModel(
    application: Application,
    private val sport: Sport,
    private val trickId: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val importer = VideoImporter(application)
    private val frames = FrameExtractor(application)

    private val _state = MutableStateFlow(AddTutorialUiState(sport = sport, trickId = trickId))
    val state: StateFlow<AddTutorialUiState> = _state.asStateFlow()

    private var filmstripJob: Job? = null

    init {
        viewModelScope.launch {
            val book = container.catalogue.catalogue(sport)
            val trick = book.trick(trickId)
            val contexts = trick?.contexts.orEmpty()
            val claims = container.scrapbook.observeClaims(sport).first()
            _state.update {
                it.copy(
                    trickName = trick?.name ?: trickId,
                    contexts = contexts.map { c -> TutorialOptionUi(c, book.context(c)?.name ?: c) },
                    modifiers = book.modifiers.map { m -> TutorialOptionUi(m.id, m.name) },
                    contextId = TutorialVariantDefault.context(
                        contexts,
                        claims.filter { c -> c.claim.trickId == trickId }.map { c -> c.claim.contextId },
                    ),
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
    }

    // --- step 1: pick -------------------------------------------------------

    fun onVideoPicked(uri: Uri) {
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching { importer.import(uri) }
                .onSuccess { source -> start(uri, source) }
                .onFailure { failure ->
                    _state.update { it.copy(busy = false, error = failure.message ?: getApplication<Application>().getString(R.string.share_failed)) }
                }
        }
    }

    /** A take or a kept roll off the shelf: already a source video, so nothing to import. */
    fun onRollPicked(item: RollShelfItem) {
        val source = item.source
        val uri = source.contentUri?.let(Uri::parse)
        viewModelScope.launch {
            val there = uri != null && withContext(Dispatchers.IO) { container.rollLibrary.stillThere(source.contentUri) }
            if (uri == null || !there || source.durationMs <= 0) {
                _state.update { it.copy(error = getApplication<Application>().getString(R.string.roll_missing)) }
                return@launch
            }
            start(uri, source)
        }
    }

    private fun start(uri: Uri, source: SourceVideo) {
        _state.update {
            it.copy(
                busy = false,
                step = AddTutorialStep.TRIM,
                sourceUri = uri,
                source = source,
                playheadMs = 0,
                // A new source is a new argument about which way is up.
                rotation = ClipRotation.NONE,
                cut = TutorialTrim.opening(source.durationMs),
                error = null,
            )
        }
        loadFilmstrip()
    }

    fun onStepSelected(step: AddTutorialStep) {
        if (step == AddTutorialStep.PICK || _state.value.sourceUri != null) _state.update { it.copy(step = step) }
    }

    // --- step 2: trim -------------------------------------------------------

    fun onRotateClicked() {
        _state.update { it.copy(rotation = ClipRotation.next(it.rotation)) }
        loadFilmstrip()
    }

    fun onPlayheadMoved(ms: Long) = _state.update { it.copy(playheadMs = ms.coerceIn(0, it.durationMs)) }

    /** A trim handle was dragged: floored by the shared bar rule and stopped at the 3 minute cap. */
    fun onRangeChanged(startMs: Long, endMs: Long) {
        _state.update { current ->
            val cut = current.cut ?: return@update current
            current.copy(cut = TutorialTrim.moved(cut, startMs, endMs, current.durationMs))
        }
    }

    // --- step 3: tag, title, share -------------------------------------------

    fun onContextSelected(id: String) = _state.update { it.copy(contextId = id) }

    fun onModifierToggled(id: String) =
        _state.update { it.copy(modifierIds = if (id in it.modifierIds) it.modifierIds - id else it.modifierIds + id) }

    fun onTitleChanged(title: String) = _state.update { it.copy(title = title, titleMissing = false) }

    fun onSharedChanged(shared: Boolean) = _state.update { it.copy(shared = shared) }

    fun onNotForU18Changed(value: Boolean) = _state.update { it.copy(notForU18 = value) }

    fun dismissError() = _state.update { it.copy(error = null) }

    fun save() {
        val snapshot = _state.value
        val uri = snapshot.sourceUri ?: return
        val source = snapshot.source ?: return
        val cut = snapshot.cut ?: return
        if (snapshot.saving) return
        if (snapshot.title.isBlank()) {
            _state.update { it.copy(titleMissing = true) }
            return
        }
        _state.update { it.copy(saving = true, progress = 0f, error = null) }
        viewModelScope.launch {
            val result = runCatching {
                container.tutorialVideos.saveUpload(
                    sourceUri = uri,
                    startMs = cut.startMs,
                    endMs = cut.endMs,
                    rotationDegrees = snapshot.rotation,
                    sourceWidth = source.width,
                    sourceHeight = source.height,
                    sport = sport,
                    trickId = trickId,
                    contextId = snapshot.contextId,
                    modifierIds = snapshot.modifierIds.sorted(),
                    title = snapshot.title,
                    shared = snapshot.shared,
                    // The box is only offered when sharing, so only a share carries it.
                    notForU18 = snapshot.shared && snapshot.notForU18,
                    onProgress = { fraction -> _state.update { it.copy(progress = fraction) } },
                )
            }
            when (val outcome = TutorialUploads.outcome(result)) {
                is TutorialUploads.SaveOutcome.Saved -> _state.update { it.copy(saving = false, savedId = outcome.id) }
                is TutorialUploads.SaveOutcome.Refused -> {
                    val line = getApplication<Application>().getString(outcome.problem.message)
                    _state.update { it.copy(saving = false, error = line) }
                }
            }
        }
    }

    private fun loadFilmstrip() {
        val snapshot = _state.value
        val uri = snapshot.sourceUri ?: return
        filmstripJob?.cancel()
        filmstripJob = viewModelScope.launch {
            val strip = runCatching {
                frames.filmstrip(uri, 0, snapshot.durationMs, FrameExtractor.DEFAULT_FILMSTRIP_FRAMES, rotationDegrees = snapshot.rotation)
            }.getOrDefault(emptyList())
            _state.update { it.copy(filmstrip = strip) }
        }
    }

    companion object {
        fun factory(application: Application, sport: Sport, trickId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AddTutorialViewModel(application, sport, trickId) as T
            }
    }
}
