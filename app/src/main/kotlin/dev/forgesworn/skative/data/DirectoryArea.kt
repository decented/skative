package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectoryPrecision
import dev.forgesworn.skative.core.DirectorySource
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Town
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The area the rider has told the directory to centre on (§46), for the whole
 * app.
 *
 * One of these lives in [SkativeContainer], and the Spots and Events view
 * models both read it, so choosing a town on either tab moves the other.
 * Only the truncated cell is written to disk ([SpotPreferences.setDirectoryLocation]).
 * The phone's own fix, which is finer, lives in [preciseFix] and dies with the
 * process; until then it is what the list is sorted by, and afterwards the
 * centre of the stored cell is.
 *
 * [townsNamed] finds the bundled towns of a name, so that a restored town can
 * be refined from its own point again.
 */
class DirectoryArea(
    private val load: suspend () -> DirectoryLocation?,
    private val save: suspend (DirectoryLocation?) -> Unit,
    private val scope: CoroutineScope,
    private val townsNamed: suspend (String) -> List<Town> = { emptyList() },
) {

    private val _location = MutableStateFlow<DirectoryLocation?>(null)

    /** The stored area at the precision the rider chose; null until they choose one. */
    val location: StateFlow<DirectoryLocation?> = _location.asStateFlow()

    private val _preciseFix = MutableStateFlow<String?>(null)

    /** This session's fix from the phone, at precision 8. In memory only, and never stored. */
    val preciseFix: StateFlow<String?> = _preciseFix.asStateFlow()

    private val _finest = MutableStateFlow(DirectoryPrecision.MAX)

    /**
     * How fine the slider can go right now.
     *
     * A fix or a town's own point can be cut to any stop. A restored area
     * knows only its stored cell, and inventing a finer one from its centre
     * would be a place the rider never chose, so it can go no finer than it
     * was until they use their location again. Coarser always works.
     */
    val finestPrecision: StateFlow<Int> = _finest.asStateFlow()

    /**
     * The finest geohash known for this area this session: the phone's fix,
     * the chosen town's own point, or -- after a restart, when the town is not
     * found in the list -- just the stored cell.
     */
    private var anchor: String? = null

    private val lock = Any()
    private var touched = false
    private val writes = Mutex()

    init {
        scope.launch {
            val stored = runCatching { load() }.getOrNull()
            val point = stored?.let { restoredAnchor(it) }
            synchronized(lock) {
                // A choice made before the store answered is the newer one.
                if (!touched) {
                    anchor = point
                    _finest.value = finestOf(point)
                    _location.value = stored
                }
            }
        }
    }

    /**
     * A restored town is found again by its name, keeping only a town whose
     * own point is inside the stored cell, so two Newports are told apart by
     * where the rider chose. Not found, it is treated like a fix from the phone.
     */
    private suspend fun restoredAnchor(stored: DirectoryLocation): String {
        val label = stored.label
        if (stored.source == DirectorySource.TOWN && label != null) {
            val match = runCatching { townsNamed(label) }.getOrDefault(emptyList())
                .map { Geohash.encode(it.lat, it.lon, Geohash.SPOT_PRECISION) }
                .firstOrNull { it.startsWith(stored.geohash) }
            if (match != null) return match
        }
        return stored.geohash
    }

    /** A town from the bundled list, at [precision]. The phone's fix no longer applies. */
    fun chooseTown(town: Town, precision: Int) {
        val point = Geohash.encode(town.lat, town.lon, Geohash.SPOT_PRECISION)
        set(DirectoryLocation.of(point, precision, town.name, DirectorySource.TOWN), fix = null, point = point)
    }

    /** The phone's own fix, at [precision]. Only the cell is kept; the fix stays in memory. */
    fun useDevice(fix: String, precision: Int) {
        set(DirectoryLocation.of(fix, precision, null, DirectorySource.DEVICE), fix = fix, point = fix)
    }

    /** The same place at another precision, never finer than [finestPrecision]. */
    fun setPrecision(precision: Int) {
        val current = _location.value ?: return
        val base = anchor?.takeIf { it.startsWith(current.geohash) } ?: current.geohash
        val next = DirectoryLocation.of(base, minOf(precision, finestOf(base)), current.label, current.source) ?: return
        set(next, fix = _preciseFix.value, point = base)
    }

    /** The precision a new choice starts at: the one already set, held to what [loggedIn] allows. */
    fun newPrecision(loggedIn: Boolean): Int = precisionForNewChoice(_location.value, loggedIn)

    /** Forgets the area and the fix. */
    fun clear() = set(null, fix = null, point = null)

    private fun set(next: DirectoryLocation?, fix: String?, point: String?) {
        synchronized(lock) {
            touched = true
            anchor = point
            _finest.value = finestOf(point)
            _preciseFix.value = fix
            _location.value = next
        }
        // Writes whatever is newest when its turn comes, so a slider dragged
        // through three stops leaves the last one on disk whatever order the
        // writes are scheduled in.
        scope.launch { writes.withLock { runCatching { save(_location.value) } } }
    }

    private fun finestOf(point: String?): Int =
        point?.length?.coerceAtMost(DirectoryPrecision.MAX) ?: DirectoryPrecision.MAX

    companion object {
        /** The precision to use for a new choice: the one already set, held to what [loggedIn] allows. */
        fun precisionForNewChoice(current: DirectoryLocation?, loggedIn: Boolean): Int =
            (current?.precision ?: DirectoryPrecision.DEFAULT).coerceAtMost(DirectoryPrecision.maxFor(loggedIn))
    }
}

/**
 * What a tab reads from [DirectoryArea]: the area as it counts right now, and
 * what to sort by.
 *
 * [effective] is the stored area held to what the rider may see -- City at
 * most while logged out -- and is what the map frames and what a relay is
 * asked about. [sortFrom] is this session's precise fix if there is one, else
 * the effective cell, whose centre is the point distances are measured from.
 */
data class AreaView(
    val stored: DirectoryLocation?,
    val effective: DirectoryLocation?,
    val sortFrom: String?,
    val loggedIn: Boolean,
    /** How fine the slider can go: see [DirectoryArea.finestPrecision]. */
    val finest: Int = DirectoryPrecision.MAX,
) {
    companion object {
        fun of(
            stored: DirectoryLocation?,
            preciseFix: String?,
            loggedIn: Boolean,
            finest: Int = DirectoryPrecision.MAX,
        ): AreaView {
            val effective = stored?.effective(loggedIn)
            return AreaView(stored, effective, preciseFix ?: effective?.geohash, loggedIn, finest)
        }
    }
}

/** The area as both tabs read it, following [loggedIn] through a login or a log out. */
fun DirectoryArea.view(loggedIn: Flow<Boolean>): Flow<AreaView> =
    combine(location, preciseFix, loggedIn, finestPrecision) { stored, fix, isLoggedIn, finest ->
        AreaView.of(stored, fix, isLoggedIn, finest)
    }
