@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.forgesworn.skative.ui.home

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.share.BagShareMenu
import dev.forgesworn.skative.share.rememberBagShare
import dev.forgesworn.skative.ui.common.SportWheel
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.ui.trick.LocalOpenTutorial
import dev.forgesworn.skative.ui.trick.LocalOpenUploadedTutorial
import dev.forgesworn.skative.ui.trick.TutorialUploads
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.FirstTutorial
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.export.ScrapbookBackupViewModel
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipCardWidth
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.ROW_CARD_WIDTH
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.player.PlayerDeck
import java.io.File
import kotlinx.coroutines.launch

/** The rider's bag: one Material3 tab per enabled sport. */
@Composable
fun HomeScreen(
    enabledSports: List<Sport>,
    onAddClip: (Sport) -> Unit,
    onTagTrain: (Sport) -> Unit,
    onTagLine: (Sport) -> Unit,
    onRollCamera: (Sport) -> Unit,
    /** §20b: a thumbnail opens the player on the deck it belongs to. */
    onOpenDeck: (PlayerDeck) -> Unit,
    onOpenTrain: (String) -> Unit,
    onOpenTrick: (Sport, String) -> Unit,
    /** The full list of the sport's tricks and where the rider is at on each (§41). */
    onOpenTricks: (Sport) -> Unit,
    /** The part editor for the sport on show (§37a.1). */
    onMakePart: (Sport) -> Unit,
    onOpenParts: (Sport) -> Unit = {},
    /** §39: a "not yet" pin on the Bag's map opens the Spots map's own screen. */
    onOpenSpot: (String) -> Unit,
    /** A friend's suggestion's "Make it a game": their page, with the challenge dialog open in this sport (§36b). */
    onChallengeFriend: (String, Sport) -> Unit,
    onSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    /** The Latest row's "See all": the Timeline tab (navigation overhaul §3). */
    onOpenTimeline: () -> Unit = {},
    /**
     * Where a Bag player was left (§5's nice-to-have): that row scrolls to
     * that clip on the way back. Cleared by [onReturnHandled].
     */
    returnedTo: BagReturn? = null,
    onReturnHandled: () -> Unit = {},
) {
    if (enabledSports.isEmpty()) {
        EmptySportsState(onOpenSettings)
        return
    }

    // Saved, so a trip to the player and back comes back to the same sport (§5).
    var selectedTab by rememberSaveable(enabledSports) { mutableIntStateOf(0) }
    val currentSport = enabledSports.getOrElse(selectedTab) { enabledSports.first() }

    val application = LocalContext.current.applicationContext as Application
    val backupViewModel: ScrapbookBackupViewModel = viewModel(factory = ScrapbookBackupViewModel.factory(application))
    val showReminder by backupViewModel.showReminder.collectAsStateWithLifecycle()
    // §38c: the Roll camera shows how many quick keeps are waiting in To sort.
    val toSort by remember { SkativeContainer.get(application).scrapbook.observeToSort() }
        .collectAsStateWithLifecycle(initialValue = emptyList())

    // §15: the FAB now leads two ways. A chooser rather than a second button,
    // because a train is the rarer of the two and a rider adding one clip
    // should still be one tap from doing it.
    var showAddChoice by remember { mutableStateOf(false) }

    // §20c: which way the current sport's bag is being looked at. Per screen
    // rather than per sport, because a rider who opened the map means "show me
    // the map", and switching tabs to be dropped back into a grid is the app
    // arguing with them.
    var showMap by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }

    // §25: the ⋮ menu shares the current sport's bag. The same view model as the sport's bag below
    // (one per sport, by key), so the picture is made from exactly what the rider sees.
    val bagForMenu: BagViewModel = viewModel(
        key = "bag-${currentSport.id}",
        factory = BagViewModel.factory(application, currentSport),
    )
    val bagForMenuState by bagForMenu.state.collectAsStateWithLifecycle()
    val bagShare = rememberBagShare()
    val bagStates = rememberSaveableStateHolder()

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text(stringResource(R.string.add_clip)) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                onClick = { showAddChoice = true },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (showReminder) {
                ExportReminderBanner(
                    onExportNow = {
                        backupViewModel.dismissReminder()
                        onOpenSettings()
                    },
                    onDismiss = backupViewModel::dismissReminder,
                )
            }
            TabRow(selectedTabIndex = selectedTab, modifier = Modifier.fillMaxWidth()) {
                enabledSports.forEachIndexed { index, sport ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            SportWheel(sport, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.height(4.dp))
                            Text(sport.displayName, style = MaterialTheme.typography.labelLarge, maxLines = 2, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.ux_your_bag),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                // §16: the roll camera is one tap from the bag, next to search.
                val toSortDescription = stringResource(R.string.to_sort_count, toSort.size)
                IconButton(onClick = { onRollCamera(currentSport) }) {
                    BadgedBox(
                        badge = {
                            if (toSort.isNotEmpty()) {
                                Badge(
                                    modifier = Modifier.semantics {
                                        contentDescription = toSortDescription
                                    },
                                ) { Text(toSort.size.toString()) }
                            }
                        },
                    ) {
                        Icon(Icons.Filled.PhotoCamera, contentDescription = stringResource(R.string.roll_title))
                    }
                }
                IconButton(onClick = onSearch) {
                    Icon(Icons.Filled.Search, contentDescription = stringResource(R.string.search))
                }
                BagShareMenu(
                    sport = currentSport,
                    inTheBag = bagForMenuState.inTheBag,
                    landed = bagForMenuState.landed,
                    share = bagShare,
                    onMakePart = onMakePart,
                    onOpenParts = onOpenParts,
                    loading = bagForMenuState.loading,
                    mapLabel = stringResource(if (showMap) R.string.map_toggle_close else R.string.map_toggle),
                    onToggleMap = { showMap = !showMap },
                    onOpenTricks = { onOpenTricks(currentSport) },
                )
                // Settings: the gear at the right end of every top-level header (§5).
                dev.forgesworn.skative.ui.common.SettingsGear(onOpenSettings)
            }
            // One saved scroll state per sport: the rows of the sport the rider
            // left are where they left them when they come back (§5).
            bagStates.SaveableStateProvider(currentSport.id) {
                SportBag(
                    sport = currentSport,
                    showMap = showMap,
                    snackbarHostState = snackbarHostState,
                    onOpenDeck = onOpenDeck,
                    onOpenTrain = onOpenTrain,
                    onOpenTrick = onOpenTrick,
                    onOpenSpot = onOpenSpot,
                    onChallengeFriend = onChallengeFriend,
                    onOpenTimeline = onOpenTimeline,
                    returnedTo = returnedTo?.takeIf { it.sportId == currentSport.id },
                    onReturnHandled = onReturnHandled,
                )
            }
        }
    }

    if (showAddChoice) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showAddChoice = false },
            title = { Text(stringResource(R.string.train_add_choice)) },
            text = {
                Column {
                    androidx.compose.material3.ListItem(
                        headlineContent = { Text(stringResource(R.string.add_clip)) },
                        supportingContent = { Text(stringResource(R.string.train_add_choice_clip)) },
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                showAddChoice = false
                                onAddClip(currentSport)
                            },
                        ),
                    )
                    androidx.compose.material3.ListItem(
                        headlineContent = { Text(stringResource(R.string.train_add_clip)) },
                        supportingContent = { Text(stringResource(R.string.train_add_choice_train)) },
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                showAddChoice = false
                                onTagTrain(currentSport)
                            },
                        ),
                    )
                    androidx.compose.material3.ListItem(
                        headlineContent = { Text(stringResource(R.string.line_add_choice)) },
                        supportingContent = { Text(stringResource(R.string.line_add_choice_summary)) },
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                showAddChoice = false
                                onTagLine(currentSport)
                            },
                        ),
                    )
                    androidx.compose.material3.ListItem(
                        headlineContent = { Text(stringResource(R.string.roll_title)) },
                        supportingContent = { Text(stringResource(R.string.roll_choice_summary)) },
                        modifier = Modifier.combinedClickable(
                            onClick = {
                                showAddChoice = false
                                onRollCamera(currentSport)
                            },
                        ),
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { showAddChoice = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * "Save a backup somewhere off this phone" (decisions-v0.2 §35): a claim
 * older than 7 days that postdates the last export, and (once dismissed)
 * the last dismissal too. Small on purpose -- one line plus a close button --
 * and dismissible either by the (x) or by swiping it away in either
 * direction, so it never has to be read twice to get rid of.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExportReminderBanner(onExportNow: () -> Unit, onDismiss: () -> Unit) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value != SwipeToDismissBoxValue.Settled) onDismiss()
            true
        },
    )
    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {},
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
            ) {
                Text(
                    text = stringResource(R.string.export_reminder),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                )
                androidx.compose.material3.TextButton(onClick = onExportNow) {
                    Text(stringResource(R.string.export_now), style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.dismiss),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SportBag(
    sport: Sport,
    showMap: Boolean,
    snackbarHostState: SnackbarHostState,
    onOpenDeck: (PlayerDeck) -> Unit,
    onOpenTrain: (String) -> Unit,
    onOpenTrick: (Sport, String) -> Unit,
    onOpenSpot: (String) -> Unit,
    onChallengeFriend: (String, Sport) -> Unit,
    onOpenTimeline: () -> Unit,
    returnedTo: BagReturn?,
    onReturnHandled: () -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: BagViewModel = viewModel(
        key = "bag-${sport.id}",
        factory = BagViewModel.factory(application, sport),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    // "Hidden. You can bring it back in Settings." with Undo, for the two
    // hides; stopping work on a goal is its own undo (mark it again). Muting a
    // friend for suggestions says so, with the same Undo. Taking one on,
    // dismissing it and making it a game change the card itself, so say nothing.
    val scope = rememberCoroutineScope()
    val hiddenMessage = stringResource(R.string.suggestion_hidden)
    val undoLabel = stringResource(R.string.undo)
    val onSuggestionAction: (SuggestionAction) -> Unit = { action ->
        viewModel.apply(action)
        if (action is SuggestionAction.MakeGame) onChallengeFriend(action.friendPubkey, action.sport)
        val message = when (action) {
            is SuggestionAction.HideTrick, is SuggestionAction.HideContext -> hiddenMessage
            is SuggestionAction.MuteFriend -> application.getString(R.string.suggestion_muted, action.friendName)
            else -> null
        }
        if (message != null) {
            scope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val result = snackbarHostState.showSnackbar(
                    message = message,
                    actionLabel = undoLabel,
                    duration = SnackbarDuration.Short,
                )
                if (result == SnackbarResult.ActionPerformed) viewModel.undo(action)
            }
        }
    }

    if (state.isEmpty) {
        SportCollectionEmptyState(starters = state.starters, sport = sport, onOpenTrick = onOpenTrick)
        return
    }
    // Nothing until the rows are known: a keyed list composed with only its
    // trailing spacer would keep that spacer in view as the rows arrived above
    // it, and the Bag would open scrolled to the bottom.
    if (state.loading) {
        Box(Modifier.fillMaxSize())
        return
    }

    // §20c. The map replaces the grid rather than sitting above it: they are
    // two ways of reading the same bag, and half a map over half a grid is
    // neither of them on a phone.
    if (showMap) {
        BagMapView(sport = sport, state = state, onOpenDeck = onOpenDeck, onOpenSpot = onOpenSpot)
        return
    }

    val listState = rememberLazyListState()
    val rows = state.clipRows
    // §3: in the sparse case the progression rows lead and Latest goes last;
    // Up next and Almost sit after the rows that lead, as they always have.
    val sparse = BagShelves.isSparse(rows.map { it.id })
    val suggestionsAfter = if (sparse) {
        rows.lastOrNull { it.id in BagShelves.PROGRESSION }?.id
    } else {
        rows.firstOrNull { it.id == BagShelves.LATEST }?.id
    }
    val upNext = SuggestionCards.upNext(state.friendSuggestions, state.suggestions)

    // Back from the player: the row it was left in, at the clip it was left on.
    val focus = returnedTo?.takeIf { back -> rows.any { it.id == back.shelfId } }
    LaunchedEffect(focus) {
        if (focus == null) return@LaunchedEffect
        val rowItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "row-${focus.shelfId}" }
        if (rowItem == null) {
            val index = bagItemIndex(rows, focus.shelfId, suggestionsAfter, upNext.isNotEmpty(), state.almostInBag.isNotEmpty())
            if (index != null) listState.scrollToItem(index)
        }
    }

    fun androidx.compose.foundation.lazy.LazyListScope.suggestions() {
        if (upNext.isNotEmpty()) {
            item(key = "up-next") {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    SectionHeader(stringResource(R.string.section_up_next))
                    SuggestionRow(upNext, sport, onOpenTrick, onSuggestionAction, state.tutorialFirst)
                }
            }
        }
        if (state.almostInBag.isNotEmpty()) {
            item(key = "almost") {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    SectionHeader(stringResource(R.string.section_almost_in_bag))
                    SuggestionRow(state.almostInBag, sport, onOpenTrick, null, state.tutorialFirst)
                }
            }
        }
    }

    // Navigation overhaul §5: every section of clips is a row that scrolls
    // sideways, the same card in each, and the player is the same rows full
    // screen -- [BagShelves.shelves] is both.
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (suggestionsAfter == null) suggestions()
        rows.forEach { row ->
            item(key = "row-${row.id}") {
                ClipRow(
                    row = row,
                    focusClipId = focus?.takeIf { it.shelfId == row.id }?.clipId,
                    onFocused = onReturnHandled,
                    onOpen = { card -> onOpenDeck(PlayerDeck.bag(sport.id, row.id, card.claimId)) },
                    onOpenTrick = { card -> onOpenTrick(sport, card.trickId) },
                    // Latest is the newest twelve; the rest are on the Timeline.
                    onSeeAll = if (row.id == BagShelves.LATEST) onOpenTimeline else null,
                )
            }
            if (row.id == suggestionsAfter) suggestions()
        }

        // §15: the runs the rider filmed, as opposed to the tricks they
        // landed. A train is not a sticker in a variant row -- it is several
        // people's clips at once -- so it gets a row of its own, and opens
        // the train rather than the player.
        if (state.trains.isNotEmpty()) {
            item(key = "trains") {
                Column {
                    SectionHeader(stringResource(R.string.section_trains), Modifier.padding(horizontal = 12.dp))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
                    ) {
                        items(state.trains, key = { it.trainId }) { card ->
                            TrainCard(card = card, onClick = { onOpenTrain(card.trainId) })
                        }
                    }
                }
            }
        }

        if (state.workingGoals.isNotEmpty()) {
            item(key = "goals") {
                Column(Modifier.padding(horizontal = 12.dp)) {
                    if (state.working.isEmpty()) SectionHeader(stringResource(R.string.section_working))
                    state.workingGoals.forEach { goal ->
                        GoalRow(goal = goal, onClick = { onOpenTrick(sport, goal.trickId) })
                    }
                }
            }
        }

        item(key = "fab-room") { Spacer(Modifier.height(88.dp)) }
    }
}

/**
 * Where the Bag's LazyColumn puts a row, counting the items drawn before it.
 * Only used to bring a row back into view after the player.
 */
private fun bagItemIndex(
    rows: List<BagRow>,
    shelfId: String,
    suggestionsAfter: String?,
    hasUpNext: Boolean,
    hasAlmost: Boolean,
): Int? {
    val suggestionItems = (if (hasUpNext) 1 else 0) + (if (hasAlmost) 1 else 0)
    var index = if (suggestionsAfter == null) suggestionItems else 0
    rows.forEach { row ->
        if (row.id == shelfId) return index
        index += 1
        if (row.id == suggestionsAfter) index += suggestionItems
    }
    return null
}

/** Where a Bag player was left: the sport, the row and the clip. */
data class BagReturn(val sportId: String, val shelfId: String, val clipId: String) {
    fun encode(): String = listOf(sportId, shelfId, clipId).joinToString(SEPARATOR)

    companion object {
        private const val SEPARATOR = "\n"

        fun decode(value: String?): BagReturn? {
            val parts = value?.split(SEPARATOR) ?: return null
            if (parts.size != 3 || parts.any { it.isBlank() }) return null
            return BagReturn(parts[0], parts[1], parts[2])
        }
    }
}

/**
 * One section of clips: its title, and its cards in a row that scrolls
 * sideways (§5). The player shows the same row under the same title.
 */
@Composable
private fun ClipRow(
    row: BagRow,
    focusClipId: String?,
    onFocused: () -> Unit,
    onOpen: (StickerCardUi) -> Unit,
    onOpenTrick: (StickerCardUi) -> Unit,
    onSeeAll: (() -> Unit)?,
) {
    val rowState = rememberLazyListState()
    LaunchedEffect(focusClipId) {
        if (focusClipId == null) return@LaunchedEffect
        val index = row.cards.indexOfFirst { it.claimId == focusClipId }
        if (index >= 0 && rowState.layoutInfo.visibleItemsInfo.none { it.key == focusClipId }) {
            rowState.scrollToItem(index)
        }
        onFocused()
    }
    Column {
        SectionHeader(row.title, Modifier.padding(horizontal = 12.dp))
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
        ) {
            items(row.cards, key = { it.claimId }) { card ->
                Box(Modifier.width(ROW_CARD_WIDTH)) {
                    StickerCard(card = card, onClick = { onOpen(card) }, onOpenTrick = { onOpenTrick(card) })
                }
            }
            if (onSeeAll != null) {
                item(key = "see-all") { SeeAllCard(onClick = onSeeAll) }
            }
        }
    }
}

/** The end of the Latest row: the Timeline has the rest. */
@Composable
private fun SeeAllCard(onClick: () -> Unit) {
    Card(
        onClick = onClick,
        // About as tall as a sticker card: the square, and its two lines under it.
        modifier = Modifier.width(ROW_CARD_WIDTH).height(ROW_CARD_WIDTH + 56.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Filled.ChevronRight, contentDescription = null, modifier = Modifier.size(32.dp))
            Text(stringResource(R.string.bag_see_all), style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun SuggestionRow(
    suggestions: List<SuggestionCardUi>,
    sport: Sport,
    onOpenTrick: (Sport, String) -> Unit,
    /** Null for the rows that keep no menu: "almost in the bag" and the starters. */
    onAction: ((SuggestionAction) -> Unit)?,
    /** Trick id to the first tutorial for it (§32a); a card whose trick has one shows a "Tutorial" chip. */
    tutorialFirst: Map<String, FirstTutorial> = emptyMap(),
) {
    val openTutorial = LocalOpenTutorial.current
    val openUploadedTutorial = LocalOpenUploadedTutorial.current
    val open: (FirstTutorial) -> Unit = { first ->
        when (first) {
            is FirstTutorial.Link -> openTutorial(first.url)
            is FirstTutorial.Upload -> TutorialUploads.idOf(first.tutorial)?.let { openUploadedTutorial(first.tutorial.fromPubkey, it) }
        }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Keyed by the suggestion's own [Suggestion.rowKey]: "almost in the
        // bag" is one row per variant, and two variants of the same trick and
        // context differ only by their modifiers.
        items(suggestions, key = { it.rowKey }) { card ->
            SuggestionCard(
                card = card,
                onClick = { onOpenTrick(sport, card.suggestion.trickId) },
                onAction = onAction,
                tutorial = tutorialFirst[card.suggestion.trickId],
                onOpenTutorial = open,
            )
        }
    }
}

@Composable
private fun SuggestionCard(
    card: SuggestionCardUi,
    onClick: () -> Unit,
    onAction: ((SuggestionAction) -> Unit)?,
    tutorial: FirstTutorial? = null,
    onOpenTutorial: (FirstTutorial) -> Unit = {},
) {
    Card(modifier = Modifier.width(200.dp).combinedClickable(onClick = onClick)) {
        Column(Modifier.padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(top = 2.dp),
                )
                if (onAction != null && card.actions.isNotEmpty()) {
                    SuggestionMenuButton(card.actions, onAction)
                }
            }
            val friend = card.friend
            if (friend == null && card.suggestion.reason.isNotBlank()) {
                Text(
                    text = card.suggestion.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else if (friend != null) {
                // "<name> wants to see:", then the variant, then the note in quotes.
                Text(
                    text = card.suggestion.reason,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (friend.note.isNotBlank()) {
                    Text(
                        text = "\u201C${friend.note}\u201D",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (friend.taken) {
                    Text(
                        text = stringResource(R.string.friend_suggestion_on_it),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            // §32: the suggested trick has a tutorial, the rider's own or a friend's; the card is otherwise as it was.
            if (tutorial != null) {
                AssistChip(
                    onClick = { onOpenTutorial(tutorial) },
                    label = { Text(stringResource(R.string.tutorial_chip)) },
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

/** "Ledge" reads as "No ledge near me" and "Ollie" as "Not interested in the ollie"; an initialism such as "BMX park" keeps its capitals. */
private fun lowerFirst(name: String): String =
    if (name.length > 1 && name[1].isUpperCase()) name else name.replaceFirstChar { it.lowercase() }

/** The small overflow button in a suggestion card's corner. */
@Composable
private fun SuggestionMenuButton(actions: List<SuggestionAction>, onAction: (SuggestionAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(
                Icons.Filled.MoreVert,
                contentDescription = stringResource(R.string.suggestion_more),
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            actions.forEach { action ->
                DropdownMenuItem(
                    text = { Text(suggestionActionLabel(action)) },
                    onClick = {
                        open = false
                        onAction(action)
                    },
                )
            }
        }
    }
}

@Composable
private fun suggestionActionLabel(action: SuggestionAction): String = when (action) {
    is SuggestionAction.HideTrick -> stringResource(R.string.suggestion_not_interested, lowerFirst(action.trickName))
    is SuggestionAction.HideContext -> stringResource(R.string.suggestion_no_context, lowerFirst(action.contextName))
    is SuggestionAction.StopWorking -> stringResource(R.string.suggestion_stop_working)
    is SuggestionAction.TakeOn -> stringResource(R.string.suggestion_take_on)
    is SuggestionAction.MakeGame -> stringResource(R.string.suggestion_make_game)
    is SuggestionAction.DismissFriend -> stringResource(R.string.suggestion_dismiss)
    is SuggestionAction.MuteFriend -> stringResource(R.string.suggestion_mute_friend, action.friendName)
}

/** One train in the Bag: the run's own sticker, and how many riders were in it. */
@Composable
private fun TrainCard(card: TrainCardUi, onClick: () -> Unit) {
    Card(modifier = Modifier.width(140.dp).combinedClickable(onClick = onClick)) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant)) {
                if (card.stickerPath != null) {
                    AsyncImage(
                        model = File(card.stickerPath),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Column(Modifier.padding(8.dp)) {
                Text(
                    card.title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.train_card_riders, card.riderCount, card.segmentCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GoalRow(goal: GoalCardUi, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Flag, contentDescription = null, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(goal.trickName, style = MaterialTheme.typography.labelLarge)
                Text(
                    goal.contextName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.Filled.ChevronRight, contentDescription = null)
        }
    }
}

@Composable
private fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(top = 8.dp, bottom = 4.dp),
    )
}

/**
 * The Bag's sticker as the app's one clip card ([ClipCard], regular width):
 * a landed clip wears its variant's state, a not-landed one its own word
 * (Bail, Fail or Sketchy). The (i) is a button in the caption, not a disc over
 * the sticker's printed name; a long press opens the trick page too.
 */
@Composable
internal fun StickerCard(
    card: StickerCardUi,
    onClick: () -> Unit,
    onOpenTrick: () -> Unit = {},
    width: ClipCardWidth = ClipCardWidth.REGULAR,
) {
    ClipCard(
        title = card.trickName,
        subtitle = (card.modifierNames + card.contextName).filter { it.isNotBlank() }.joinToString(" · "),
        width = width,
        onClick = onClick,
        onLongClick = onOpenTrick,
        onInfo = onOpenTrick,
        badge = {
            // §14 and §20a: a not-landed clip wears its own word -- Bail
            // or Fail -- because the state badge would say "Working",
            // which is not what this is, and a single bail badge said
            // "Bail" over a fail.
            if (card.outcome.isAttempt) {
                OutcomeBadge(card.outcome)
            } else {
                StateBadge(state = card.state)
            }
        },
    ) {
        // The caption names it: described again, TalkBack said it twice.
        ClipPicture(File(card.stickerPath), null)
    }
}

@Composable
internal fun StateBadge(state: ProgressionState, modifier: Modifier = Modifier) {
    val (label, colour) = when (state) {
        ProgressionState.IN_THE_BAG -> stringResource(R.string.badge_in_the_bag) to MaterialTheme.colorScheme.primary
        ProgressionState.LANDED -> stringResource(R.string.badge_landed) to MaterialTheme.colorScheme.tertiary
        ProgressionState.ATTEMPTING -> stringResource(R.string.badge_working) to MaterialTheme.colorScheme.secondary
        ProgressionState.UNATTEMPTED -> stringResource(R.string.badge_working) to MaterialTheme.colorScheme.outline
    }
    Surface(
        color = colour,
        shape = RoundedCornerShape(50),
        modifier = modifier,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun SportCollectionEmptyState(starters: List<SuggestionCardUi>, sport: Sport, onOpenTrick: (Sport, String) -> Unit) {
    Column(modifier = Modifier.fillMaxSize().padding(32.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                imageVector = Icons.Filled.VideoLibrary,
                contentDescription = null,
                modifier = Modifier.padding(bottom = 16.dp).size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.bag_empty),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
        }
        if (starters.isNotEmpty()) {
            SectionHeader(stringResource(R.string.section_try_these_first))
            SuggestionRow(starters, sport, onOpenTrick, null)
        }
    }
}

/**
 * The Bag with no sports on.
 *
 * Reachable now that turning the last sport off in Settings no longer throws
 * the rider back into onboarding: zero sports is a state the app is allowed to
 * be in, and this is what it looks like. The button is here because the row
 * that would fix it is several taps away and the rider has just come from it.
 */
@Composable
private fun EmptySportsState(onOpenSettings: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.no_sports_enabled),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(16.dp))
        Button(onClick = onOpenSettings) { Text(stringResource(R.string.choose_sports)) }
    }
}
