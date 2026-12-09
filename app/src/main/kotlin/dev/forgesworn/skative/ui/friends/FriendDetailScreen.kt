@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.friends

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.brands.RidesForRow
import dev.forgesworn.skative.ui.brands.rememberSponsorships
import dev.forgesworn.skative.ui.player.PlayerDeck
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.ui.common.FlagGate
import dev.forgesworn.skative.ui.common.ROW_CARD_WIDTH
import dev.forgesworn.skative.ui.feed.FeedRow
import dev.forgesworn.skative.ui.feed.FeedShelves
import dev.forgesworn.skative.ui.feed.FriendClipCard
import dev.forgesworn.skative.ui.support.rememberSupporters

/** One friend: who they are, what they have published, and the way out. */
@Composable
fun FriendDetailScreen(
    pubkey: String,
    onBack: () -> Unit,
    /** Their clips, as the player's deck for this one author (§20b). */
    onOpenDeck: (PlayerDeck) -> Unit,
    onWitnessVouch: (String) -> Unit,
    /** The sports a challenge can be opened in; see [FriendsScreen]. */
    enabledSports: List<Sport>,
    /** A sport to open the challenge dialog in as soon as the page is up ("Make it a game" on a suggestion). */
    openChallengeIn: Sport? = null,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: FriendsViewModel = viewModel(factory = FriendsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val detailModel: FriendDetailViewModel = viewModel(factory = FriendDetailViewModel.factory(application, pubkey))
    val detail by detailModel.state.collectAsStateWithLifecycle()
    val friend = state.friends.firstOrNull { it.pubkey.equals(pubkey, ignoreCase = true) }
    // One row, "Recent clips" (navigation overhaul §3): the shelf the player
    // pages through when a card here is tapped, from the same function.
    val recentTitle = stringResource(R.string.player_row_recent_clips)
    val recent = FeedShelves.friendPage(state.feed, pubkey, recentTitle).firstOrNull()
    val byAddress = state.feed.associateBy { it.address }
    val supporters = rememberSupporters()
    var renaming by remember { mutableStateOf(false) }
    val snackbars = remember { SnackbarHostState() }
    var challengeSport by remember { mutableStateOf(openChallengeIn ?: enabledSports.firstOrNull() ?: Sport.entries.first()) }
    // A challenge dialog that came with the route opens once the roster has
    // the friend in it, and not again after a rotation.
    var openedFromRoute by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(friend?.pubkey, openChallengeIn) {
        if (friend != null && openChallengeIn != null && !openedFromRoute) {
            openedFromRoute = true
            viewModel.challenge(friend)
        }
    }
    // Until the roster has them: no name to use, so a plain "this rider".
    val friendName = friend?.displayName ?: stringResource(R.string.friend_fallback_them)
    var suggesting by remember { mutableStateOf(false) }
    // Set by "Challenge with this": the dialog says which trick they had in mind.
    var challengeHint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.message, state.error, detail.message) {
        val text = state.error ?: state.message ?: detail.message
        if (text != null) {
            snackbars.showSnackbar(text)
            viewModel.dismissMessage()
            detailModel.dismissMessage()
        }
    }
    val challengeHintFor: (SharedRowUi) -> Unit = { row ->
        friend?.let {
            challengeSport = row.key.sport.takeIf { sport -> sport in enabledSports } ?: challengeSport
            challengeHint = application.getString(R.string.game_challenge_hint, row.label)
            viewModel.challenge(it)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbars) },
        topBar = {
            TopAppBar(
                title = { Text(friend?.displayName ?: "Friend") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = friend?.npub ?: pubkey,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                friend?.nip05?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                // §5, review round 6 gap survey item 9: how many sessions a
                // QR scan has actually marked the two of you present at.
                state.sessionsTogether.entries
                    .firstOrNull { (key, _) -> key.equals(pubkey, ignoreCase = true) }
                    ?.value
                    ?.takeIf { it > 0 }
                    ?.let { count ->
                        Text(
                            "Sessions together: $count",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                // §17: the brands that have said this rider rides for them.
                // Never their own word -- SponsorshipResolver refuses that --
                // so an empty row here means nobody has confirmed anything.
                RidesForRow(rememberSponsorships(pubkey))
                Text(
                    text = when (friend?.source?.name) {
                        "SIGNET" -> "My Signet · " + if (friend?.tier == "kin") "Kin" else "Kith"
                        "QR" -> "Added in person, by code."
                        "NIP05" -> "Added by NIP-05, key pinned."
                        else -> ""
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { renaming = true }) { Text("Rename") }
                    val context = LocalContext.current
                    OutlinedButton(onClick = { dev.forgesworn.skative.ui.identity.openMySignet(context) }) { Text("Manage in My Signet") }
                }
                Button(enabled = friend != null, onClick = { challengeHint = null; friend?.let(viewModel::challenge) }) {
                    Text(stringResource(R.string.game_challenge))
                }
                OutlinedButton(enabled = friend != null, onClick = { suggesting = true }) {
                    Text(stringResource(R.string.friend_suggest_button))
                }
                OutlinedButton(enabled = friend != null, onClick = { onWitnessVouch(pubkey) }) { Text("I saw them land something") }
                OutlinedButton(enabled = friend != null, onClick = { viewModel.markPresentToday(pubkey) }) { Text("They're here with me") }
                }
            }

            sharedSections(
                friendName = friendName,
                shared = detail.shared,
                notYetYours = detail.notYetYours,
                canChallenge = friend != null,
                onChallengeWith = challengeHintFor,
                onAddToWorkingOn = { row -> detailModel.addToWorkingOn(row.key, row.label) },
            )

            sentSection(
                friendName = friendName,
                sent = detail.sent,
                onTakeBack = detailModel::takeBack,
            )

            if (recent == null) {
                item(key = "claims-title") {
                    Text(recentTitle, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
                }
                item(key = "claims-empty") { Text("Nothing from them yet.", style = MaterialTheme.typography.bodyMedium) }
            } else {
                item(key = "claims-row") {
                    // The row runs to the screen's edges, past the list's own padding.
                    FeedRow(
                        shelf = recent,
                        focusClipId = null,
                        onFocused = {},
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) { address ->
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
                                        rider = friend?.displayName ?: shortIdentifier(claim.authorPubkey),
                                        supporter = supporters[claim.authorPubkey.lowercase()],
                                        onClick = { onOpenDeck(PlayerDeck.friendsOf(pubkey, address)) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (suggesting) {
        SuggestSheet(
            friendName = friendName,
            enabledSports = enabledSports,
            waiting = detail.waiting,
            onSend = { draft ->
                suggesting = false
                detailModel.send(draft, friendName)
            },
            onDismiss = { suggesting = false },
        )
    }

    state.challenging?.let { challenged ->
        ChallengeDialog(
            friend = challenged,
            tries = state.challengeTries,
            liveOnly = state.challengeLiveOnly,
            enabledSports = enabledSports,
            selectedSport = challengeSport,
            onSportChanged = { challengeSport = it },
            onTriesChanged = viewModel::onChallengeTriesChanged,
            onLiveOnlyChanged = viewModel::onChallengeLiveOnlyChanged,
            onSend = { viewModel.sendChallenge(challengeSport) },
            onDismiss = { viewModel.challenge(null) },
            hint = challengeHint,
            word = state.challengeWord,
            customWord = state.challengeCustomWord,
            customRefused = state.challengeCustomRefused,
            onWordChanged = viewModel::onChallengeWordChanged,
            onCustomWordChanged = viewModel::onChallengeCustomWordChanged,
        )
    }

    if (renaming) {
        // Local only: this label is never sent anywhere, and never
        // overwritten by their next QR scan or NIP-05 lookup (§35 session 3).
        var draft by remember(friend?.pubkey) { mutableStateOf(friend?.localName.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename ${friend?.wireName ?: "this friend"}") },
            text = {
                Column {
                    Text(
                        "Only you see this. It never goes to them or anyone else.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        renaming = false
                        viewModel.rename(pubkey, draft)
                    },
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
}

/**
 * "What they've shared" and "They've landed, you haven't": the friend's landed
 * variants by sport, and the ones the rider has no landed claim of, each with a
 * way to do something about it.
 */
private fun LazyListScope.sharedSections(
    friendName: String,
    shared: List<SharedGroupUi>,
    notYetYours: List<SharedGroupUi>,
    canChallenge: Boolean,
    onChallengeWith: (SharedRowUi) -> Unit,
    onAddToWorkingOn: (SharedRowUi) -> Unit,
) {
    item(key = "shared-title") {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(top = 8.dp)) {
            Text(stringResource(R.string.friend_shared_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.friend_shared_caption, friendName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (shared.isEmpty()) {
        item(key = "shared-none") {
            Text(stringResource(R.string.friend_shared_none, friendName), style = MaterialTheme.typography.bodyMedium)
        }
    }
    shared.forEach { group ->
        item(key = "shared-sport-${group.sport.id}") { SportLabel(group.sport) }
        items(group.rows, key = { "shared-${it.key}" }) { row ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(row.label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                if (row.times > 1) {
                    Text(
                        FriendShared.timesMark(row.times),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (notYetYours.isNotEmpty()) {
        item(key = "not-yours-title") {
            Text(
                stringResource(R.string.friend_not_yours_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        notYetYours.forEach { group ->
            item(key = "not-yours-sport-${group.sport.id}") { SportLabel(group.sport) }
            items(group.rows, key = { "not-yours-${it.key}" }) { row ->
                Column {
                    Text(row.label, style = MaterialTheme.typography.bodyMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(enabled = canChallenge, onClick = { onChallengeWith(row) }) {
                            Text(stringResource(R.string.friend_challenge_with_this))
                        }
                        TextButton(onClick = { onAddToWorkingOn(row) }) {
                            Text(stringResource(R.string.friend_add_to_working_on))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SportLabel(sport: Sport) {
    Text(
        "${sport.emoji} ${sport.displayName}",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** "Your suggestions to <name>": what the rider sent, where each has got to, and a way to take one back. */
private fun LazyListScope.sentSection(
    friendName: String,
    sent: List<SentRowUi>,
    onTakeBack: (String) -> Unit,
) {
    if (sent.isEmpty()) return
    item(key = "sent-title") {
        Text(
            stringResource(R.string.sent_title, friendName),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    items(sent, key = { "sent-${it.id}" }) { row ->
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(row.label, style = MaterialTheme.typography.bodyMedium)
                if (row.note.isNotBlank()) {
                    Text(
                        "\u201C${row.note}\u201D",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = when (val line = row.line) {
                        SentLine.Waiting -> stringResource(R.string.sent_waiting)
                        SentLine.NoWord -> stringResource(R.string.sent_no_word)
                        is SentLine.Landed -> stringResource(R.string.sent_landed, line.onDate)
                        SentLine.DidNotSend -> stringResource(R.string.sent_did_not_send)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { onTakeBack(row.id) }) {
                Text(stringResource(if (row.line is SentLine.Landed) R.string.sent_remove else R.string.sent_take_back))
            }
        }
    }
}
