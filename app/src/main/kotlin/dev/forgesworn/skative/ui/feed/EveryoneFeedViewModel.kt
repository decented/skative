package dev.forgesworn.skative.ui.feed

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.ProfileEntity
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.userMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Which slice of the Everyone feed is on screen.
 *
 * Bails is a filter and not a sport, which is why this is one list of chips
 * and not two rows: a rider looking for slams is not also choosing a sport,
 * and §14 asks for one Bails chip beside the sports. Sketchy (§30) is the
 * same kind of chip, beside Bails rather than folded into it -- the owner's
 * reason for the row is that a sketchy is neither.
 */
enum class FeedChip(val label: String, val sport: String, val bailsOnly: Boolean, val sketchyOnly: Boolean = false) {
    ALL("All", "", false),
    SKATE("Skate", "skate", false),
    SCOOTER("Scooter", "scooter", false),
    BMX("BMX", "bmx", false),
    BAILS("Fails & Bails", "", true),
    SKETCHY("Sketchy", "", false, true),
    ;

    /**
     * Whether a friend's clip is in this chip's slice of the Friends feed.
     *
     * The Friends feed is filtered here rather than in a query: it is a couple
     * of hundred rows at most, and the chip is a view of what is already on
     * screen. The same rule for the Feed tab's rows and for the player's
     * shelves, so the chip filters both (navigation overhaul §3).
     */
    fun admits(claim: dev.forgesworn.skative.social.RemoteClaim): Boolean =
        (sport.isEmpty() || claim.sport == sport) &&
            (!bailsOnly || claim.isNotLanded) &&
            (!sketchyOnly || claim.outcome == dev.forgesworn.skative.protocol.ClaimOutcome.SKETCHY)

    companion object {
        /**
         * The chips the Friends feed offers: everything, Fails & Bails, and
         * Sketchy -- its own row beside Fails & Bails rather than folded into
         * it (§30, owner's request).
         */
        val FRIENDS: List<FeedChip> = listOf(ALL, BAILS, SKETCHY)

        /**
         * The chip a route's deck key names, ignoring case: a 0.4.3 back stack
         * holds `friends/all`, and every key since is the chip's own name.
         * Anything unrecognised is everything rather than nothing.
         */
        fun fromKey(key: String?): FeedChip =
            entries.firstOrNull { it.name.equals(key?.substringBefore(':'), ignoreCase = true) } ?: ALL
    }
}

data class EveryoneFeedUiState(
    val chip: FeedChip = FeedChip.ALL,
    val rows: List<PublicFeedEntity> = emptyList(),
    /**
     * The report filter's verdict per row id: `Show` (or no entry), a note, or
     * a Blur the card covers. Hidden rows are not in [rows] at all.
     */
    val verdicts: Map<String, Verdict> = emptyMap(),
    /** How many rows the page held before the filter took any out: what "is the page full?" asks. */
    val pageRows: Int = 0,
    /**
     * How much of the feed is paged in: what "Load older" grows. The player
     * is handed it, so its rows are the ones on screen rather than the first
     * page of them (navigation overhaul §3).
     */
    val pageSize: Int = dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_PAGE,
    val profiles: Map<String, ProfileEntity> = emptyMap(),
    val refreshing: Boolean = false,
    val loadingOlder: Boolean = false,
    /** Set once "load older" comes back with nothing: there is no more to fetch. */
    val reachedEnd: Boolean = false,
    val message: String? = null,
) {
    val isEmpty: Boolean get() = rows.isEmpty()

    /**
     * The page is as big as the player will read (review P3-3): past this,
     * the screen would hold rows the player's deck does not, and a tap on one
     * would open some other clip. "Load older" stops here.
     */
    val atCap: Boolean get() = pageSize >= dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_MAX

    /**
     * What "load older" leaves behind.
     *
     * A failure is not the end of the feed. The old code took the result of
     * the fetch with `getOrDefault(0)` and then read "0 more" as "there is no
     * more", so one dropped socket set [reachedEnd] for the rest of the
     * session and the rider could not ask again. Only a *successful* fetch
     * that came back with nothing means the relays have run out.
     */
    companion object {
        /** One "Load older" further, never past the player's own limit. */
        fun nextPageSize(current: Int): Int =
            (current + dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_PAGE)
                .coerceAtMost(dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_MAX)
    }

    fun afterLoadOlder(outcome: Result<Int>): EveryoneFeedUiState = outcome.fold(
        onSuccess = { added -> copy(loadingOlder = false, reachedEnd = added == 0) },
        onFailure = { failure ->
            copy(
                loadingOlder = false,
                reachedEnd = false,
                message = failure.userMessage("Could not reach the relays for older clips."),
            )
        },
    )
}

/**
 * Opens the Everyone subscription while the segment is being looked at, and
 * closes it when it is not (decisions-v0.2 §14, UG3).
 *
 * The switch being on is not the same as the segment being open, and neither
 * is the same as the view model being alive: the old code subscribed once in
 * `init`, so turning the feed on after the Friends tab had already been
 * visited never re-subscribed, and the rider got an empty Everyone segment
 * that a pull-to-refresh could not fill.
 *
 * Idempotent in both directions, because it is driven from a `LaunchedEffect`
 * that recomposition may run again with the same answer.
 */
internal class SegmentSubscription(
    private val open: suspend () -> Unit,
    private val close: suspend () -> Unit,
) {
    private var running = false

    /** True when this call actually changed anything, which is what a test asks. */
    suspend fun set(wanted: Boolean): Boolean {
        if (wanted == running) return false
        running = wanted
        if (wanted) open() else close()
        return true
    }
}

/**
 * The Everyone feed (decisions-v0.2 §14).
 *
 * The subscription follows the *segment*, not this view model and not the
 * switch: a rider who never opens the segment should not be paying for a
 * subscription to every skate video on Nostr, and a rider who turns the feed
 * on while standing on the Friends tab should not have to leave and come back
 * before anything arrives. [EveryoneFeed] drives [onSegmentVisible] from the
 * gate and from its own composition.
 */
class EveryoneFeedViewModel(application: Application) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _state = MutableStateFlow(EveryoneFeedUiState())
    val state: StateFlow<EveryoneFeedUiState> = _state.asStateFlow()

    private val chip = MutableStateFlow(FeedChip.ALL)
    private val pageSize = MutableStateFlow(PAGE)

    init {
        viewModelScope.launch { pageSize.collect { size -> _state.update { it.copy(pageSize = size) } } }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val rows = combine(chip, pageSize, container.mutes.observeMuted()) { chip, size, muted ->
        Triple(chip, size, muted)
    }.flatMapLatest { (chip, size, muted) ->
        val page = container.everyoneFeed.observe(chip.sport, chip.bailsOnly, chip.sketchyOnly, muted, size)
        // The report filter after the mute: Hide takes a row out, Blur keeps it with its reason.
        container.reportFilter.filter(page) { ReportItems.filterItem(it) }
            .combine(page) { judged, raw -> judged to raw.size }
    }

    private val subscription = SegmentSubscription(
        open = {
            container.relayPool.awaitReady(READY_TIMEOUT_MS)
            container.everyoneFeed.start(container.appScope)
            // The rider's own mute list is read before anything is shown, so
            // somebody they muted in another client is not on screen for the
            // two seconds it takes the feed to arrive.
            container.mutes.refreshOnce()
        },
        close = { container.everyoneFeed.stop() },
    )

    init {
        viewModelScope.launch {
            rows.collect { (judged, pageRows) ->
                _state.update {
                    it.copy(
                        rows = judged.map { (row, _) -> row },
                        verdicts = judged.associate { (row, verdict) -> row.id to verdict },
                        pageRows = pageRows,
                    )
                }
            }
        }
        viewModelScope.launch {
            container.everyoneFeed.observeProfiles().collect { profiles ->
                _state.update { it.copy(profiles = profiles) }
            }
        }
    }

    /**
     * The segment came into view, or the gate opened or shut under it.
     *
     * Run on the container's scope rather than this view model's: a `stop`
     * fired as the screen leaves would otherwise be cancelled by the very
     * teardown that asked for it, and the subscription would outlive the
     * segment that opened it.
     */
    fun onSegmentVisible(visible: Boolean) {
        container.appScope.launch {
            val changed = runCatching { subscription.set(visible) }.getOrDefault(false)
            if (changed && visible) refresh()
        }
    }

    fun selectChip(next: FeedChip) {
        chip.value = next
        pageSize.value = PAGE
        _state.update { it.copy(chip = next, reachedEnd = false) }
    }

    fun refresh() {
        if (_state.value.refreshing) return
        _state.update { it.copy(refreshing = true) }
        viewModelScope.launch {
            runCatching {
                container.everyoneFeed.refreshOnce()
                container.everyoneFeed.refreshProfiles()
                // §14: riders get the supporter badge too, and the feed is
                // full of riders this device has never heard of. The
                // subscription is by subject, so it has to be told who they
                // are; it is inert on a build with no project key.
                val authors = container.database.publicFeedDao().authors()
                if (authors.isNotEmpty()) {
                    container.supportSync.start(container.appScope, authors)
                    container.supportSync.refreshOnce(authors)
                }
            }
            _state.update { it.copy(refreshing = false, reachedEnd = false) }
        }
    }

    /**
     * Shows more of what is held, and asks the relays for older events once
     * the page has caught up with the cache.
     */
    fun loadOlder() {
        if (_state.value.loadingOlder || _state.value.reachedEnd || _state.value.atCap) return
        // The page as the database held it, not as the report filter left it: a
        // hidden row is still a row, and a page short of its size means the cache has run out.
        val shown = _state.value.pageRows
        if (shown < pageSize.value) {
            // The page is not full, so there is nothing more on this device:
            // the only place older clips can come from is the relays.
            _state.update { it.copy(loadingOlder = true) }
            viewModelScope.launch {
                val outcome = runCatching { container.everyoneFeed.loadOlder() }
                val added = outcome.getOrDefault(0)
                if (added > 0) pageSize.value = EveryoneFeedUiState.nextPageSize(pageSize.value)
                _state.update { it.afterLoadOlder(outcome) }
                if (added > 0) runCatching { container.everyoneFeed.refreshProfiles() }
            }
        } else {
            pageSize.value = EveryoneFeedUiState.nextPageSize(pageSize.value)
        }
    }

    /** Hides an author here and now, and queues the NIP-51 replacement. */
    fun mute(pubkey: String) {
        viewModelScope.launch {
            runCatching {
                container.mutes.mute(pubkey)
                container.outbox.kick()
            }.onSuccess {
                _state.update { it.copy(message = "Muted. Their clips are gone from your feed.") }
            }.onFailure { failure -> _state.update { it.copy(message = failure.userMessage(getApplication<Application>(), R.string.mute_failed)) } }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    override fun onCleared() {
        // The subscription belongs to the segment, not to the process. The
        // screen closes it on its way out too; this is the backstop for the
        // ways a view model can die without a composable noticing.
        onSegmentVisible(false)
        super.onCleared()
    }

    companion object {
        private const val PAGE = dev.forgesworn.skative.ui.player.PlayerDeck.EVERYONE_PAGE
        private const val READY_TIMEOUT_MS = 5_000L

        fun factory(application: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                EveryoneFeedViewModel(application) as T
        }
    }
}
