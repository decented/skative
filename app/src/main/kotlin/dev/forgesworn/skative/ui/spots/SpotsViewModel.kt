package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectoryPrecision
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotFilter
import dev.forgesworn.skative.core.SpotFilters
import dev.forgesworn.skative.core.SpotKindGroup
import dev.forgesworn.skative.core.SpotSearch
import dev.forgesworn.skative.core.Town
import dev.forgesworn.skative.data.AreaView
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.SpotFlagView
import dev.forgesworn.skative.data.SpotPreferences
import dev.forgesworn.skative.data.SpotRegions
import dev.forgesworn.skative.data.view
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One row of the spots list. */
data class SpotRowUi(
    val spot: Spot,
    /** Metres from the rider, when they have said where they are. */
    val distanceMetres: Double? = null,
    val flagCount: Int = 0,
    /**
     * Whoever has proved this listing is theirs (§12), so the row can badge a
     * business that supports the project (§13). Empty for every unclaimed
     * listing, which is nearly all of them.
     */
    val ownerPubkeys: List<String> = emptyList(),
) {
    val town: String? get() = SpotSearch.town(spot)
}

data class SpotsUiState(
    val query: String = "",
    val loading: Boolean = true,
    val locating: Boolean = false,
    val hasLocation: Boolean = false,
    /**
     * The cell the rider's area is, for the map to open on (§25n, §46): the
     * stored geohash, held to City while logged out, so as wide as the rider
     * chose and no finer than they may. Null when there is no area, and the
     * map opens on the country.
     */
    val region: String? = null,
    /** The area as it counts now, for the "Near Sheffield · City" chip and the sheet; null when none is set. */
    val area: DirectoryLocation? = null,
    /** Whether the rider is logged in, which is what lets the slider reach District and Neighbourhood (§46). */
    val loggedIn: Boolean = false,
    /** How fine the slider can go: a restored area cannot be refined until the phone's location is used again. */
    val finestPrecision: Int = DirectoryPrecision.MAX,
    val locationRefused: Boolean = false,
    /**
     * The last "Use my location" got permission but no fix (indoors, no GPS).
     * Shown as a short message; it says nothing about the area, which a
     * failed fix leaves exactly as it was.
     */
    val locationFailed: Boolean = false,
    /**
     * Whether this device's Spots subscription is watching nothing: no
     * location and no known region (bug sweep 2026-09-15, the same gap
     * logged for [dev.forgesworn.skative.ui.events.EventsViewModel]'s tab).
     * The directory itself still shows the seeded spots either way -- this is
     * about the live edits, flags and ownership claims [SpotSync] would
     * otherwise be watching for.
     */
    val subscribesToNothing: Boolean = false,
    /**
     * Set once, on the tab's first open in this process, when location has
     * never been asked for and the rider has no region of their own.
     * [SpotsScreen] consumes it with a `LaunchedEffect` and reports back with
     * [SpotsViewModel.autoLocationRequestHandled] so it fires once.
     */
    val autoRequestLocation: Boolean = false,
    val results: List<SpotRowUi> = emptyList(),
    val nearby: List<SpotRowUi> = emptyList(),
    val recent: List<SpotRowUi> = emptyList(),
    val flagged: List<SpotRowUi> = emptyList(),
    val total: Int = 0,
    /** What the filter chips match, when any of them are on: the list is otherwise sectioned. */
    val matches: List<SpotRowUi> = emptyList(),
    val filter: SpotFilter = SpotFilter(),
    /** How many spots survive the filter, so an empty list can say why. */
    val matching: Int = 0,
    /**
     * Every spot the filters let through that has a place on the map (§25n).
     *
     * The whole filtered directory rather than a screenful, because which
     * screenful is the camera's business and the camera is not in this view
     * model: [SpotsViewport] cuts this down to the pins for whatever the
     * rider can actually see, and the cut has to happen after each pan. It is
     * the same list object the sections above are built from, so holding it
     * here costs the state nothing.
     */
    val mapSpots: List<Spot> = emptyList(),
) {
    val searching: Boolean get() = query.isNotBlank()
}

/**
 * What a "Use my location" that has finished does to the state.
 *
 * A fix that never came is not "no location": if an area is already set the
 * map is still on it, so [SpotsUiState.hasLocation] stays as it was (it is
 * rebuilt from the area, not from this) and the rider is told in a short
 * message instead of being shown the all-of-Great-Britain landing card.
 */
internal fun SpotsUiState.afterFix(fixed: Boolean): SpotsUiState =
    copy(locating = false, hasLocation = hasLocation || fixed, locationFailed = !fixed)

private const val LOCATION_FAILED_SHOWN_MILLIS = 5_000L

/**
 * The Spots tab (decisions-v0.2 §12).
 *
 * Everything is in memory and sorted here rather than in SQL: the seed is a
 * couple of thousand small rows, and the ordering that matters -- match
 * quality, then distance -- is [SpotSearch]'s, which is pure and tested. A
 * `LIKE` query would be neither.
 *
 * The rider's area is the container's ([dev.forgesworn.skative.data.DirectoryArea]),
 * shared with the Events tab. Only its truncated cell is stored; it is never
 * written to the database, and a relay is asked about nothing finer than four
 * characters of it.
 */
class SpotsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val query = MutableStateFlow("")
    private val area = container.directoryArea
    private val areaView = area.view(container.signers.activePubkey.map { it != null })
    /**
     * One sync at a time, each reading the area when its turn comes (§46). A
     * refresh that was already running when the rider cleared their area
     * would otherwise land after the clear and re-subscribe what was cleared.
     */
    private val syncLock = Mutex()
    private val _state = MutableStateFlow(SpotsUiState())
    val state: StateFlow<SpotsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                container.spots.observeSpots(),
                container.spots.observeRecentFlags(),
                container.scrapbook.observeAllClaims(),
                query,
                areaView,
                container.spotFilter,
                container.database.spotOwnerDao().observeAllOwners(),
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val spots = values[0] as List<Spot>
                @Suppress("UNCHECKED_CAST")
                val flags = values[1] as List<SpotFlagView>
                @Suppress("UNCHECKED_CAST")
                val claims = values[2] as List<dev.forgesworn.skative.data.ClaimDetail>
                @Suppress("UNCHECKED_CAST")
                val owners = values[6] as List<dev.forgesworn.skative.data.db.SpotOwnerEntity>
                build(
                    spots = spots,
                    flags = flags,
                    claimSpots = claims.map { it.claim.spotId to it.claim.performedAt },
                    typed = values[3] as String,
                    area = values[4] as AreaView,
                    filter = values[5] as SpotFilter,
                    // One query for the whole table rather than one per row:
                    // a claimed listing is rare and the table is a handful of
                    // rows, so the badge costs the list nothing.
                    ownersBySpot = owners.groupBy({ it.spotId }, { it.pubkey }),
                )
            }.collect { built -> _state.update { built } }
        }
        // The tab is open: subscribe to the region, and pull once for a
        // screen opened while the sockets were still coming up -- and again
        // whenever the area moves, from here or from the Events tab.
        viewModelScope.launch {
            areaView.map { it.effective?.geohash }.distinctUntilChanged().collect { syncRegion() }
        }
        viewModelScope.launch { maybeAutoRequestLocation() }
    }

    fun onQueryChanged(value: String) {
        query.value = value
    }

    // ---- filters (§12) ---------------------------------------------------

    fun toggleKind(group: SpotKindGroup) = updateFilter {
        it.copy(kinds = if (group in it.kinds) it.kinds - group else it.kinds + group)
    }

    fun toggleFilterSport(sport: String) = updateFilter {
        it.copy(sports = if (sport in it.sports) it.sports - sport else it.sports + sport)
    }

    fun toggleIndoor() = updateFilter { it.copy(indoor = !it.indoor) }

    fun toggleOpenNow() = updateFilter { it.copy(openNow = !it.openNow) }

    fun toggleHasPrices() = updateFilter { it.copy(hasPrices = !it.hasPrices) }

    fun toggleSessionsToday() = updateFilter { it.copy(sessionsToday = !it.sessionsToday) }

    fun clearFilters() = updateFilter { SpotFilter() }

    private fun updateFilter(change: (SpotFilter) -> SpotFilter) {
        container.spotFilter.value = change(container.spotFilter.value)
    }

    /** Called after the permission dialog, whichever way it went. */
    fun onLocationPermission(granted: Boolean) {
        if (!granted) {
            _state.update { it.copy(locationRefused = true, locating = false) }
            return
        }
        _state.update { it.copy(locating = true, locationRefused = false, locationFailed = false) }
        viewModelScope.launch {
            val geohash = CoarseLocation.geohash(getApplication())
            if (geohash != null) area.useDevice(geohash, area.newPrecision(container.signers.loggedIn))
            _state.update { it.afterFix(fixed = geohash != null) }
            if (geohash == null) {
                delay(LOCATION_FAILED_SHOWN_MILLIS)
                _state.update { it.copy(locationFailed = false) }
            }
        }
    }

    // ---- the rider's area (§46) ------------------------------------------

    /** The towns the "Your area" sheet offers for what has been typed. */
    suspend fun searchTowns(typed: String): List<Town> = container.towns.search(typed)

    fun chooseTown(town: Town) = area.chooseTown(town, area.newPrecision(container.signers.loggedIn))

    fun setAreaPrecision(precision: Int) = area.setPrecision(precision)

    fun clearArea() = area.clear()

    /** Pull the region again, for pull-to-refresh and for the first open. */
    fun refresh() {
        viewModelScope.launch { syncRegion() }
    }

    /**
     * The tab's own first-open nudge, mirroring [dev.forgesworn.skative.ui
     * .events.EventsViewModel]'s (bug sweep 2026-09-15): a fresh phone has
     * granted no location and saved no spot, so [syncRegion] below
     * subscribes to nothing. Asked at most once -- [CoarseLocation.granted]
     * alone cannot tell "never asked" from "asked and refused", so
     * [SpotPreferences.spotsLocationAsked] remembers it instead. Kept as its
     * own flag rather than sharing the Events tab's: the two ask
     * independently, each on its own tab's first open.
     *
     * Does **not** persist the "asked" flag itself -- [autoLocationRequestHandled]
     * does that, once the screen has actually launched the dialog (review
     * round 1): persisting it here instead would mark this device as asked
     * even if the screen was torn down before the `LaunchedEffect` ran, and
     * the dialog would never have shown at all.
     *
     * Also checks the Events segment's own flag (bug sweep 2026-09-15, "two
     * location asks on one tab"): Events is a segment of this same tab, not a
     * separate one, so a refusal there must stop this ask too -- see
     * [SpotPreferences.shouldAutoAsk].
     */
    private suspend fun maybeAutoRequestLocation() {
        if (CoarseLocation.granted(getApplication())) return
        val prefs = container.spotPreferences
        if (!SpotPreferences.shouldAutoAsk(prefs.spotsLocationAsked(), prefs.eventsLocationAsked())) return
        if (container.spots.riderRegions().isNotEmpty()) return
        // A town the rider already chose is an answer too (§46).
        if ((area.location.value ?: prefs.directoryLocation()) != null) return
        _state.update { it.copy(autoRequestLocation = true) }
    }

    /** [SpotsScreen] calls this the moment it has launched the permission dialog, so it fires once. */
    fun autoLocationRequestHandled() {
        _state.update { it.copy(autoRequestLocation = false) }
        viewModelScope.launch { container.spotPreferences.setSpotsLocationAsked() }
    }

    /**
     * Subscribes to the regions worth watching: where the rider is, and where
     * the spots they have actually used are.
     *
     * Not every seeded spot -- two and a half thousand parks would be a filter
     * no relay should be asked for, and the rider does not want edits to a
     * skatepark in Aberdeen they have never been to.
     */
    private suspend fun syncRegion() = syncLock.withLock {
        runCatching {
            val known = container.spots.riderRegions()
            val region = currentRegion()
            _state.update {
                it.copy(subscribesToNothing = SpotRegions.subscribesToNothing(region, known, emptyList()))
            }
            container.spotSync.start(container.appScope, region, known)
            container.spotSync.refreshOnce(region, known)
        }
    }

    /** The cell a relay is asked about: the stored area, held to what the rider's login allows. */
    private fun currentRegion(): String? =
        AreaView.of(area.location.value, area.preciseFix.value, container.signers.loggedIn).effective?.geohash

    private fun build(
        spots: List<Spot>,
        flags: List<SpotFlagView>,
        claimSpots: List<Pair<String?, Long>>,
        typed: String,
        area: AreaView,
        filter: SpotFilter,
        ownersBySpot: Map<String, List<String>> = emptyMap(),
    ): SpotsUiState {
        val flagCounts = flags.groupingBy { it.spotId }.eachCount()
        // Filtered once, before every section: "Open now" has to mean the same
        // thing in Nearby as it does in a search, and "Recent" showing a shop
        // the rider has filtered out would be the tab arguing with itself.
        val all = spots
        val location = area.sortFrom
        val filtered = SpotFilters.apply(
            spots = spots,
            filter = filter,
            now = java.time.Instant.now(),
            // The "Open now" chip is answered against each spot's own clock,
            // not the device's -- SpotFilters uses this only as the fallback
            // for a spot that names no zone. §12's seed is GB.
            zone = dev.forgesworn.skative.core.SpotZone.SEED_ZONE,
            today = java.time.LocalDate.now(),
        )
        fun row(spot: Spot) = SpotRowUi(
            spot = spot,
            distanceMetres = location?.let { SpotSearch.distanceMetres(spot, it) },
            flagCount = flagCounts[spot.id] ?: 0,
            ownerPubkeys = ownersBySpot[spot.id].orEmpty(),
        )

        val recentIds = claimSpots
            .mapNotNull { (id, at) -> id?.let { it to at } }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(RECENT_LIMIT)
        val byId = filtered.associateBy { it.id }

        return SpotsUiState(
            query = typed,
            loading = false,
            hasLocation = location != null,
            region = area.effective?.geohash,
            area = area.effective,
            loggedIn = area.loggedIn,
            finestPrecision = area.finest,
            locating = _state.value.locating,
            locationRefused = _state.value.locationRefused,
            locationFailed = _state.value.locationFailed,
            // Computed off the network call in `syncRegion`, not off what
            // this particular rebuild sees, and carried forward here for the
            // same reason `locating` and `locationRefused` are.
            subscribesToNothing = _state.value.subscribesToNothing,
            autoRequestLocation = _state.value.autoRequestLocation,
            results = if (typed.isBlank()) {
                emptyList()
            } else {
                SpotSearch.search(filtered, typed, near = location, limit = SEARCH_LIMIT).map(::row)
            },
            nearby = location?.let { SpotSearch.nearest(filtered, it, limit = NEARBY_LIMIT).map(::row) }.orEmpty(),
            recent = recentIds.mapNotNull { byId[it] }.map(::row),
            // Somebody has to pick these up, so they are ordered by how near
            // the rider is when there is a location and by how recent the flag
            // is when there is not.
            flagged = flags.map { it.spotId }.distinct().mapNotNull { byId[it] }
                .map(::row)
                .sortedBy { it.distanceMetres ?: Double.MAX_VALUE }
                .take(FLAGGED_LIMIT),
            matches = if (filter.isActive && typed.isBlank()) {
                SpotSearch.nearest(filtered, location, limit = MATCH_LIMIT).map(::row)
            } else {
                emptyList()
            },
            total = all.size,
            filter = filter,
            matching = filtered.size,
            // A listing with no geohash -- an online-only brand, a coach with
            // no premises -- is a row in the list and not a pin, so it is cut
            // here rather than being carried to the map to be dropped there.
            mapSpots = filtered.filter { !it.geohash.isNullOrBlank() },
        )
    }

    companion object {
        private const val SEARCH_LIMIT = 60
        private const val MATCH_LIMIT = 60
        private const val NEARBY_LIMIT = 25
        private const val RECENT_LIMIT = 8
        private const val FLAGGED_LIMIT = 15

        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SpotsViewModel(application) as T
            }
    }
}

/** Distance as a rider reads it: metres up close, kilometres beyond that. */
fun formatDistance(metres: Double?): String? = when {
    metres == null -> null
    metres < 950 -> "${metres.toInt()} m"
    metres < 100_000 -> String.format(java.util.Locale.UK, "%.1f km", metres / 1000)
    else -> "${(metres / 1000).toInt()} km"
}
