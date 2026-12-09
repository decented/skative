package dev.forgesworn.skative.ui.roll

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.data.AppContainer
import dev.forgesworn.skative.data.QuickKeepRow
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.roll.TakeChoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** One take in To sort (decisions-v0.2 §38b). */
data class ToSortItem(
    val source: SourceVideo,
    val rollId: String,
    val thumbnail: File?,
    /** The take's size on disk, for §38c's "how much space the unsorted takes use". */
    val sizeBytes: Long,
)

/**
 * What To sort shows and acts on, without Android (§38b).
 *
 * Opened from Stop it is *this roll's* quick keeps; from the Roll camera's
 * count or the rolls shelf it is all of them. The space figure is always all
 * of them, because it is the whole phone's footage that §38c asks the rider
 * to weigh, not one afternoon's.
 */
internal object ToSortList {

    fun visible(all: List<ToSortItem>, rollId: String?, showAll: Boolean): List<ToSortItem> =
        if (rollId == null || showAll) all else all.filter { it.rollId == rollId }

    fun spaceBytes(all: List<ToSortItem>): Long = all.sumOf { it.sizeBytes }

    /**
     * What a discard takes (review 2026-09-23).
     *
     * A selection is exactly the selection, of what is showing. With nothing
     * selected it is "the rest" of *the roll To sort was opened on* -- after
     * the rider has tagged the best of it, exactly what §38b means -- and
     * never every roll's, even with "All" showing: one tap must not clear a
     * week of sessions. Opened on no roll, a discard needs a selection.
     */
    fun discardTargets(visible: List<ToSortItem>, all: List<ToSortItem>, rollId: String?, selected: Set<String>): List<String> =
        when {
            selected.isNotEmpty() -> visible.map { it.source.id }.filter { it in selected }
            rollId != null -> all.filter { it.rollId == rollId }.map { it.source.id }
            else -> emptyList()
        }

    /** The selection, once takes have left the list: a tagged take cannot stay selected. */
    fun prune(selected: Set<String>, all: List<ToSortItem>): Set<String> {
        val ids = all.mapTo(mutableSetOf()) { it.source.id }
        return selected.filterTo(mutableSetOf()) { it in ids }
    }
}

/**
 * §38b's "tag several as the same trick", one take at a time.
 *
 * The tagging flow is one clip per trip, and that is the right shape: each
 * take is trimmed on its own and each becomes a claim of its own, which is
 * how every landed take counts towards §3's in-the-bag rule. What this adds is
 * the chaining: once the first take is tagged, the next one opens with the
 * same trick already chosen.
 */
data class TagRun(
    val queue: List<String>,
    val index: Int = 0,
    /** The trick the takes so far were tagged as; null until the first one is. */
    val trickId: String? = null,
) {
    val current: String get() = queue[index]
}

/** Where a [TagRun] goes when the rider comes back from tagging one take. */
sealed interface TagStep {
    /** Open the tagging flow on [sourceVideoId], with [trickId] chosen if known. */
    data class Open(val run: TagRun, val sourceVideoId: String, val trickId: String?) : TagStep

    /** Every take in the run is tagged. */
    data object Done : TagStep

    /** The rider came back without tagging the one they were on: the run stops there. */
    data object Abandoned : TagStep
}

internal object TagRuns {

    fun start(ids: List<String>): TagStep =
        if (ids.isEmpty()) TagStep.Done else TagRun(ids).let { TagStep.Open(it, it.current, null) }

    /**
     * The rider is back from tagging [TagRun.current].
     *
     * [stillToSort] is To sort as it stands now. The take they were on still
     * being in it means nothing was cut from it -- they backed out -- and the
     * run stops rather than marching them into the next one. Takes in the
     * queue that left To sort some other way meanwhile are skipped.
     */
    fun afterReturn(run: TagRun, stillToSort: Set<String>, trickOfCurrent: String?): TagStep {
        if (run.current in stillToSort) return TagStep.Abandoned
        val trick = trickOfCurrent ?: run.trickId
        val next = (run.index + 1 until run.queue.size).firstOrNull { run.queue[it] in stillToSort }
            ?: return TagStep.Done
        val advanced = run.copy(index = next, trickId = trick)
        return TagStep.Open(advanced, advanced.current, trick)
    }
}

/** A trip into the tagging flow the screen should make, once. */
data class TagRequest(val sourceVideoId: String, val trickId: String?, val at: Long)

data class ToSortUiState(
    val loading: Boolean = true,
    /** The roll To sort was opened on, or null for every quick keep. */
    val rollId: String? = null,
    val showAll: Boolean = false,
    val all: List<ToSortItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val playing: ToSortItem? = null,
    /** The ids a confirmed discard will take; the dialog is up while this is set. */
    val confirmDiscard: List<String>? = null,
    val run: TagRun? = null,
    val tagRequest: TagRequest? = null,
    /** "Stopped: that take was not tagged." */
    val runStopped: Boolean = false,
) {
    val visible: List<ToSortItem> get() = ToSortList.visible(all, rollId, showAll)
    val spaceBytes: Long get() = ToSortList.spaceBytes(all)

    /** What "discard the rest" would take with nothing selected: this roll's, or nothing. */
    val restOfRoll: Int get() = ToSortList.discardTargets(visible, all, rollId, emptySet()).size

    /** How many unsorted takes the "All" chip would add, beyond this roll's. */
    val elsewhere: Int get() = if (rollId == null) 0 else all.count { it.rollId != rollId }
}

/**
 * The seams [ToSortViewModel] needs from the scrapbook, so the queue logic
 * can be driven without a database.
 */
interface ToSortSource {
    fun observe(): Flow<List<ToSortItem>>
    suspend fun stillToSort(): Set<String>
    suspend fun trickCutFrom(sourceVideoId: String): String?
    suspend fun discard(sourceVideoId: String)
}

/** To sort (decisions-v0.2 §38b). */
class ToSortViewModel(
    rollId: String?,
    private val source: ToSortSource,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _state = MutableStateFlow(ToSortUiState(rollId = rollId))
    val state: StateFlow<ToSortUiState> = _state.asStateFlow()

    /** Set while the rider is away in the tagging flow, so a resume knows it is a return. */
    private var awaitingReturn = false

    init {
        viewModelScope.launch {
            source.observe().collect { items ->
                _state.update {
                    it.copy(loading = false, all = items, selected = ToSortList.prune(it.selected, items))
                }
            }
        }
    }

    fun onShowAll(showAll: Boolean) = _state.update { it.copy(showAll = showAll, selected = emptySet()) }

    fun onToggleSelected(id: String) = _state.update {
        it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id)
    }

    fun onPlay(item: ToSortItem?) = _state.update { it.copy(playing = item) }

    /** Pick the best and tag it: the ordinary tagging flow on one take. */
    fun onTag(id: String) = _state.update {
        it.copy(run = null, tagRequest = TagRequest(id, trickId = null, at = nowMillis()), runStopped = false)
    }

    /** Tag the selected takes as one trick, one after the other. */
    fun onTagSelectedAsOne() {
        val ids = _state.value.visible.map { it.source.id }.filter { it in _state.value.selected }
        apply(TagRuns.start(ids))
    }

    fun onTagShown() {
        awaitingReturn = true
        _state.update { it.copy(tagRequest = null) }
    }

    /** The screen is showing again; if that is the rider coming back from tagging, the run moves on. */
    fun onResumed() {
        if (!awaitingReturn) return
        awaitingReturn = false
        val run = _state.value.run ?: return
        viewModelScope.launch {
            val still = source.stillToSort()
            val trick = if (run.current in still) null else source.trickCutFrom(run.current)
            apply(TagRuns.afterReturn(run, still, trick))
        }
    }

    private fun apply(step: TagStep) = _state.update {
        when (step) {
            is TagStep.Open -> it.copy(
                run = step.run,
                selected = emptySet(),
                runStopped = false,
                tagRequest = TagRequest(step.sourceVideoId, step.trickId, nowMillis()),
            )
            TagStep.Done -> it.copy(run = null)
            TagStep.Abandoned -> it.copy(run = null, runStopped = true)
        }
    }

    fun onRunStoppedShown() = _state.update { it.copy(runStopped = false) }

    /** Discard the selection, or the rest: asks first. */
    fun onDiscard() = _state.update {
        val targets = ToSortList.discardTargets(it.visible, it.all, it.rollId, it.selected)
        if (targets.isEmpty()) it else it.copy(confirmDiscard = targets)
    }

    fun onDiscardCancelled() = _state.update { it.copy(confirmDiscard = null) }

    fun onDiscardConfirmed() {
        val targets = _state.value.confirmDiscard ?: return
        _state.update { it.copy(confirmDiscard = null, selected = emptySet()) }
        viewModelScope.launch { targets.forEach { runCatching { source.discard(it) } } }
    }

    companion object {
        fun factory(application: Application, rollId: String?): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val container = SkativeContainer.get(application)
                    return ToSortViewModel(rollId = rollId, source = ScrapbookToSort(container)) as T
                }
            }
    }
}

/** [ToSortSource] on the real scrapbook. */
private class ScrapbookToSort(private val container: AppContainer) : ToSortSource {

    override fun observe(): Flow<List<ToSortItem>> = kotlinx.coroutines.flow.flow {
        container.scrapbook.observeToSort().collect { rows -> emit(withContext(Dispatchers.IO) { rows.map(::itemOf) }) }
    }

    private fun itemOf(row: QuickKeepRow): ToSortItem = ToSortItem(
        source = row.source,
        rollId = row.rollId,
        thumbnail = container.rollLibrary.thumbnailFor(row.source.id).takeIf { it.exists() },
        sizeBytes = TakeChoice.fileAt(row.source.contentUri)?.length() ?: 0L,
    )

    override suspend fun stillToSort(): Set<String> = container.scrapbook.toSortIds()

    override suspend fun trickCutFrom(sourceVideoId: String): String? =
        container.scrapbook.latestTrickCutFrom(sourceVideoId)

    /**
     * §38b's discard: the row goes the way the rolls shelf's Remove takes it,
     * and the take is left to §25m's sweep, which deletes a take nothing was
     * cut from a few days after it was kept. Not deleted on the spot: the
     * sweep is also what knows about trains, and it is the one place this app
     * deletes a take.
     */
    override suspend fun discard(sourceVideoId: String) {
        container.scrapbook.removeRoll(sourceVideoId)
        // A note left behind by a write that died would otherwise have the
        // next launch put the take straight back (QuickKeep).
        withContext(Dispatchers.IO) { container.mediaStorage.quickKeepMarker(sourceVideoId).delete() }
    }
}
