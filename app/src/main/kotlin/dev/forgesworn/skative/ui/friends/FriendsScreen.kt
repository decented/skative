@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.friends

import android.app.Application
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R
import dev.forgesworn.skative.contacts.contactsConnected
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.GameSilence
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.social.displayNameFor
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters
import dev.forgesworn.skative.ui.common.QrCode
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.common.SettingsGear

/**
 * The Friends tab: the people, the games and the clips offered to the rider.
 *
 * What the people have been landing is the Feed tab's now (navigation
 * overhaul §5), so this opens straight on the people.
 */
@Composable
fun FriendsScreen(
    onScan: () -> Unit,
    onOpenFriend: (String) -> Unit,
    /** One game of SKATE by post, by its id (§19). */
    onOpenGame: (String) -> Unit,
    /** The gear at the right end of the header (decisions §55). */
    onOpenSettings: () -> Unit,
    /**
     * The sports a challenge can be opened in.
     *
     * Handed in rather than read here, because the enabled set lives with the
     * navigation host. §35 review: previously only a guess (the first
     * enabled sport) reached the dialog at all, so a rider with more than
     * one sport had no way to challenge a friend in the other one; now the
     * dialog offers a real choice whenever there is one.
     */
    enabledSports: List<Sport>,
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: FriendsViewModel = viewModel(factory = FriendsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }
    var selectedChallengeSport by remember { mutableStateOf(enabledSports.firstOrNull() ?: Sport.entries.first()) }

    val container = remember { SkativeContainer.get(application) }
    val directory by container.contacts.state.collectAsStateWithLifecycle()
    // Refresh remains screen-wide even when the compact connection row is scrolled off screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshContacts()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val connected = contactsConnected(directory)
    val contactsNeedAttention = !connected || !directory.blocksAvailable || directory.busy ||
        directory.pairingLink != null || directory.error != null || directory.message != null
    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbars.showSnackbar(text)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Friends") },
                actions = {
                    IconButton(enabled = connected && !directory.busy, onClick = { viewModel.showMyQr(true); dev.forgesworn.skative.ui.identity.openMySignet(context) }) {
                        Icon(Icons.Filled.QrCode, contentDescription = "Show my code")
                    }
                    IconButton(enabled = connected, onClick = onScan) {
                        Icon(Icons.Filled.QrCodeScanner, contentDescription = "Scan a friend")
                    }
                    IconButton(enabled = !state.refreshing, onClick = viewModel::refresh) {
                        if (state.refreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp).semantics { contentDescription = "Refreshing" },
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                        }
                    }
                    SettingsGear(onOpenSettings)
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (contactsNeedAttention) ContactsPanel(container, directory)
            // §15: an offer is somebody waiting on an answer; the list shows
            // them first, under "Clips of you".
            FriendList(
                friends = state.friends,
                state = state,
                viewModel = viewModel,
                connected = connected,
                onScan = onScan,
                onOpenFriend = onOpenFriend,
                onOpenGame = onOpenGame,
                connectionPanel = {
                    if (!contactsNeedAttention) ContactsPanel(container, directory)
                },
            )
        }
    }

    if (state.showingMyQr) {
        dev.forgesworn.skative.ui.identity.SecureWhileShown()
        AlertDialog(
            onDismissRequest = { viewModel.showMyQr(false) },
            title = { Text("Your friend code") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    directory.inviteLink?.let { QrCode(contents = it) }
                        ?: Text("Waiting for My Signet. Open it to approve your invite.")
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "For one person. Finish in My Signet and compare the three words. Keep this code between you.",
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { viewModel.showMyQr(false) }) { Text("Done") } },
            dismissButton = { TextButton(onClick = { dev.forgesworn.skative.ui.identity.openMySignet(context) }) { Text("Open My Signet") } },
        )
    }

    state.challenging?.let { friend ->
        ChallengeDialog(
            friend = friend,
            tries = state.challengeTries,
            liveOnly = state.challengeLiveOnly,
            enabledSports = enabledSports,
            selectedSport = selectedChallengeSport,
            onSportChanged = { selectedChallengeSport = it },
            onTriesChanged = viewModel::onChallengeTriesChanged,
            onLiveOnlyChanged = viewModel::onChallengeLiveOnlyChanged,
            onSend = { viewModel.sendChallenge(selectedChallengeSport) },
            onDismiss = { viewModel.challenge(null) },
            bothBags = state.challengeBothBags,
            onBothBagsChanged = viewModel::onChallengeBothBagsChanged,
            word = state.challengeWord,
            customWord = state.challengeCustomWord,
            customRefused = state.challengeCustomRefused,
            onWordChanged = viewModel::onChallengeWordChanged,
            onCustomWordChanged = viewModel::onChallengeCustomWordChanged,
        )
    }

}

/** The small line under an empty Friends list: what to do next depends on whether contacts are connected. */
internal fun friendsEmptyHint(connected: Boolean): String =
    if (connected) "No friends yet. Use Show my code or Scan a friend."
    else "Connect your contacts above, then use the code buttons."

@Composable
private fun FriendList(
    friends: List<Friend>,
    state: FriendsUiState,
    viewModel: FriendsViewModel,
    connected: Boolean,
    onScan: () -> Unit,
    onOpenFriend: (String) -> Unit,
    onOpenGame: (String) -> Unit,
    connectionPanel: @Composable () -> Unit,
) {
    if (friends.isEmpty() && state.offers.isEmpty() && state.games.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "Kin and Kith from My Signet appear here. Private clips go to Kin. To add someone, swap an invite and compare three words in My Signet.",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
            Text(friendsEmptyHint(connected), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            connectionPanel()
        }
        return
    }
    val supporters = rememberSupporters()
    val names = state.friends.associate { it.pubkey.lowercase() to it.displayName }
    LazyColumn(Modifier.fillMaxSize()) {
        // §15: clips other people filmed of this rider, waiting on a yes or a
        // no. Above the friend list rather than in a tab of its own: an offer
        // expires in 30 days, and a tab nobody opens is how that happens.
        if (state.offers.isNotEmpty()) {
            item {
                Text(
                    "Clips of you",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            items(state.offers, key = { "offer-" + it.id }) { offer ->
                // The sticker is fetched when its row appears, not when the
                // offer arrives: the url is the filmer's, and an offer the
                // rider has not looked at should not have opened a socket.
                LaunchedEffect(offer.id) { viewModel.onOfferShown(offer.id) }
                OfferCard(
                    offer = offer,
                    filmerName = names[offer.filmerPubkey.lowercase()] ?: shortIdentifier(offer.filmerPubkey),
                    accepting = state.acceptingOfferId == offer.id,
                    progress = state.acceptProgress,
                    busy = state.acceptingOfferId != null,
                    onAccept = { viewModel.acceptOffer(offer.id) },
                    onDecline = { viewModel.declineOffer(offer.id) },
                )
            }
            item {
                androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 8.dp))
            }
        }
        // §19: the games, beside the offers, for the same reason -- somebody
        // is waiting on an answer, and a tab nobody opens is how a game goes
        // quiet for sixty days.
        gamesSection(state = state, onOpenGame = onOpenGame)

        items(friends, key = { it.pubkey }) { friend ->
            ListItem(
                headlineContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            friend.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // §14: riders get the badge too. Never "Cheapskate" --
                        // that is business-only, and only on a claimed listing.
                        SupporterBadge(supporters[friend.pubkey.lowercase()])
                    }
                },
                modifier = Modifier.clickable { onOpenFriend(friend.pubkey) }.padding(horizontal = 4.dp),
                trailingContent = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // §19: the loop that brings the second person in, one
                        // tap from the row of the person it needs.
                        TextButton(onClick = { viewModel.challenge(friend) }) {
                            Text(stringResource(R.string.game_challenge))
                        }
                    }
                },
            )
        }
        item(key = "contacts-connection") { connectionPanel() }
        item(key = "friends-bottom-space") { Spacer(Modifier.height(16.dp)) }
    }
}

/**
 * The games of SKATE, grouped by who owes a move (decisions-v0.2 §19).
 *
 * "Your move" first, always, because it is the only group the rider can do
 * anything about; "Their move" is a waiting room and "Finished" is a
 * scrapbook. A game with nothing in it for seven days says so on its row --
 * §19 asks for a reminder and this is it, derived from the last move's time
 * rather than swept by a worker that would need the phone switched on.
 */
private fun LazyListScope.gamesSection(state: FriendsUiState, onOpenGame: (String) -> Unit) {
    if (state.games.isEmpty()) return
    // §40: a game the opponent left is over even when its letters say
    // otherwise, so it belongs in "Finished" and never in "Your move".
    val mine = state.games.filter { !it.over && it.state.isTurnOf(state.me) }
    val theirs = state.games.filter { !it.over && !it.state.isTurnOf(state.me) }
    val done = state.games.filter { it.over }

    listOf(
        R.string.games_your_move to mine,
        R.string.games_their_move to theirs,
        R.string.games_finished to done,
    ).forEach { (heading, games) ->
        if (games.isEmpty()) return@forEach
        item(key = "games-heading-$heading") {
            Text(
                stringResource(heading),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        items(games, key = { "game-" + it.id }) { game ->
            GameRow(
                game = game,
                me = state.me,
                opponentName = displayNameFor(game.game.otherRider(state.me), state.friends),
                onOpen = { onOpenGame(game.id) },
            )
        }
    }
    item(key = "games-divider") {
        androidx.compose.material3.HorizontalDivider(Modifier.padding(vertical = 8.dp))
    }
}

/** One game's row: who, the letters, and whether it has gone quiet. */
@Composable
private fun GameRow(game: GameWithState, me: String, opponentName: String, onOpen: () -> Unit) {
    val now = System.currentTimeMillis()
    val idle = GameSilence.idleDays(game.lastActivityAt, now)
    ListItem(
        headlineContent = { Text(stringResource(R.string.game_title, opponentName, GameWords.displayName(game.game))) },
        supportingContent = {
            Column {
                Text(
                    text = stringResource(R.string.game_you) + "  " + game.state.scoreboardFor(me) +
                        "     " + opponentName + "  " +
                        game.state.scoreboardFor(game.game.otherRider(me)),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (game.game.pick == dev.forgesworn.skative.core.PickRule.BOTH_BAGS) {
                    Text(
                        stringResource(R.string.game_pick_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                when {
                    game.state.finished -> Unit
                    GameSilence.isAbandoned(game.lastActivityAt, now) -> Text(
                        stringResource(R.string.game_abandoned, idle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    GameSilence.needsReminder(game.lastActivityAt, now) -> Text(
                        stringResource(R.string.game_reminder, idle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    else -> Unit
                }
            }
        },
        modifier = Modifier.clickable(onClick = onOpen).padding(horizontal = 4.dp),
    )
}

/**
 * One clip offer (decisions-v0.2 §15).
 *
 * The sticker shown is decrypted from the offer's own encrypted frame, so the
 * rider can see what they are being offered without accepting it first; the
 * countdown is there because an offer that lapses is gone, and a rider who
 * meant to say yes should not find out by its absence.
 */
@Composable
private fun OfferCard(
    offer: dev.forgesworn.skative.social.InboxOffer,
    filmerName: String,
    accepting: Boolean,
    progress: Int,
    busy: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val daysLeft = offer.daysLeft(System.currentTimeMillis() / 1000)
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(56.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant,
                            androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                        ),
                ) {
                    offer.stickerPath?.let { path ->
                        AsyncImage(
                            model = java.io.File(path),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        offer.label ?: offer.trickId,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "Filmed by $filmerName" + (offer.performed?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (daysLeft > 0) "$daysLeft days to answer" else "Expires today",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (accepting) {
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { progress / 100f },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onAccept, enabled = !busy) { Text("Accept") }
                TextButton(onClick = onDecline, enabled = !busy) { Text("Decline") }
            }
            Text(
                "Accepting saves it to your bag, privately, marked as filmed by $filmerName. " +
                    "Declining sends nothing at all.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}
