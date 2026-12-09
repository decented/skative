package dev.forgesworn.skative.ui.tutorial

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TutorialWorkedGate
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.protocol.FilterItem
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.UploadedTutorialItem
import dev.forgesworn.skative.ui.clip.ReportedLine
import dev.forgesworn.skative.ui.clip.ReportedLines
import dev.forgesworn.skative.ui.common.ClipFlag
import dev.forgesworn.skative.ui.common.FlagLine
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.ui.player.PlayerVideo
import dev.forgesworn.skative.ui.trick.TutorialOptionUi
import dev.forgesworn.skative.ui.trick.TutorialUploads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the tutorial player shows (§29a): the video, whose it is, and the sheet for it. */
data class TutorialVideoUiState(
    val loading: Boolean = true,
    /** The tutorial was deleted, withdrawn or its sender is no longer a friend. */
    val gone: Boolean = false,
    val item: UploadedTutorialItem? = null,
    /** The friend who made it; the rider's own name is not needed. */
    val authorName: String = "",
    /** The variant, as a clip's label reads. */
    val variantLabel: String = "",
    /** The report filter's verdict, with the version of the item it judged; null until the first. */
    val judgement: TutorialJudgement? = null,
    /** A friend's, once fetched (or found in the cache). */
    val localPath: String? = null,
    /** The blob [localPath] is a copy of: the fetched one, or the row's when the cache gave it. */
    val localHash: String? = null,
    val fetchPercent: Int? = null,
    val fetchError: String? = null,
    /** "It worked for me" is offered: not own, and the rider has landed this trick. */
    val canMarkWorked: Boolean = false,
    /** "Worked for Sam, Alex", on the rider's own tutorial. */
    val workedBy: String? = null,
    val reportedLines: List<ReportedLine> = emptyList(),
    /** The reports behind [reportedLines], which "Ask for a second look" answers. */
    val reportsAbout: List<ReportSeenEntity> = emptyList(),
    val secondLookAsked: Boolean = false,
    val jobs: List<OutboxJob> = emptyList(),
    val contexts: List<TutorialOptionUi> = emptyList(),
    val modifiers: List<TutorialOptionUi> = emptyList(),
    val message: String? = null,
) {
    /**
     * The verdict on the item as it is now; null until the filter has judged this version of it, and nothing plays
     * before then. A friend's edit that changes what the filter reads (ticking "Not for under-18s") lands on the
     * item at once, and the verdict on the old version must not show it uncovered while the new one is judged.
     */
    val verdict: Verdict? get() = item?.let { now -> judgement?.takeIf { it.item == ReportItems.filterItem(now) }?.verdict }

    /** The item is in and the filter has judged it: the page may draw the video, or its cover. */
    val judged: Boolean get() = verdict != null

    val flag: ClipFlag? get() = item?.let { tutorial -> verdict?.let { TutorialUploads.flagFor(tutorial, it) } }

    /** What the page has to play: the rider's own file, a fetched copy, or the gate that fetches it. */
    val video: PlayerVideo
        get() {
            val tutorial = item ?: return PlayerVideo.None
            if (verdict == null) return PlayerVideo.None
            if (tutorial.isOwn) return tutorial.filePath?.let { PlayerVideo.Local(it) } ?: PlayerVideo.None
            return localPath?.let { PlayerVideo.Local(it) }
                ?: PlayerVideo.Fetchable(tutorial.address, encrypted = true, progressPercent = fetchPercent, error = fetchError)
        }

    val jobLine: TutorialJobLine get() = TutorialJobLine.of(jobs)
}

/** What the report filter said about [item], one version of a tutorial. */
data class TutorialJudgement(val item: FilterItem, val verdict: Verdict)

/** Consent names one author, tutorial and video; a re-share never inherits it. */
internal data class TutorialDownloadConsent(val author: String, val id: String, val blobHash: String) {
    enum class Decision { WAIT, CONSUME, DOWNLOAD }

    fun decide(state: TutorialVideoUiState, covered: Boolean, consumed: Boolean): Decision {
        if (consumed) return Decision.CONSUME
        if (state.loading) return Decision.WAIT
        val row = state.item ?: return Decision.CONSUME
        if (row.isOwn || !row.authorPubkey.equals(author, ignoreCase = true) || row.id != id || row.blobHash != blobHash) return Decision.CONSUME
        if (!state.judged || covered) return Decision.WAIT
        return if (state.localPath != null || state.fetchPercent != null) Decision.CONSUME else Decision.DOWNLOAD
    }
}

/** The exact filter decision and video a tap saw, checked again against fresh policy before downloading. */
internal data class TutorialFetchGate(
    val author: String,
    val id: String,
    val blobHash: String,
    val judgement: TutorialJudgement,
    val revealed: Boolean,
) {
    fun allows(current: TutorialVideoUiState, freshVerdict: Verdict, dependant: Boolean): Boolean {
        val row = current.item ?: return false
        return !row.isOwn && row.authorPubkey.equals(author, ignoreCase = true) && row.id == id && row.blobHash == blobHash &&
            current.judgement == judgement && ReportItems.filterItem(row) == judgement.item && freshVerdict == judgement.verdict &&
            (!FlagLine.covers(freshVerdict) || (revealed && FlagLine.canShow(freshVerdict, dependant)))
    }

    companion object {
        fun of(state: TutorialVideoUiState, revealed: Boolean): TutorialFetchGate? {
            val row = state.item ?: return null
            val judgement = state.judgement?.takeIf { state.judged } ?: return null
            val hash = row.blobHash ?: return null
            return TutorialFetchGate(row.authorPubkey, row.id, hash, judgement, revealed)
        }
    }
}

/** The lines the player says when something it asked for did not happen, pure so they can be tested. */
internal object TutorialPlayerActions {
    /**
     * Runs [action]; null when it went through, else [fallback], the line to show. Cancelling the scope is not a
     * failure and is passed on.
     */
    suspend fun failureLine(fallback: String, action: suspend () -> Unit): String? =
        try {
            action()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            fallback
        }

    /**
     * What a fetch that threw says: the repository's own words ("That tutorial changed while it downloaded. Try
     * again.", "That tutorial is gone."), else [fallback].
     */
    fun fetchLine(failure: Throwable, fallback: String): String = when (failure.message) {
        "That tutorial changed while it downloaded. Try again.", "That tutorial is gone." -> failure.message!!
        else -> fallback
    }

    /**
     * The fetched copy the page plays once a received item has changed: [cached], what the cache holds for the
     * video the row names now, or else a path a fetch set while the cache was being asked ([current] is no longer
     * [asked]), and only while the blob that fetch got ([currentHash]) is the one the row names ([rowHash]). A path
     * from before the change is dropped, since it may be the old video's, and so is a fetch of the old video that
     * landed meanwhile.
     */
    fun localPathAfter(asked: String?, current: String?, currentHash: String?, rowHash: String?, cached: String?): String? =
        cached ?: current?.takeIf { it != asked && currentHash != null && currentHash == rowHash }

    /**
     * Whether a fetch of blob [fetchedHash] may set the page's copy: only while it is the blob the item names
     * ([itemHash]). One that finished after a share pointing at another video is not the video the page shows.
     */
    fun keepsFetch(fetchedHash: String, itemHash: String?): Boolean = fetchedHash == itemHash
}

/**
 * One uploaded tutorial's player and sheet (§29a, §35 session 14): the rider's
 * own (play the local file; edit, share, delete) or a friend's (fetch on a tap;
 * report, "It worked for me"). Keyed by (sender, id): a null [from] is the
 * rider's own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TutorialVideoViewModel(
    application: Application,
    private val from: String?,
    private val id: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val resources = application.resources

    private val _state = MutableStateFlow(TutorialVideoUiState())
    val state: StateFlow<TutorialVideoUiState> = _state.asStateFlow()

    private val item = if (from == null) {
        container.tutorialVideos.observeOwn(id)
    } else {
        container.tutorialVideos.observeReceived(from, id)
    }

    init {
        viewModelScope.launch {
            item.collect { row ->
                if (row == null) {
                    _state.update { it.copy(loading = false, gone = true, item = null) }
                    return@collect
                }
                val sport = Sport.fromIdOrNull(row.tutorial.sport)
                if (sport == null) {
                    _state.update { it.copy(loading = false, gone = true, item = null) }
                    return@collect
                }
                val catalogue = container.catalogue.catalogue(sport)
                val trick = catalogue.trick(row.tutorial.trickId)
                // Asked on every change, not once: a share pointing at a new video evicts the old copy, and a path
                // kept from before would play the old video under the new title, with no gate for the new one.
                val asked = _state.value.localPath
                val cached = if (row.isOwn) null else cachedCopy()
                _state.update {
                    val path = TutorialPlayerActions.localPathAfter(asked, it.localPath, it.localHash, row.blobHash, cached)
                    it.copy(
                        loading = false,
                        gone = false,
                        item = row,
                        variantLabel = TutorialUploads.playerLabel(catalogue, row.tutorial),
                        localPath = path,
                        localHash = when {
                            path == null -> null
                            path == cached -> row.blobHash
                            else -> it.localHash
                        },
                        contexts = trick?.contexts.orEmpty().map { c -> TutorialOptionUi(c, catalogue.context(c)?.name ?: c) },
                        modifiers = catalogue.modifiers.map { m -> TutorialOptionUi(m.id, m.name) },
                    )
                }
            }
        }
        // The report filter's verdict, with Hide kept: the player covers it (a dependant gets no Show).
        viewModelScope.launch {
            // Kept with the version it judged: this and the item collector read the row separately, so either may
            // land first, and a verdict counts only for the version it was given for.
            item.filterNotNull().map { ReportItems.filterItem(it) }.distinctUntilChanged()
                .flatMapLatest { judged -> container.reportFilter.verdictFor(judged).map { TutorialJudgement(judged, it) } }
                .collect { judgement -> _state.update { it.copy(judgement = judgement) } }
        }
        viewModelScope.launch {
            combine(item.filterNotNull(), container.friends.observeFriends()) { row, friends -> row to friends }
                .collect { (row, friends) ->
                    val names = friends.associate { it.pubkey.lowercase() to it.displayName }
                    _state.update { it.copy(authorName = names[row.authorPubkey.lowercase()] ?: shortIdentifier(row.authorPubkey)) }
                }
        }
        // "It worked for me" needs a landed clip of this trick in the rider's own Bag, in any context.
        viewModelScope.launch {
            item.filterNotNull().map { it.tutorial.sport }.distinctUntilChanged()
                .flatMapLatest { sportId ->
                    Sport.fromIdOrNull(sportId)?.let { container.scrapbook.observeClaims(it) } ?: flowOf(emptyList())
                }
                .combine(item.filterNotNull()) { claims, row ->
                    val landed = claims.filter { it.claim.outcome == Outcome.LANDED }.map { it.claim.trickId }
                    TutorialWorkedGate.canMark(row.isOwn, landed, row.tutorial.trickId)
                }
                .collect { can -> _state.update { it.copy(canMarkWorked = can) } }
        }
        if (from == null) {
            // The rider's own: who said it worked, who reported it, and what the outbox is doing.
            viewModelScope.launch {
                combine(container.tutorialVideos.observeMarks(id), container.friends.observeFriends()) { marks, friends ->
                    val names = friends.associate { it.pubkey.lowercase() to it.displayName }
                    TutorialUploads.workedFor(marks.map { names[it.fromPubkey.lowercase()] ?: shortIdentifier(it.fromPubkey) })
                }.collect { line -> _state.update { it.copy(workedBy = line) } }
            }
            viewModelScope.launch {
                container.signers.activePubkey
                    .flatMapLatest { pubkey ->
                        val key = pubkey?.let { ReportItems.key(TutorialWorked.address(it, id), null) }
                        if (key == null) flowOf(emptyList<ReportSeenEntity>()) else container.reportFilter.observeAbout(key)
                    }
                    .combine(container.friends.observeFriends()) { rows, friends -> rows to friends }
                    .collect { (rows, friends) ->
                        val names = friends.associate { it.pubkey.lowercase() to it.displayName }
                        _state.update { it.copy(reportsAbout = rows, reportedLines = ReportedLines.of(rows) { key -> names[key] }) }
                    }
            }
            viewModelScope.launch {
                container.tutorialVideos.observeJobs(id).collect { jobs -> _state.update { it.copy(jobs = jobs) } }
            }
        }
    }

    /** The cache's copy of a friend's tutorial as its row is now, or null; a logout meanwhile is null, not a crash. */
    private suspend fun cachedCopy(): String? =
        try {
            withContext(Dispatchers.IO) { container.tutorialVideos.cachedFile(from.orEmpty(), id) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }

    /** The download is a tap, never a side effect of opening the page (§20b's rule for a friend's clip). */
    internal fun fetch(gate: TutorialFetchGate?) {
        val sender = from ?: return
        if (gate == null) return
        val state = _state.value
        val verdict = state.verdict ?: return
        if (state.fetchPercent != null || state.item == null || state.localPath != null) return
        // Fresh dependant status and verdict are checked again below at the repository's captured row boundary.
        if (!gate.allows(state, verdict, dependant = false)) return
        _state.update { it.copy(fetchPercent = 0, fetchError = null) }
        viewModelScope.launch {
            runCatching {
                container.tutorialVideos.fetchExpected(sender, id, expectedBlobHash = gate.blobHash, beforeDownload = { captured ->
                    val item = ReportItems.filterItem(captured)
                    val freshVerdict = container.reportFilter.verdictNow(item)
                    val dependant = container.reportFilter.dependant.first()
                    item == gate.judgement.item && gate.allows(_state.value, freshVerdict, dependant)
                }) { percent -> _state.update { it.copy(fetchPercent = percent) } }
            }.onSuccess { fetched ->
                // A fetch of the video the row named when it started: kept only while the row still names it.
                _state.update {
                    if (TutorialPlayerActions.keepsFetch(fetched.blobHash, it.item?.blobHash)) {
                        it.copy(localPath = fetched.path, localHash = fetched.blobHash, fetchPercent = null)
                    } else {
                        it.copy(fetchPercent = null)
                    }
                }
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                // A copy that changed or vanished while it downloaded was evicted by the fetch: back to the gate with
                // the line. A row that is gone is closed by the item collector, not here.
                val reason = TutorialPlayerActions.fetchLine(failure, resources.getString(R.string.tutorial_download_failed))
                _state.update {
                    if (it.item?.blobHash != gate.blobHash) it.copy(fetchPercent = null)
                    else it.copy(localPath = null, localHash = null, fetchPercent = null, fetchError = reason)
                }
            }
        }
    }

    /** "It worked for me", or taking it back. Only offered where [TutorialVideoUiState.canMarkWorked]. */
    fun toggleWorked() {
        val sender = from ?: return
        val row = _state.value.item ?: return
        act {
            if (row.workedAt != null) {
                container.tutorialVideos.unmarkWorked(sender, id)
            } else if (_state.value.canMarkWorked) {
                container.tutorialVideos.markWorked(sender, id)
            }
        }
    }

    fun setShared(shared: Boolean, notForU18: Boolean) {
        val row = _state.value.item ?: return
        if (!row.isOwn) return
        act {
            // The "Not for under-18s" choice goes in before the share, so the first copy a friend gets carries it.
            if (shared && notForU18 != row.notForU18) {
                container.tutorialVideos.edit(id, row.tutorial.title, row.tutorial.contextId.ifBlank { null }, row.tutorial.modifierIds, notForU18)
            }
            container.tutorialVideos.setShared(id, shared)
        }
    }

    fun edit(title: String, contextId: String?, modifierIds: List<String>, notForU18: Boolean) {
        act {
            val saved = container.tutorialVideos.edit(id, title, contextId, modifierIds, notForU18)
            if (!saved) _state.update { it.copy(message = resources.getString(R.string.share_failed)) }
        }
    }

    fun delete() {
        act { container.tutorialVideos.delete(id) }
    }

    /**
     * "Ask for a second look" (decision 10), as a clip's page has it: sends the optional [message] to everyone who
     * reported this tutorial. [ReportsRepository.askSecondLook] queues it with the report's item key, which for a
     * tutorial is its address.
     */
    fun askSecondLook(message: String) {
        val rows = _state.value.reportsAbout
        act {
            val sent = rows.count { container.reports.askSecondLook(it.id, message.trim()) }
            container.outbox.kick()
            _state.update { it.copy(secondLookAsked = sent > 0) }
        }
    }

    /**
     * Runs one action of the sheet. A failure (a logout in the middle of it, a database error) is a line on the
     * page, not a crash.
     */
    private fun act(action: suspend () -> Unit) {
        viewModelScope.launch {
            TutorialPlayerActions.failureLine(resources.getString(R.string.share_failed), action)?.let(::say)
        }
    }

    fun retry(jobId: String) {
        container.outbox.retry(jobId)
    }

    fun say(message: String) = _state.update { it.copy(message = message) }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        fun factory(application: Application, from: String?, id: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TutorialVideoViewModel(application, from, id) as T
            }
    }
}
