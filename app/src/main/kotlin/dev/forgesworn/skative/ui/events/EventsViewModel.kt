package dev.forgesworn.skative.ui.events

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.data.AreaView
import dev.forgesworn.skative.data.EventAttendance
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.SpotPreferences
import dev.forgesworn.skative.data.SpotRegions
import dev.forgesworn.skative.data.view
import dev.forgesworn.skative.protocol.SkativeCalendar
import dev.forgesworn.skative.ui.spots.CoarseLocation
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
import java.time.Instant
import java.time.ZoneId

/**
 * What the Events segment of the Spots tab is currently showing
 * (decisions-v0.2 §13).
 */
data class EventsUiState(
    val loading: Boolean = true,
    val listing: EventListing = EventListing(emptyList(), emptyList()),
    val attendance: Map<String, EventAttendance> = emptyMap(),
    val sports: Set<String> = emptySet(),
    val types: Set<String> = emptySet(),
    /** Who the rider is asking for: §18a's audience chips. */
    val audiences: Set<String> = emptySet(),
    /**
     * What a workshop is about: §22's topic chips.
     *
     * Only shown while the Workshop type chip is on, because a topic is a
     * property of a workshop and a row of them over a list of jams is a row of
     * chips that select nothing. Kept in state either way, so turning Workshop
     * off and on again does not lose what the rider had picked.
     */
    val topics: Set<String> = emptySet(),
    /** "Near me": on only when the rider has actually granted coarse location. */
    val nearMe: Boolean = false,
    /** §35 session 3 (review): only the events the rider has answered "going" to. */
    val going: Boolean = false,
    val hasLocation: Boolean = false,
    /**
     * The cell of the rider's area (§46), for the map to open on: the stored
     * geohash, held to City while logged out.
     *
     * The same prefix "near me" compares against, handed to the composable
     * that needs somewhere to point the camera rather than to anything that
     * talks to a relay.
     */
    val region: String? = null,
    val locating: Boolean = false,
    val locationRefused: Boolean = false,
    /**
     * Whether this device's Events subscription is asking a relay for
     * nothing at all: no location, no known region and no claimed spot to
     * fall back on (bug sweep 2026-09-15, "the Events tab is empty"). Drives
     * the honest empty-state copy in [EventsScreen] rather than the old
     * "unchanged" line, which was only ever true once a region existed.
     */
    val subscribesToNothing: Boolean = false,
    /**
     * Set once, on the tab's first open in this process, when location has
     * never been asked for and the rider has no region of their own -- the
     * same condition that leaves [subscribesToNothing] permanently true.
     * [EventsScreen] consumes it with a `LaunchedEffect` and reports back
     * with [EventsViewModel.autoLocationRequestHandled] so it fires once.
     */
    val autoRequestLocation: Boolean = false,
    /**
     * Whether the full set of chips is showing on the calendar or the map.
     *
     * In the view model rather than the composable so that opening an event
     * and coming back does not silently re-expand four rows of chips over a
     * map the rider had just cleared them off.
     */
    val filtersExpanded: Boolean = false,
    /** How many events there are before the chips, so an empty list can say why. */
    val total: Int = 0,
    /**
     * Whether a coach's contact link may be shown to this identity (§21c),
     * read from `FeedGateway.coachContact`.
     *
     * A lesson or a coach-education workshop reached from this list opens
     * the same booking page the spot page's "Coaching here" gates -- so the
     * list's own [SourceChip] gates on it too (review round 6, P2).
     */
    val contactAllowed: Boolean = true,
) {
    val isFiltered: Boolean
        get() = sports.isNotEmpty() || types.isNotEmpty() || audiences.isNotEmpty() ||
            (showTopics && topics.isNotEmpty()) || nearMe || going

    /** Whether §22's topic chips belong on screen: only when Workshop is ticked. */
    val showTopics: Boolean
        get() = types.any { it.equals(EventVocabulary.TYPE_WORKSHOP, ignoreCase = true) }
}

/**
 * The Events segment (decisions-v0.2 §13).
 *
 * Everything is filtered and grouped in memory by [EventListing], for the
 * reason the Spots tab gives: the rules that matter -- which day an event is
 * listed under, whether it has passed -- depend on the reader's own zone, and
 * SQL cannot answer either.
 *
 * The rider's area is the container's, shared with the Spots view model (§46).
 * It is never written to the database, and a relay is asked about nothing
 * finer than four characters of it; "near me" is a prefix comparison done on
 * this phone.
 */
class EventsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val area = container.directoryArea
    private val areaView = area.view(container.signers.activePubkey.map { it != null })
    /**
     * One sync at a time, each reading the area when its turn comes (§46). A
     * refresh that was already running when the rider cleared their area
     * would otherwise land after the clear and re-subscribe what was cleared.
     */
    private val syncLock = Mutex()
    private val filtersExpanded = MutableStateFlow(false)
    private val chips = MutableStateFlow(Chips())
    private val _state = MutableStateFlow(EventsUiState())
    val state: StateFlow<EventsUiState> = _state.asStateFlow()

    private data class Chips(
        val sports: Set<String> = emptySet(),
        val types: Set<String> = emptySet(),
        val audiences: Set<String> = emptySet(),
        val topics: Set<String> = emptySet(),
        val nearMe: Boolean = false,
        val going: Boolean = false,
    )

    /**
     * Which of §18d's three views is open.
     *
     * Read straight off the container rather than folded into [state]: the
     * view choice changes nothing about *which* events there are, and keeping
     * it out of the combine means switching to the map does not rebuild the
     * listing.
     */
    val view: StateFlow<EventsView> = container.eventsView

    fun setView(chosen: EventsView) {
        container.eventsView.value = chosen
    }

    /** The pieces [build] needs, before §21c's contact gate is folded in. */
    private data class Inputs(
        val events: List<SpotEvent>,
        val attendance: Map<String, EventAttendance>,
        val friendPubkeys: Set<String>,
        val chosen: Chips,
        val expanded: Boolean,
        val area: AreaView,
        val myGoing: Set<String>,
    )

    init {
        viewModelScope.launch {
            combine(
                // The rider's NIP-51 mutes apply to events too (review M16).
                container.events.observeAll().combine(container.mutes.observeMuted(), EventTrust::withoutMuted),
                container.events.observeAllAttendance(),
                container.friends.observeFriends(),
                chips.combine(filtersExpanded) { chosen, expanded -> chosen to expanded },
                areaView,
            ) { events, attendance, friends, (chosen, expanded), areaNow ->
                Inputs(events, attendance, friends.map { it.pubkey.lowercase() }.toSet(), chosen, expanded, areaNow, myGoing = emptySet())
            }.combine(container.events.observeMyGoingAddresses()) { inputs, myGoing ->
                inputs.copy(myGoing = myGoing)
            }.combine(container.feedGate.coachContact) { inputs, contactAllowed ->
                build(inputs).copy(contactAllowed = contactAllowed)
            }.collect { built -> _state.update { built } }
        }
        viewModelScope.launch {
            areaView.map { it.effective?.geohash }.distinctUntilChanged().collect { syncRegion() }
        }
        viewModelScope.launch { maybeAutoRequestLocation() }
    }

    fun toggleSport(sport: String) = chips.update {
        it.copy(sports = if (sport in it.sports) it.sports - sport else it.sports + sport)
    }

    fun toggleType(type: String) = chips.update {
        it.copy(types = if (type in it.types) it.types - type else it.types + type)
    }

    fun toggleFilters() = filtersExpanded.update { !it }

    fun toggleAudience(audience: String) = chips.update {
        it.copy(audiences = if (audience in it.audiences) it.audiences - audience else it.audiences + audience)
    }

    fun toggleTopic(topic: String) = chips.update {
        it.copy(topics = if (topic in it.topics) it.topics - topic else it.topics + topic)
    }

    fun clearChips() = chips.update { Chips(nearMe = it.nearMe) }

    /** §35 session 3 (review): only the events the rider has answered "going" to. */
    fun toggleGoing() = chips.update { it.copy(going = !it.going) }

    /**
     * The "near me" toggle.
     *
     * Turning it on without a location is not an error and not a silent no-op:
     * the caller asks for the permission first, and the toggle only latches
     * once a fix has arrived. A rider who refuses is told the list is
     * unchanged rather than shown an empty one.
     */
    fun toggleNearMe() {
        if (chips.value.nearMe) {
            chips.update { it.copy(nearMe = false) }
        } else if (area.location.value != null || area.preciseFix.value != null) {
            chips.update { it.copy(nearMe = true) }
        }
    }

    /** Called after the permission dialog, whichever way it went. */
    fun onLocationPermission(granted: Boolean) {
        if (!granted) {
            _state.update { it.copy(locationRefused = true, locating = false) }
            return
        }
        _state.update { it.copy(locating = true, locationRefused = false) }
        viewModelScope.launch {
            val geohash = CoarseLocation.geohash(getApplication())
            if (geohash != null) area.useDevice(geohash, area.newPrecision(container.signers.loggedIn))
            _state.update { it.copy(locating = false, hasLocation = geohash != null) }
            if (geohash != null) chips.update { it.copy(nearMe = true) }
        }
    }

    fun refresh() {
        viewModelScope.launch { syncRegion() }
    }

    /**
     * The tab's own first-open nudge (bug sweep 2026-09-15, "the Events tab
     * is empty"): a fresh phone has granted no location and saved no spot, so
     * [syncRegion] below subscribes to nothing and the tab looks broken
     * rather than merely empty. Asked at most once -- [EventsUiState
     * .autoRequestLocation] is consumed by [EventsScreen]'s own effect, which
     * launches the same [CoarseLocation.PERMISSION] request the "near me"
     * chip does, so a grant runs [onLocationPermission] exactly as a tap
     * would.
     *
     * Does **not** persist the "asked" flag itself -- [autoLocationRequestHandled]
     * does that, once the screen has actually launched the dialog (review
     * round 1): persisting it here instead would mark this device as asked
     * even if the screen was torn down before the `LaunchedEffect` ran, and
     * the dialog would never have shown at all.
     *
     * Also checks the Spots tab's own flag (bug sweep 2026-09-15, "two
     * location asks on one tab"): Events is a segment of that same tab, not a
     * separate one, so a refusal there must stop this ask too -- see
     * [SpotPreferences.shouldAutoAsk].
     */
    private suspend fun maybeAutoRequestLocation() {
        if (CoarseLocation.granted(getApplication())) return
        val prefs = container.spotPreferences
        if (!SpotPreferences.shouldAutoAsk(prefs.eventsLocationAsked(), prefs.spotsLocationAsked())) return
        if (container.spots.riderRegions().isNotEmpty()) return
        // A town the rider already chose is an answer too (§46).
        if ((area.location.value ?: prefs.directoryLocation()) != null) return
        _state.update { it.copy(autoRequestLocation = true) }
    }

    /** [EventsScreen] calls this the moment it has launched the permission dialog, so it fires once. */
    fun autoLocationRequestHandled() {
        _state.update { it.copy(autoRequestLocation = false) }
        viewModelScope.launch { container.spotPreferences.setEventsLocationAsked() }
    }

    /**
     * Subscribes to the same regions the Spots tab watches, plus the spots the
     * rider has a stake in (§13).
     */
    private suspend fun syncRegion() = syncLock.withLock {
        runCatching {
            val known = container.spots.riderRegions()
            val region = currentRegion()
            val claimed = runCatching { container.spots.claimedSpotGeohashes() }.getOrDefault(emptyList())
            _state.update {
                it.copy(subscribesToNothing = SpotRegions.subscribesToNothing(region, known, claimed))
            }
            container.eventSync.start(container.appScope, region, known)
            container.eventSync.refreshOnce(region, known)
        }
    }

    /** The cell a relay is asked about: the stored area, held to what the rider's login allows. */
    private fun currentRegion(): String? =
        AreaView.of(area.location.value, area.preciseFix.value, container.signers.loggedIn).effective?.geohash

    private fun build(inputs: Inputs): EventsUiState {
        val (events, attendance, friendPubkeys, chosen, expanded, areaNow, myGoing) = inputs
        val location = areaNow.sortFrom
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val nearMe = chosen.nearMe && location != null
        // The topic chips only narrow while Workshop is on. Off it they are
        // not on screen, and a filter a rider cannot see is a filter that
        // empties the tab for no visible reason.
        val topics = if (chosen.types.any { it.equals(EventVocabulary.TYPE_WORKSHOP, ignoreCase = true) }) {
            chosen.topics
        } else {
            emptySet()
        }
        val filtered = EventListing.filter(events, chosen.sports, chosen.types, chosen.audiences, topics)
        val nearFiltered = if (nearMe) {
            // Four characters at most, as the relays are asked (§46): a region
            // of three stays three, and a Neighbourhood is still its City.
            EventListing.near(filtered, areaNow.effective?.geohash?.take(NEAR_PRECISION))
        } else {
            filtered
        }
        // §35 session 3 (review): on top of the pure `EventListing.filter`,
        // the same way "near me" already is -- an RSVP is this device's own
        // state, not a property of the event's content, so it does not
        // belong in the shared, testable filter the way a sport or a type
        // chip does.
        val narrowed = if (chosen.going) nearFiltered.filter { it.address in myGoing } else nearFiltered
        return EventsUiState(
            loading = false,
            listing = EventListing.of(
                narrowed,
                now,
                zone,
                friendPubkeys = friendPubkeys,
                isCalendarKey = SkativeCalendar::isCalendarKey,
            ).copy(
                // Only while "near me" is narrowing: off the toggle these are
                // ordinary events on ordinary days, and a header of their own
                // would be a section nobody asked for (§18c).
                elsewhere = if (nearMe) EventListing.elsewhere(filtered, now, zone) else emptyList(),
            ),
            attendance = attendance,
            sports = chosen.sports,
            types = chosen.types,
            audiences = chosen.audiences,
            topics = chosen.topics,
            filtersExpanded = expanded,
            nearMe = nearMe,
            going = chosen.going,
            hasLocation = location != null,
            region = areaNow.effective?.geohash,
            locating = _state.value.locating,
            locationRefused = _state.value.locationRefused,
            // Computed off the network calls in `syncRegion`, not off what
            // this particular rebuild sees, and carried forward here for the
            // same reason `locating` and `locationRefused` are: this method
            // reruns on every event, chip and location change, and none of
            // those should silently reset it.
            subscribesToNothing = _state.value.subscribesToNothing,
            autoRequestLocation = _state.value.autoRequestLocation,
            total = events.size,
        )
    }

    companion object {
        /** What "near me" compares on: the precision a relay is asked at. */
        private const val NEAR_PRECISION = 4

        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = EventsViewModel(application) as T
            }
    }
}
