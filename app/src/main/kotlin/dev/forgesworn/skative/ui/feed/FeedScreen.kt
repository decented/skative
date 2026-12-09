@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.feed

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.FeedAccess
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.ui.common.FlagGate
import dev.forgesworn.skative.ui.common.ROW_CARD_WIDTH
import dev.forgesworn.skative.ui.common.SettingsGear
import dev.forgesworn.skative.ui.player.DeckKind
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.PlayerReturn
import dev.forgesworn.skative.ui.player.Shelf
import dev.forgesworn.skative.ui.support.rememberSupporters
import kotlinx.coroutines.flow.map

/**
 * The Feed tab (navigation overhaul §5): the social feed, a close second to
 * the rider's own bag.
 *
 * Friends' clips, and -- only while the gate is open (§14, §46) -- a second
 * segment for Everyone. The access rules are not this screen's: off by
 * default, behind the warning in Settings, and managed by My Signet for a
 * dependant. Without access there is no segment control at all, just the
 * Friends feed.
 *
 * Each feed is one row per day, newest day first ([FeedShelves]); a tap opens
 * the player on the same rows, at the tapped clip, under the chip that was
 * showing. [returnedTo] is where that player was left: its row comes back
 * scrolled to that clip.
 */
@Composable
fun FeedScreen(
    onOpenDeck: (PlayerDeck) -> Unit,
    onOpenSettings: () -> Unit,
    returnedTo: PlayerReturn? = null,
    onReturnHandled: () -> Unit = {},
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }
    // This process's answer, which the container has held since it started:
    // coming back from the player (or from Settings) the screen is composed
    // afresh, and its first frame already knows. Nothing saved is trusted --
    // a saved "open" outlived the switch being turned off. Null only in the
    // first moments of a cold start, and read as closed.
    val feedAccess: FeedAccess? by container.feedAccess.collectAsStateWithLifecycle()
    val accessOpen = feedAccess?.isOpen == true
    // The rider's last choice of segment, kept across a trip to the player.
    // Derived rather than written back: the gate shutting while Everyone is
    // showing drops the rider onto Friends, and opening it again puts them back.
    var everyoneChosen by rememberSaveable { mutableStateOf(false) }
    val showEveryone = everyoneChosen && accessOpen
    val titles = remember(context) { FeedShelves.Titles.from(context) }

    // A return from the other segment's player (the gate shut while it was
    // open) has nowhere to land; let it go, once the gate has answered.
    val focus = returnedTo?.takeIf { (it.origin == DeckKind.EVERYONE) == showEveryone }
    LaunchedEffect(returnedTo, showEveryone, feedAccess) {
        if (returnedTo != null && focus == null && feedAccess != null) onReturnHandled()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.feed_title)) },
                actions = { SettingsGear(onOpenSettings) },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // Absent, not greyed, without access (§14): a rider who has never
            // turned the open feed on should not have a control for it here.
            if (accessOpen) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    SegmentedButton(
                        selected = !showEveryone,
                        onClick = { everyoneChosen = false },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    ) { Text(stringResource(R.string.feed_segment_friends)) }
                    SegmentedButton(
                        selected = showEveryone,
                        onClick = { everyoneChosen = true },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    ) { Text(stringResource(R.string.feed_segment_everyone)) }
                }
            }
            if (showEveryone) {
                EveryoneDays(application, titles, onOpenDeck, focus, onReturnHandled)
            } else {
                FriendsDays(application, titles, onOpenDeck, focus, onReturnHandled)
            }
        }
    }
}

/** The Friends feed, a row per day, under its chip. */
@Composable
private fun FriendsDays(
    application: Application,
    titles: FeedShelves.Titles,
    onOpenDeck: (PlayerDeck) -> Unit,
    focus: PlayerReturn?,
    onReturnHandled: () -> Unit,
) {
    val viewModel: FriendsFeedViewModel = viewModel(factory = FriendsFeedViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val supporters = rememberSupporters()
    val calendar = rememberFeedCalendar(state.feed)
    val rows = remember(state.feed, state.chip, calendar, titles) {
        FeedShelves.friends(state.feed, state.chip, calendar, titles)
    }
    val byAddress = remember(state.feed) { state.feed.associateBy { it.address } }

    // A refresh that failed says so, once; the screen has no snackbar of its own.
    val toastContext = LocalContext.current
    LaunchedEffect(state.message) {
        state.message?.let {
            android.widget.Toast.makeText(toastContext, it, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.dismissMessage()
        }
    }

    Column(Modifier.fillMaxSize()) {
        ChipRow(FeedChip.FRIENDS, state.chip, viewModel::selectChip)
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            if (rows.isEmpty()) {
                EmptyRows(
                    when (state.chip) {
                        FeedChip.BAILS -> "No bails from your friends yet."
                        FeedChip.SKETCHY -> "No sketchy clips from your friends yet."
                        else -> "Nothing from your friends yet. Their claims turn up here when they publish one."
                    },
                )
            } else {
                DayRows(rows, focus, onReturnHandled) { shelf, address ->
                    byAddress[address]?.let { claim ->
                        Box(Modifier.width(ROW_CARD_WIDTH)) {
                            // A Blur from the report filter covers the card until Show.
                            FlagGate(
                                itemKey = ReportItems.key(claim),
                                verdict = state.verdicts[address] ?: Verdict.Show,
                                contentWarningU18 = claim.contentWarningU18,
                                compact = true,
                            ) {
                                FriendClipCard(
                                    claim = claim,
                                    rider = state.names[claim.authorPubkey.lowercase()]
                                        ?: shortIdentifier(claim.authorPubkey),
                                    supporter = supporters[claim.authorPubkey.lowercase()],
                                    // The player on these rows, under this chip (§3).
                                    onClick = { onOpenDeck(PlayerDeck.feed(state.chip, shelf.id, address)) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The Everyone feed, a row per day, as far back as it has been paged. */
@Composable
private fun EveryoneDays(
    application: Application,
    titles: FeedShelves.Titles,
    onOpenDeck: (PlayerDeck) -> Unit,
    focus: PlayerReturn?,
    onReturnHandled: () -> Unit,
) {
    val viewModel: EveryoneFeedViewModel = viewModel(factory = EveryoneFeedViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val supporters = rememberSupporters()

    // §14, UG3: the subscription belongs to this segment. It opens when the
    // segment is on screen *and* the gate is open, and closes on either
    // going away -- so turning the feed on in Settings while the Feed tab is
    // already open subscribes there and then.
    val container = remember { SkativeContainer.get(application) }
    val friendsFlow = remember(container) { container.friends.observeFriends() }
    val friends by friendsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val friendNames = remember(friends) { friends.associateBy { it.pubkey.lowercase() } }
    // Remembered: built inline it would be a new flow on every recomposition.
    val gateOpenFlow = remember(container) { container.feedGate.access.map { it.isOpen } }
    val gateOpen by gateOpenFlow.collectAsStateWithLifecycle(initialValue = false)
    DisposableEffect(gateOpen) {
        viewModel.onSegmentVisible(gateOpen)
        onDispose { viewModel.onSegmentVisible(false) }
    }

    val calendar = rememberFeedCalendar(state.rows)
    val rows = remember(state.rows, calendar, titles) { FeedShelves.everyone(state.rows, calendar, titles) }
    val byId = remember(state.rows) { state.rows.associateBy { it.id } }

    // A mute or a "load older" that failed says so, once; the screen has no snackbar of its own.
    val toastContext = LocalContext.current
    LaunchedEffect(state.message) {
        state.message?.let {
            android.widget.Toast.makeText(toastContext, it, android.widget.Toast.LENGTH_SHORT).show()
            viewModel.dismissMessage()
        }
    }

    Column(Modifier.fillMaxSize()) {
        ChipRow(FeedChip.entries, state.chip, viewModel::selectChip)
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            if (rows.isEmpty()) {
                EmptyFeed(refreshing = state.refreshing, chip = state.chip)
            } else {
                DayRows(
                    rows = rows,
                    focus = focus,
                    onReturnHandled = onReturnHandled,
                    footer = {
                        item(key = "older") {
                            // A button rather than paging on reaching the end:
                            // a few day rows fit on one screen, and "the end is
                            // in view" would page the whole relay history in.
                            when {
                                state.loadingOlder -> Box(
                                    Modifier.fillMaxWidth().padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) { CircularProgressIndicator(Modifier.size(24.dp)) }
                                state.reachedEnd -> Text(
                                    "That is as far back as the relays go.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    textAlign = TextAlign.Center,
                                )
                                // As far as the player reads: older rows here
                                // would be rows it cannot open (review P3-3).
                                state.atCap -> Text(
                                    "That is as far back as this feed goes.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                                    textAlign = TextAlign.Center,
                                )
                                else -> TextButton(
                                    onClick = viewModel::loadOlder,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Load older") }
                            }
                        }
                    },
                ) { shelf, id ->
                    byId[id]?.let { row ->
                        Box(Modifier.width(ROW_CARD_WIDTH)) {
                            // The report filter's verdict: a Blur covers the card until Show.
                            FlagGate(
                                itemKey = ReportItems.key(row),
                                verdict = state.verdicts[row.id] ?: Verdict.Show,
                                contentWarningU18 = row.contentWarningU18,
                                compact = true,
                            ) {
                                EveryoneClipCard(
                                    row = row,
                                    rider = authorName(
                                        row.authorPubkey,
                                        state.profiles[row.authorPubkey],
                                        friendNames[row.authorPubkey.lowercase()],
                                    ),
                                    supporter = supporters[row.authorPubkey],
                                    // The player on these rows: this chip, as far
                                    // back as the screen has paged (§3, §20b).
                                    onClick = {
                                        onOpenDeck(PlayerDeck.everyone(state.chip.name, row.id, shelf.id, state.pageSize))
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** A feed's chips: the Friends feed's three, or the Everyone feed's sports beside them. */
@Composable
private fun ChipRow(chips: List<FeedChip>, selected: FeedChip, onSelect: (FeedChip) -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        chips.forEach { chip ->
            FilterChip(
                selected = selected == chip,
                onClick = { onSelect(chip) },
                label = {
                    Text(
                        when (chip) {
                            FeedChip.BAILS -> stringResource(R.string.section_bails)
                            FeedChip.SKETCHY -> stringResource(R.string.outcome_sketchy)
                            else -> chip.label
                        },
                    )
                },
            )
        }
    }
}

/**
 * The day rows, stacked, newest day first. Coming back from the player, the
 * row it was left in is scrolled into view -- only if it is not on screen
 * already -- and that row scrolls to the clip ([FeedRow]).
 */
@Composable
private fun DayRows(
    rows: List<Shelf>,
    focus: PlayerReturn?,
    onReturnHandled: () -> Unit,
    footer: (LazyListScope.() -> Unit)? = null,
    card: @Composable (shelf: Shelf, id: String) -> Unit,
) {
    val listState = rememberLazyListState()
    val focusRow = focus?.takeIf { back -> rows.any { it.id == back.shelfId } }
    LaunchedEffect(focus, focusRow) {
        if (focus == null) return@LaunchedEffect
        // The row has gone (the day's last clip deleted, the chip changed):
        // there is nothing to come back to.
        if (focusRow == null) {
            onReturnHandled()
            return@LaunchedEffect
        }
        val key = "row-${focusRow.shelfId}"
        if (listState.layoutInfo.visibleItemsInfo.none { it.key == key }) {
            listState.scrollToItem(rows.indexOfFirst { it.id == focusRow.shelfId })
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        rows.forEach { shelf ->
            item(key = "row-${shelf.id}") {
                FeedRow(
                    shelf = shelf,
                    focusClipId = focusRow?.takeIf { it.shelfId == shelf.id }?.clipId,
                    onFocused = onReturnHandled,
                ) { id -> card(shelf, id) }
            }
        }
        footer?.invoke(this)
    }
}

/** A feed with no rows: scrollable, so pull-to-refresh still has something to pull. */
@Composable
private fun EmptyRows(text: String) {
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(64.dp))
                Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            }
        }
    }
}

/**
 * Today, as the rows see it: worked out again when the feed changes and each
 * time the screen comes back, so a feed left open overnight says "Yesterday"
 * in the morning.
 */
@Composable
private fun rememberFeedCalendar(data: Any?): FeedShelves.Calendar {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    return remember(data, resumed) { FeedShelves.Calendar.now() }
}
