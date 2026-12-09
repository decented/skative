package dev.forgesworn.skative.ui.part

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.ClipSound
import dev.forgesworn.skative.media.ClipSpeed
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.LookUnavailableException
import dev.forgesworn.skative.media.Media3PartExporter
import dev.forgesworn.skative.media.PartExporter
import dev.forgesworn.skative.media.PartLook
import dev.forgesworn.skative.media.PartOptions
import dev.forgesworn.skative.media.PartPick
import dev.forgesworn.skative.media.PartPlan
import dev.forgesworn.skative.media.PartText
import dev.forgesworn.skative.media.TextPosition
import dev.forgesworn.skative.media.TextStyle
import dev.forgesworn.skative.media.Transition
import dev.forgesworn.skative.share.ShareNames
import dev.forgesworn.skative.ui.import.TrimSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** The part editor's three steps (§37a.1). */
enum class PartStep { PICK, ORDER, FINISH }

/** The Pick step's chips. */
enum class PartFilter { IN_THE_BAG, LANDED, EVERYTHING }

/** The Pick step's quick selects. */
enum class PartQuickSelect { THIS_MONTH, THIS_YEAR, EVERYTHING_IN_THE_BAG }

data class PartUiState(
    val step: PartStep = PartStep.PICK,
    val loaded: Boolean = false,
    val filter: PartFilter = PartFilter.EVERYTHING,
    /** Every pickable claim, newest first. */
    val candidates: List<PartCandidate> = emptyList(),
    /** Claims with a clip whose file is not on this phone, so they are not offered. */
    val missing: Int = 0,
    /** The part, in its order. Picking adds to it; the Order step reorders and trims it. */
    val rows: List<PartRow> = emptyList(),
    /** A pick was refused, or a quick select cut short, at [PartPlan.MAX_CLIPS]. */
    val atCap: Boolean = false,
    /** The claim whose trim sheet is open. */
    val trimming: String? = null,
    val titleCards: Boolean = true,
    val trackUri: String? = null,
    val trackName: String? = null,
    val clipSound: ClipSound = ClipSound.ON,
    val exporting: Boolean = false,
    /** 0 to 1 once Transformer reports it; null while it is still starting. */
    val progress: Float? = null,
    /** A finished part waiting to be handed to the share sheet. */
    val exported: File? = null,
    val partTitle: String = "My part",
    val savedPartId: String? = null,
    val saveError: String? = null,
    val failed: Boolean = false,
    /** The label of a picked clip whose file had gone by the time the part was made; null for any other failure. */
    val missingClip: String? = null,
    /** Gap `i` is between row `i` and row `i + 1`, as set; read [gaps] for one per gap. */
    val transitions: List<Transition> = emptyList(),
    /** The "all gaps" setting: what new gaps get, and the joins before the first clip. */
    val allGaps: Transition = Transition.CUT,
    /** "<rider> · <sport>" as an opening title card (§37a.2); off by default. */
    val openingCard: Boolean = false,
    /** What the opening card says. */
    val openingTitle: String = "",
    val texts: List<PartText> = emptyList(),
    /** The text sheet is open. */
    val textSheet: Boolean = false,
    val look: PartLook = PartLook.NONE,
    /** The look would not work on this phone, so the last part was made without it. */
    val lookDropped: Boolean = false,
) {
    val shown: List<PartCandidate>
        get() = candidates.filter { it.matches(filter) }

    val selected: Set<String> get() = rows.mapTo(mutableSetOf()) { it.claimId }

    /** One transition per gap between rows: as set, else the all-gaps setting. */
    val gaps: List<Transition> get() = List((rows.size - 1).coerceAtLeast(0)) { transitions.getOrNull(it) ?: allGaps }

    val options: PartOptions
        get() = PartOptions(
            openingTitle = openingTitle.takeIf { openingCard && it.isNotBlank() },
            transitions = gaps,
            leadTransition = allGaps,
            texts = texts,
            look = look,
        )

    val totalMs: Long get() = PartPlan.totalMs(rows.map { it.toClip() }, titleCards, options)

    /** Each row's clip on the part's timeline, for timing text against it. */
    val clipWindowsMs: List<Pair<Long, Long>> get() = PartPlan.clipWindowsMs(rows.map { it.toClip() }, titleCards, options)

    /**
     * Whether ANALOG would crop the first clip to 4:3 (it is the part's way round) or fit it
     * whole, from the recorded sizes; for the Finish step's still.
     */
    val firstClipFillsAnalog: Boolean
        get() {
            val sizes = rows.mapNotNull { row -> row.candidate.width?.let { w -> row.candidate.height?.let { h -> w to h } } }
            val (width, height) = PartPlan.outputSize(sizes)
            val first = rows.firstOrNull()?.candidate ?: return true
            val size = first.width?.let { w -> first.height?.let { h -> w to h } } ?: return true
            return PartPlan.fillsFrame(size, width, height)
        }

    /** The spots the picked clips name, once each, in order: one tap adds one as text. */
    val spots: List<String> get() = rows.mapNotNull { it.candidate.spotLabel?.takeIf(String::isNotBlank) }.distinct()

    val trimRow: PartRow? get() = trimming?.let { id -> rows.firstOrNull { it.claimId == id } }
}

private fun PartCandidate.matches(filter: PartFilter): Boolean = when (filter) {
    PartFilter.IN_THE_BAG -> inTheBag
    PartFilter.LANDED -> landed
    PartFilter.EVERYTHING -> true
}

/**
 * The part editor (§37a.1, §25a): pick clips, order and trim them, add a track and make the
 * part. The selection lives here and is not saved: process death means starting again.
 */
class PartViewModel(
    source: PartSource,
    private val exporter: PartExporter,
    /** Reads a clip's size off its file, for clips from before sizes were recorded. */
    private val sizeOf: suspend (filePath: String) -> Pair<Int, Int>?,
    /** Whether a clip file is still on the phone; checked once more when the part is made. */
    private val fileExists: (filePath: String) -> Boolean,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
    /** "<rider> · <sport>", for the opening card. */
    openingTitle: String = "",
    private val saver: dev.forgesworn.skative.data.PartSaver? = null,
    private val owner: () -> String? = { null },
    private val sportId: String = "skate",
) : ViewModel() {

    private val _state = MutableStateFlow(PartUiState(openingTitle = openingTitle))
    val state: StateFlow<PartUiState> = _state.asStateFlow()

    private var exportJob: Job? = null

    init {
        viewModelScope.launch {
            source.candidates().collect { found ->
                val candidates = found.candidates
                val byId = candidates.associateBy { it.claimId }
                _state.update { current ->
                    current.copy(
                        loaded = true,
                        candidates = candidates,
                        missing = found.missing,
                        // A claim deleted elsewhere leaves the part; one edited keeps its cut.
                        rows = current.rows.mapNotNull { row ->
                            byId[row.claimId]?.let { fresh -> row.copy(candidate = fresh) }
                        },
                    )
                }
            }
        }
    }

    // --- pick --------------------------------------------------------------

    fun onFilter(filter: PartFilter) = _state.update { it.copy(filter = filter) }

    fun onToggle(claimId: String) = _state.update { current ->
        val candidate = current.candidates.firstOrNull { it.claimId == claimId } ?: return@update current
        val ids = current.rows.map { it.claimId }
        val next = PartPick.toggled(ids, claimId) ?: return@update current.copy(atCap = true)
        if (next.size < ids.size) {
            current.copy(rows = current.rows.filterNot { it.claimId == claimId }, atCap = false)
        } else {
            current.copy(rows = insertInTimeOrder(current.rows, PartRow.whole(candidate)), atCap = false)
        }
    }

    /**
     * Picks exactly what the quick select names. This month and This year look at what the
     * chip shows; Everything in the bag looks at the bag and moves the chip there. Past the cap
     * the newest are kept.
     */
    fun onQuickSelect(quick: PartQuickSelect) = _state.update { current ->
        val now = Instant.ofEpochMilli(nowMillis()).atZone(zone).toLocalDate()
        fun date(candidate: PartCandidate) = Instant.ofEpochMilli(candidate.performedAt).atZone(zone).toLocalDate()
        val filter = if (quick == PartQuickSelect.EVERYTHING_IN_THE_BAG) PartFilter.IN_THE_BAG else current.filter
        val matching = current.candidates.filter { candidate ->
            candidate.matches(filter) && when (quick) {
                PartQuickSelect.THIS_MONTH -> date(candidate).let { it.year == now.year && it.month == now.month }
                PartQuickSelect.THIS_YEAR -> date(candidate).year == now.year
                PartQuickSelect.EVERYTHING_IN_THE_BAG -> true
            }
        }
        // candidates are newest first, so capping keeps the newest.
        val keptIds = PartPick.capped(matching.map { it.claimId }).toSet()
        val existing = current.rows.associateBy { it.claimId }
        val rows = matching
            .filter { it.claimId in keptIds }
            .map { existing[it.claimId]?.copy(candidate = it) ?: PartRow.whole(it) }
            .sortedBy { it.candidate.performedAt }
        current.copy(filter = filter, rows = rows, atCap = matching.size > keptIds.size)
    }

    fun clearSelection() = _state.update { it.copy(rows = emptyList(), atCap = false) }

    // --- steps -------------------------------------------------------------

    fun onStepSelected(step: PartStep) = _state.update { current ->
        if (step != PartStep.PICK && current.rows.isEmpty()) current else current.copy(step = step, trimming = null)
    }

    /** Back steps back a step; false from the first step, so the screen leaves. */
    fun onBack(): Boolean {
        val current = _state.value
        if (current.trimming != null) {
            closeTrim()
            return true
        }
        val previous = when (current.step) {
            PartStep.PICK -> return false
            PartStep.ORDER -> PartStep.PICK
            PartStep.FINISH -> PartStep.ORDER
        }
        _state.update { it.copy(step = previous) }
        return true
    }

    // --- order and trim ----------------------------------------------------

    fun moveUp(claimId: String) = move(claimId, -1)

    fun moveDown(claimId: String) = move(claimId, +1)

    private fun move(claimId: String, by: Int) = _state.update { current ->
        val index = current.rows.indexOfFirst { it.claimId == claimId }
        val target = index + by
        if (index < 0 || target !in current.rows.indices) return@update current
        val rows = current.rows.toMutableList()
        rows[index] = rows[target].also { rows[target] = rows[index] }
        current.copy(rows = rows)
    }

    fun remove(claimId: String) = _state.update { current ->
        val index = current.rows.indexOfFirst { it.claimId == claimId }
        val rows = current.rows.filterNot { it.claimId == claimId }
        // The gap after the row goes with it (the one before, for the last row).
        val gaps = current.gaps.toMutableList()
        if (index >= 0 && gaps.isNotEmpty()) gaps.removeAt(index.coerceAtMost(gaps.lastIndex))
        current.copy(
            rows = rows,
            transitions = gaps,
            atCap = false,
            trimming = current.trimming?.takeIf { it != claimId },
            // Nothing left to order: back to picking.
            step = if (rows.isEmpty()) PartStep.PICK else current.step,
        )
    }

    fun openTrim(claimId: String) = _state.update { current ->
        if (current.rows.any { it.claimId == claimId }) current.copy(trimming = claimId) else current
    }

    fun closeTrim() = _state.update { it.copy(trimming = null) }

    /** A trim handle moved; only the moved one changes, floored at half a second ([TrimSelection]). */
    fun onTrimChanged(claimId: String, inMs: Long, outMs: Long) = _state.update { current ->
        current.copy(
            rows = current.rows.map { row ->
                if (row.claimId != claimId) {
                    row
                } else {
                    val cut = TrimSelection.moved(row.inMs, row.outMs, inMs, outMs, row.candidate.durationMs)
                    row.copy(inMs = cut.first, outMs = cut.last)
                }
            },
        )
    }

    /** Slow motion on a row: 1x, then ½x, then ¼x, then back. */
    fun cycleSpeed(claimId: String) = _state.update { current ->
        current.copy(
            rows = current.rows.map { row ->
                if (row.claimId != claimId) row else row.copy(speed = ClipSpeed.entries[(row.speed.ordinal + 1) % ClipSpeed.entries.size])
            },
        )
    }

    fun setSpeed(claimId: String, speed: ClipSpeed) = _state.update { current ->
        current.copy(rows = current.rows.map { if (it.claimId == claimId) it.copy(speed = speed) else it })
    }

    /** The gap after row [gap]: cut, then crossfade, then dip to black, then back. */
    fun cycleTransition(gap: Int) = _state.update { current ->
        val gaps = current.gaps
        if (gap !in gaps.indices) return@update current
        current.copy(transitions = gaps.toMutableList().also { it[gap] = Transition.entries[(it[gap].ordinal + 1) % Transition.entries.size] })
    }

    fun setTransition(gap: Int, transition: Transition) = _state.update { current ->
        val gaps = current.gaps
        if (gap !in gaps.indices) return@update current
        current.copy(transitions = gaps.toMutableList().also { it[gap] = transition })
    }

    /** One setting for every gap, the start of the part included, and for gaps made later. */
    fun setAllGaps(transition: Transition) = _state.update { current ->
        current.copy(allGaps = transition, transitions = current.gaps.map { transition })
    }

    // --- finish ------------------------------------------------------------

    fun setOpeningCard(on: Boolean) = _state.update { it.copy(openingCard = on) }

    fun openTextSheet() = _state.update { it.copy(textSheet = true) }

    fun closeTextSheet() = _state.update { current ->
        // Text left empty is not text.
        current.copy(textSheet = false, texts = current.texts.filter { it.text.isNotBlank() })
    }

    /**
     * A new text, at the bottom in the sticker style, over the first [DEFAULT_TEXT_MS] of the part
     * (or all of a shorter one); null at [PartPlan.MAX_TEXTS].
     */
    fun addText(text: String = ""): Int? {
        var added: Int? = null
        _state.update { current ->
            if (current.texts.size >= PartPlan.MAX_TEXTS) return@update current
            val end = minOf(current.totalMs, DEFAULT_TEXT_MS)
            added = current.texts.size
            current.copy(texts = current.texts + PartText(text.take(PartPlan.MAX_TEXT_CHARS), 0L, end))
        }
        return added
    }

    /** The spot's name, in one tap, over the first clip filmed there. */
    fun addSpotText(spot: String): Int? {
        var added: Int? = null
        _state.update { current ->
            if (current.texts.size >= PartPlan.MAX_TEXTS) return@update current
            val row = current.rows.indexOfFirst { it.candidate.spotLabel == spot }
            val (start, end) = current.clipWindowsMs.getOrNull(row) ?: (0L to minOf(current.totalMs, DEFAULT_TEXT_MS))
            added = current.texts.size
            current.copy(texts = current.texts + PartText(spot.take(PartPlan.MAX_TEXT_CHARS), start, end))
        }
        return added
    }

    fun updateText(index: Int, text: String) = editText(index) { it.copy(text = text.take(PartPlan.MAX_TEXT_CHARS)) }

    fun setTextPosition(index: Int, position: TextPosition) = editText(index) { it.copy(position = position) }

    fun setTextStyle(index: Int, style: TextStyle) = editText(index) { it.copy(style = style) }

    /** A timing handle moved; only the moved one changes, floored at half a second ([TrimSelection]). */
    fun setTextTiming(index: Int, startMs: Long, endMs: Long) {
        val total = _state.value.totalMs
        editText(index) { text ->
            val window = TrimSelection.moved(text.startMs, text.endMs, startMs, endMs, total)
            text.copy(startMs = window.first, endMs = window.last)
        }
    }

    fun removeText(index: Int) = _state.update { current ->
        if (index !in current.texts.indices) current else current.copy(texts = current.texts.filterIndexed { i, _ -> i != index })
    }

    private fun editText(index: Int, change: (PartText) -> PartText) = _state.update { current ->
        if (index !in current.texts.indices) return@update current
        current.copy(texts = current.texts.mapIndexed { i, text -> if (i == index) change(text) else text })
    }

    fun setLook(look: PartLook) = _state.update { it.copy(look = look, lookDropped = false) }


    fun setTitleCards(on: Boolean) = _state.update { it.copy(titleCards = on) }

    /** A track picked: Clip sound goes Under the track unless the rider has turned it off. */
    fun onTrackPicked(uri: String, displayName: String?) = _state.update { current ->
        current.copy(
            trackUri = uri,
            trackName = displayName,
            clipSound = if (current.clipSound == ClipSound.ON) PartPlan.defaultSound(hasTrack = true) else current.clipSound,
        )
    }

    /** The track taken off: Under the track has nothing to be under, so it goes back to On. */
    fun removeTrack() = _state.update { current ->
        current.copy(
            trackUri = null,
            trackName = null,
            clipSound = if (current.clipSound == ClipSound.UNDER_TRACK) PartPlan.defaultSound(hasTrack = false) else current.clipSound,
        )
    }

    fun setClipSound(sound: ClipSound) = _state.update { current ->
        if (sound == ClipSound.UNDER_TRACK && current.trackUri == null) current else current.copy(clipSound = sound)
    }

    fun setPartTitle(title: String) = _state.update { it.copy(partTitle = title.take(200)) }
    fun savePart() = makePart(save = true)

    fun makePart(save: Boolean = false) {
        val snapshot = _state.value
        if (snapshot.exporting || snapshot.rows.isEmpty()) return
        val savedOwner = if (save) owner() else null
        if (save && (savedOwner == null || saver == null || snapshot.partTitle.isBlank())) {
            _state.update { it.copy(saveError = if (snapshot.partTitle.isBlank()) "Give this part a title." else "Sign in to My Signet to save a part.") }
            return
        }
        _state.update { it.copy(exporting = true, progress = null, failed = false, missingClip = null, exported = null, savedPartId = null, saveError = null, lookDropped = false) }
        exportJob = viewModelScope.launch {
            try {
                // A file can go between picking and making; say which, rather than let the encoder fail.
                snapshot.rows.firstOrNull { !fileExists(it.candidate.filePath) }?.let { gone ->
                    _state.update { it.copy(exporting = false, progress = null, failed = true, missingClip = gone.candidate.label) }
                    return@launch
                }
                suspend fun plan(look: PartLook) = PartPlan.build(
                    clips = snapshot.rows.map { it.toClip() },
                    titleCards = snapshot.titleCards,
                    clipSound = snapshot.clipSound,
                    trackUri = snapshot.trackUri,
                    sizeOf = sizeOf,
                    options = snapshot.options.copy(look = look),
                    zone = zone,
                )
                val name = ShareNames.partFile(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis()), zone))
                val onProgress: (Float) -> Unit = { progress ->
                    _state.update { if (it.exporting) it.copy(progress = progress.coerceIn(0f, 1f)) else it }
                }
                var renderedPlan = plan(snapshot.look)
                val file = try {
                    exporter.export(renderedPlan, name, onProgress)
                } catch (unavailable: LookUnavailableException) {
                    // The look's shader would not compile here: make the part without it, once, and say so.
                    if (snapshot.look == PartLook.NONE) throw unavailable
                    _state.update { it.copy(look = PartLook.NONE, lookDropped = true, progress = null) }
                    renderedPlan = plan(PartLook.NONE)
                    exporter.export(renderedPlan, name, onProgress)
                }
                if (save) {
                    val savedId = saver!!.save(file, dev.forgesworn.skative.data.PartSaveRequest(
                        savedOwner!!, snapshot.partTitle, sportId, renderedPlan,
                        snapshot.rows.associate { it.claimId to dev.forgesworn.skative.data.PartSourceInfo(it.candidate.label, it.candidate.trickId, it.candidate.notForU18) },
                    ))
                    _state.update { it.copy(exporting = false, progress = null, savedPartId = savedId, saveError = null) }
                } else _state.update { it.copy(exporting = false, progress = null, exported = file) }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(exporting = false, progress = null) }
                throw cancelled
            } catch (failure: Exception) {
                _state.update { it.copy(exporting = false, progress = null, failed = true) }
            }
        }
    }

    /** Stops the export; the exporter deletes what it had written. */
    fun cancelExport() {
        exportJob?.cancel()
        exportJob = null
    }

    /** The share sheet has the part. */
    fun onExportedHandled() = _state.update { it.copy(exported = null) }
    fun onSavedHandled() = _state.update { it.copy(savedPartId = null) }

    fun dismissError() = _state.update { it.copy(failed = false, missingClip = null) }

    companion object {
        /** A new text runs over the part's first three seconds. */
        const val DEFAULT_TEXT_MS = 3_000L

        /** Puts [row] before the first row filmed after it, so an untouched part stays oldest first. */
        internal fun insertInTimeOrder(rows: List<PartRow>, row: PartRow): List<PartRow> {
            val at = rows.indexOfFirst { it.candidate.performedAt > row.candidate.performedAt }
            return if (at < 0) rows + row else rows.subList(0, at) + row + rows.subList(at, rows.size)
        }

        /** "<rider> · <sport>", or the sport alone for a rider with no name yet. */
        fun openingTitle(rider: String?, sport: String): String =
            rider?.takeIf { it.isNotBlank() }?.let { "$it · $sport" } ?: sport

        fun factory(application: Application, sport: Sport): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    val container = SkativeContainer.get(application)
                    val frames = FrameExtractor(application)
                    val rider = ShareNames.riderName(
                        container.identity.profile.value.displayName,
                        container.identity.signetConnection.value?.personaName,
                    )
                    return PartViewModel(
                        source = ScrapbookPartSource(container, sport),
                        exporter = Media3PartExporter(application),
                        sizeOf = { path -> frames.sizeOf(File(path)) },
                        fileExists = { path -> File(path).exists() },
                        openingTitle = openingTitle(rider, sport.displayName),
                        saver = container.parts,
                        owner = { container.signers.activePubkey.value },
                        sportId = sport.id,
                    ) as T
                }
            }
    }
}
