package dev.forgesworn.skative.ui.line

import android.app.Application
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.data.LineSaveProgress
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.ClipTrimmer
import dev.forgesworn.skative.share.LineShare
import dev.forgesworn.skative.share.SharedOut
import dev.forgesworn.skative.share.ShareNames
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime

/** One trick as the line screen draws it. */
data class LineSegmentUi(
    val segment: LineSegment,
    val trickName: String,
    val contextName: String,
    val modifierNames: List<String>,
    val stickerPath: String?,
) {
    val outcome: Outcome get() = segment.outcome
    val isInBag: Boolean get() = segment.claimId != null
}

data class LineUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    val deleted: Boolean = false,
    /** "Delete the line and its clips" is running: the screen stays until it can say how it went. */
    val deleting: Boolean = false,
    /** What a delete could not do, said on the way out; the screen leaves once it has been shown. */
    val deleteReport: String? = null,
    val line: Line? = null,
    val segments: List<LineSegmentUi> = emptyList(),
    val spotName: String? = null,
    val date: String? = null,
    /** The source video, which the whole take is cut from; null when this phone no longer has a way to it. */
    val sourceUri: String? = null,
    val sourceDurationMs: Long = 0,
    val busy: Boolean = false,
    val progress: LineSaveProgress? = null,
    val sharing: Boolean = false,
    val message: String? = null,
    val error: String? = null,
) {
    val trickCount: Int get() = segments.size
    val inBagCount: Int get() = segments.count { it.isInBag }

    /** Tricks that are not claims yet: a save that did not finish. */
    val outstanding: Int get() = segments.count { !it.isInBag }

    /** What "Share the whole take" cuts, or null when it is not on offer. */
    val takeSpan: Lines.Span?
        get() = line?.let { LineShare.span(it.segments, sourceDurationMs.takeIf { d -> d > 0 } ?: Long.MAX_VALUE) }
            ?.takeIf { sourceUri != null }
}

/**
 * One line: the whole take, and each trick of it with where it got to
 * (decisions-v0.2 §25o, §35 session 12).
 */
class LineViewModel(application: Application, private val lineId: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(LineUiState())
    val state: StateFlow<LineUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            container.lines.observeLine(lineId).collect { line ->
                if (line == null) {
                    _state.update {
                        it.copy(loading = false, missing = !it.deleted && !it.deleting && it.deleteReport == null)
                    }
                    return@collect
                }
                refresh(line)
            }
        }
    }

    private suspend fun refresh(line: Line) {
        val book = container.catalogue.catalogue(line.sport)
        val segments = line.segments.map { segment ->
            LineSegmentUi(
                segment = segment,
                trickName = book.trick(segment.trickId)?.name ?: segment.trickId,
                contextName = book.context(segment.contextId)?.name ?: segment.contextId,
                modifierNames = segment.modifierIds.mapNotNull { book.modifier(it)?.name },
                stickerPath = segment.clipId?.let { container.mediaStorage.stickerFile(it) }
                    ?.takeIf { it.exists() }?.absolutePath,
            )
        }
        val source = container.database.sourceVideoDao().byId(line.sourceVideoId)
        _state.update {
            it.copy(
                loading = false,
                missing = false,
                line = line,
                segments = segments,
                spotName = line.spotId?.let { id -> container.spots.spot(id)?.name },
                date = container.database.sessionDao().byId(line.sessionId)?.date,
                sourceUri = source?.contentUri,
                sourceDurationMs = source?.durationMs ?: 0,
            )
        }
    }

    // ---- finishing a save that did not finish ---------------------------------

    /**
     * Cuts the tricks that are still owed.
     *
     * The source video is needed again, and its grant may have lapsed -- a
     * failure the rider is told about rather than a crash, because the answer
     * is not "your line is broken".
     */
    fun finishSaving() {
        val snapshot = _state.value
        val line = snapshot.line ?: return
        val uri = snapshot.sourceUri
        if (uri == null) {
            _state.update { it.copy(error = getApplication<Application>().getString(R.string.line_no_video)) }
            return
        }
        if (snapshot.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                val source = container.database.sourceVideoDao().byId(line.sourceVideoId)
                    ?: error("that video's record is gone")
                val performedAt = container.database.sessionDao().byId(line.sessionId)
                    ?.let { dev.forgesworn.skative.core.SessionGrouper.startOfDay(it.date) }
                    ?: line.createdAt
                container.lineSaver.save(
                    lineId = lineId,
                    sourceUri = Uri.parse(uri),
                    source = source.toDomain(),
                    performedAt = performedAt,
                    onProgress = { progress -> _state.update { it.copy(progress = progress) } },
                )
            }.onSuccess { result ->
                _state.update {
                    it.copy(
                        busy = false,
                        progress = null,
                        error = if (result.failed.isEmpty()) null else "${result.failed.size} still would not save.",
                    )
                }
            }.onFailure { failure ->
                _state.update { it.copy(busy = false, progress = null, error = failure.userMessage(getApplication<Application>(), R.string.line_finish_failed)) }
            }
        }
    }

    // ---- sharing the whole take ---------------------------------------------

    /**
     * Cuts the take -- the first trick's start to the last one's end -- out of
     * the source into `shared-out/` and hands the file to [onReady] for the
     * share sheet. Nothing is published, and nothing in the scrapbook changes.
     */
    fun shareTake(onReady: (File) -> Unit) {
        val snapshot = _state.value
        val line = snapshot.line ?: return
        val uri = snapshot.sourceUri
        val span = snapshot.takeSpan
        if (uri == null || span == null) {
            _state.update { it.copy(error = getApplication<Application>().getString(R.string.line_no_video)) }
            return
        }
        if (snapshot.sharing) return
        _state.update { it.copy(sharing = true, error = null) }
        viewModelScope.launch {
            runCatching {
                val source = container.database.sourceVideoDao().byId(line.sourceVideoId)
                    ?: error("that video's record is gone")
                // The filmer's own turn is on the tricks' clips (all one value for a line).
                val rotation = line.rotation
                    ?: line.segments.firstNotNullOfOrNull { it.clipId }
                        ?.let { container.database.clipDao().byId(it)?.rotation }
                    ?: ClipRotation.NONE
                val out = withContext(Dispatchers.IO) {
                    SharedOut.fileFor(getApplication(), ShareNames.lineFile(LocalDateTime.now()))
                }
                try {
                    ClipTrimmer(getApplication()).trim(
                        sourceUri = Uri.parse(uri),
                        startMs = span.startMs,
                        endMs = span.endMs,
                        output = out,
                        sourceWidth = source.width,
                        sourceHeight = source.height,
                        rotationDegrees = rotation,
                    )
                } catch (failure: Throwable) {
                    withContext(Dispatchers.IO) { out.delete() }
                    throw failure
                }
            }.onSuccess { file ->
                _state.update { it.copy(sharing = false) }
                onReady(file)
            }.onFailure { failure ->
                _state.update {
                    it.copy(
                        sharing = false,
                        error = getApplication<Application>().getString(
                            R.string.line_share_failed,
                            failure.message ?: failure::class.java.simpleName,
                        ),
                    )
                }
            }
        }
    }

    fun shareFailed() = _state.update {
        it.copy(error = getApplication<Application>().getString(R.string.line_no_share_app))
    }

    // ---- deleting -----------------------------------------------------------

    /** Forgets the line and keeps its clips: the default (§25o). */
    fun deleteLineOnly() {
        // Not while "Finish saving" is cutting: the save would be writing
        // claims for a line that is going. The data layer refuses those writes
        // too (review P3-2); this keeps the rider from deleting mid-cut at all.
        if (_state.value.busy) return
        _state.update { it.copy(deleted = true) }
        // The container's scope, not this view model's: setting `deleted`
        // sends the screen back, which tears this view model down.
        container.appScope.launch {
            runCatching { container.lines.delete(lineId) }.onFailure { failure ->
                // The screen has already left, so the state cannot show this;
                // a toast on the main thread is the one place a rider sees it.
                val message = failure.userMessage(getApplication<Application>(), R.string.line_delete_only_failed)
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication<Application>(), message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * "Delete the line and its N clips": every trick's claim goes too, through the one real delete.
     *
     * The work is on the container's scope, so leaving the screen cannot cancel
     * it half way; this waits for the answer, because a claim that could not be
     * withdrawn (logged out) is still in the Bag and the rider is told so before
     * the screen goes. The outbox is kicked inside, once the withdrawals are
     * queued, so they go now rather than at the next poll.
     */
    fun deleteLineAndClips() {
        if (_state.value.deleting || _state.value.busy) return
        _state.update { it.copy(deleting = true, error = null) }
        viewModelScope.launch {
            runCatching {
                container.appScope.async {
                    container.lines.deleteWithClaims(lineId, afterDeletes = { container.outbox.kick() }) { claimId ->
                        container.publisher.deleteClaim(claimId)
                    }
                }.await()
            }.onSuccess { result ->
                _state.update {
                    if (result.keptClaims.isEmpty()) {
                        it.copy(deleting = false, deleted = true)
                    } else {
                        it.copy(
                            deleting = false,
                            deleteReport = getApplication<Application>().resources
                                .getQuantityString(R.plurals.line_delete_kept, result.keptClaims.size, result.keptClaims.size),
                        )
                    }
                }
            }.onFailure { failure ->
                _state.update { it.copy(deleting = false, error = failure.userMessage(getApplication<Application>(), R.string.line_delete_failed)) }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        fun factory(application: Application, lineId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    LineViewModel(application, lineId) as T
            }
    }
}
