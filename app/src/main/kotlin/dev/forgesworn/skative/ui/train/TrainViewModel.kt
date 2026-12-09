package dev.forgesworn.skative.ui.train

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.TrainDetail
import dev.forgesworn.skative.data.TrainSaveProgress
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.OutboxJobType
import dev.forgesworn.skative.social.OutboxState
import dev.forgesworn.skative.social.toJob
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.displayNameFor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** One segment as the train view draws it. */
data class TrainSegmentUi(
    val segment: TrainSegment,
    val riderName: String,
    val trickName: String,
    val contextName: String,
    val modifierNames: List<String>,
    /** The queued or failed job carrying this segment's offer, if there is one. */
    val job: OutboxJob? = null,
) {
    val isMine: Boolean get() = segment.riderPubkey == null

    /** §15's tick: the rider took it, so the filmer's witness has gone out. */
    val isVouched: Boolean get() = segment.state == TrainSegmentState.ACCEPTED

    val hasFailed: Boolean get() = segment.lastError != null || job?.state == OutboxState.FAILED

    val isWorking: Boolean
        get() = job?.state == OutboxState.RUNNING || job?.state == OutboxState.PENDING

    val error: String? get() = segment.lastError ?: job?.lastError?.takeIf { job.state == OutboxState.FAILED }
}

data class TrainUiState(
    val loading: Boolean = true,
    val missing: Boolean = false,
    val deleted: Boolean = false,
    val detail: TrainDetail? = null,
    val segments: List<TrainSegmentUi> = emptyList(),
    val spotName: String? = null,
    val date: String? = null,
    /** The whole-train clip, or the source video when the clip was never cut. */
    val videoPath: String? = null,
    val sourceUri: String? = null,
    val stickerPath: String? = null,
    val busy: Boolean = false,
    val progress: TrainSaveProgress? = null,
    val showingShareSheet: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    /**
     * Whether this identity may publish a train Public (§4).
     *
     * False for a Signet-derived identity whose guardian has not opened it.
     * The publisher refuses too; this is what lets the sheet say so instead of
     * turning a tap into an error.
     */
    val publicAllowed: Boolean = true,
) {
    val riderCount: Int get() = detail?.riderCount ?: 0
    val durationMs: Long get() = detail?.let { it.endMs - it.startMs } ?: 0
    val visibility: Visibility get() = detail?.train?.visibility ?: Visibility.PRIVATE
}

/**
 * One train: the run, who was in it, and where each of their clips got to
 * (decisions-v0.2 §15).
 *
 * The screen plays the whole-train clip rather than the source video, because
 * a photo-picker grant stops resolving once the picker session ends -- the
 * source is only the fallback for a train saved before its overview clip could
 * be cut.
 */
class TrainViewModel(application: Application, private val trainId: String) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(TrainUiState())
    val state: StateFlow<TrainUiState> = _state.asStateFlow()

    init {
        // §4: Public is off for a Signet-derived identity until the guardian
        // opens it, and the sheet greys the option out rather than letting the
        // tap turn into an error.
        viewModelScope.launch {
            container.feedGate.publicSharing.collect { allowed ->
                _state.update { it.copy(publicAllowed = allowed) }
            }
        }
        viewModelScope.launch {
            container.trains.observeTrain(trainId)
                .combine(container.friends.observeFriends()) { detail, friends -> detail to friends }
                .collect { (detail, friends) ->
                if (detail == null) {
                    _state.update { it.copy(loading = false, missing = !it.deleted) }
                    return@collect
                }
                refresh(detail, friends)
            }
        }
        viewModelScope.launch {
            container.database.outboxDao().observeAll(OUTBOX_WINDOW).collect { rows ->
                val jobs = rows.map { it.toJob() }
                    .filter { it.type == OutboxJobType.OFFER_CLIP }
                _state.update { current ->
                    current.copy(
                        segments = current.segments.map { ui ->
                            ui.copy(job = jobs.firstOrNull { it.claimId == ui.segment.id })
                        },
                    )
                }
            }
        }
    }

    private suspend fun refresh(detail: TrainDetail, friends: List<Friend>) {
        val book = container.catalogue.catalogue(detail.train.sport)
        val segments = detail.segments.map { segment ->
            TrainSegmentUi(
                segment = segment,
                riderName = segment.riderPubkey?.let { displayNameFor(it, friends) }
                    ?: AddTrainViewModel.MY_NAME,
                trickName = book.trick(segment.trickId)?.name ?: segment.trickId,
                contextName = book.context(segment.contextId)?.name ?: segment.contextId,
                modifierNames = segment.modifierIds.mapNotNull { book.modifier(it)?.name },
            )
        }
        val clip = detail.train.clipId?.let { container.database.clipDao().byId(it) }
        val source = container.database.sourceVideoDao().byId(detail.train.sourceVideoId)
        _state.update { current ->
            current.copy(
                loading = false,
                missing = false,
                detail = detail,
                segments = segments.map { ui -> ui.copy(job = current.segments.firstOrNull { it.segment.id == ui.segment.id }?.job) },
                spotName = detail.train.spotId?.let { container.spots.spot(it)?.name },
                date = container.database.sessionDao().byId(detail.train.sessionId)?.date,
                videoPath = clip?.filePath,
                sourceUri = source?.contentUri,
                stickerPath = detail.train.clipId?.let { container.mediaStorage.stickerFile(it).absolutePath },
            )
        }
    }

    // ---- per segment -------------------------------------------------------

    /**
     * Does whatever this segment is still owed.
     *
     * Two quite different failures wear the same button. A trim or a claim that
     * failed left a `lastError` on the row and needs the source video again; an
     * offer that failed is a queued job the outbox gave up on, and only needs
     * putting back in the queue. The rider does not care which, so one Retry
     * tries both in the order that can work.
     */
    fun retry(segmentId: String) {
        val snapshot = _state.value
        val ui = snapshot.segments.firstOrNull { it.segment.id == segmentId } ?: return
        val failedJob = ui.job?.takeIf { it.state == OutboxState.FAILED }
        if (failedJob != null) {
            container.outbox.retry(failedJob.id)
            _state.update { it.copy(message = "Trying that offer again.") }
            return
        }
        rerunSave()
    }

    /**
     * Sends the offer again, replacing the one already out there.
     *
     * The same offer id: kind 30583 is addressable, so a second one with the
     * same `d` replaces the first rather than putting two of the same clip in
     * the rider's inbox.
     */
    fun resendOffer(segmentId: String) {
        val snapshot = _state.value
        val detail = snapshot.detail ?: return
        val ui = snapshot.segments.firstOrNull { it.segment.id == segmentId } ?: return
        val rider = ui.segment.riderPubkey ?: return
        val offerId = ui.segment.offerId
        if (offerId == null || ui.segment.clipId == null) {
            rerunSave()
            return
        }
        viewModelScope.launch {
            runCatching {
                val book = container.catalogue.catalogue(detail.train.sport)
                container.publisher.offerClip(
                    segmentId = segmentId,
                    offerId = offerId,
                    riderPubkey = rider,
                    label = ClaimLabel.build(
                        book,
                        ui.segment.trickId,
                        ui.segment.contextId,
                        ui.segment.modifierIds,
                    ),
                    performed = snapshot.date,
                )
                container.outbox.kick()
            }.onSuccess {
                _state.update { it.copy(message = "Offer queued again for ${ui.riderName}.") }
            }.onFailure { failure -> _state.update { it.copy(error = failure.message) } }
        }
    }

    /**
     * Re-runs the save plan for whatever is still outstanding.
     *
     * The source video is needed again for a trim, and its photo-picker grant
     * may have lapsed -- that is a failure the rider is told about rather than
     * a crash, because the answer is "pick the video again", not "your train is
     * broken".
     */
    private fun rerunSave() {
        val snapshot = _state.value
        val detail = snapshot.detail ?: return
        val uri = snapshot.sourceUri
        if (uri == null) {
            _state.update {
                it.copy(error = "The original video is no longer on this phone, so that segment cannot be cut again.")
            }
            return
        }
        if (snapshot.busy) return
        _state.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                val source = container.database.sourceVideoDao().byId(detail.train.sourceVideoId)
                    ?: error("that video's record is gone")
                val performedAt = container.database.sessionDao().byId(detail.train.sessionId)
                    ?.let { dev.forgesworn.skative.core.SessionGrouper.startOfDay(it.date) }
                    ?: detail.train.createdAt
                val names = snapshot.segments.mapNotNull { ui ->
                    ui.segment.riderPubkey?.let { it.lowercase() to ui.riderName }
                }.toMap()
                container.trainSaver.save(
                    trainId = trainId,
                    sourceUri = Uri.parse(uri),
                    source = source.toDomain(),
                    me = container.signers.requirePubkey(),
                    performedAt = performedAt,
                    riderNames = names,
                    onProgress = { progress -> _state.update { it.copy(progress = progress) } },
                )
            }.onSuccess { result ->
                _state.update {
                    it.copy(
                        busy = false,
                        progress = null,
                        message = if (result.failed.isEmpty()) {
                            "Done."
                        } else {
                            "${result.failed.size} still would not save."
                        },
                    )
                }
            }.onFailure { failure ->
                _state.update { it.copy(busy = false, progress = null, error = failure.message) }
            }
        }
    }

    // ---- the whole train ---------------------------------------------------

    fun openShareSheet(open: Boolean) = _state.update { it.copy(showingShareSheet = open) }

    fun publish(visibility: Visibility) {
        val detail = _state.value.detail ?: return
        if (detail.train.clipId == null) {
            _state.update { it.copy(showingShareSheet = false, error = "There is no train clip to share yet.") }
            return
        }
        val wasPublic = detail.train.visibility == Visibility.PUBLIC
        viewModelScope.launch {
            runCatching {
                container.publisher.publishTrain(trainId, visibility)
                container.outbox.kick()
            }.onSuccess {
                _state.update {
                    it.copy(
                        showingShareSheet = false,
                        message = when (visibility) {
                            // "Kept to this phone." was a lie for a train that
                            // had already gone out: nothing was withdrawn and
                            // nothing was even queued. Now something is, and
                            // the line says which of the two happened (§9).
                            Visibility.PRIVATE -> if (wasPublic) {
                                "Back to private. Skative asked the relays to drop the copy they have."
                            } else {
                                "Kept to this phone."
                            }
                            Visibility.FRIENDS -> "Queued for your friends, encrypted."
                            Visibility.PUBLIC -> "Queued. Only riders who accepted are named on it."
                        },
                    )
                }
            }.onFailure { failure ->
                _state.update { it.copy(showingShareSheet = false, error = failure.message) }
            }
        }
    }

    /**
     * Forgets the train.
     *
     * The claims its own segments became stay: they are the rider's, and they
     * were landed whether or not anybody keeps the filmer's notes about the
     * afternoon.
     */
    fun delete() {
        // The container's scope, not this view model's: setting `deleted`
        // sends the screen back, which tears this view model down -- and used
        // to cancel the delete before the DAO ran it, leaving a train that was
        // gone from the screen and still in the bag.
        container.appScope.launch {
            runCatching { container.publisher.deleteTrain(trainId) }
                .onSuccess {
                    _state.update { state -> state.copy(deleted = true) }
                    container.outbox.kick()
                }
                .onFailure { _state.update { state -> state.copy(deleted = false, error = it.message) } }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null, error = null) }

    companion object {
        private const val OUTBOX_WINDOW = 100

        fun factory(application: Application, trainId: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TrainViewModel(application, trainId) as T
            }
    }
}
