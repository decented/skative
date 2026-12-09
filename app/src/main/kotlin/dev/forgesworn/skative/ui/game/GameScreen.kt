@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.game

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveFlag
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.PickStatus
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.player.PlayerDeck
import java.io.File

/**
 * One game of SKATE by post (decisions-v0.2 §19).
 *
 * The screen is a scoreboard, a list of moves and, when it is the rider's
 * turn, two buttons. Three things about it are the feature rather than the
 * decoration:
 *
 * - **the letters are drawn as letters.** "S K _ _ _" is how a skater keeps
 *   score at a park and it is instantly legible from across a room; "2/5"
 *   is a database talking;
 * - **every move says how it was made.** Live or From the bag, on every row,
 *   because §19's whole evidence story is that difference and burying it
 *   would leave the app quietly implying they are the same thing;
 * - **a flagged move is shown, greyed, with the reason in words.** A move the
 *   rules ignore is not hidden: the two riders are the only referees there
 *   are, and they cannot arbitrate what the app will not show them.
 */
@Composable
fun GameScreen(
    gameId: String,
    onBack: () -> Unit,
    onOpenDeck: (PlayerDeck) -> Unit,
    /** §19's live move: one take, sent when recording stops. */
    onRecordLive: (String) -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: GameViewModel = viewModel(
        key = "game-$gameId",
        factory = GameViewModel.factory(application, gameId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }
    var confirmDelete by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }

    LaunchedEffect(state.missing) { if (state.missing) onBack() }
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
                title = {
                    // The game's own word (§19b), so nothing to say until the game has loaded.
                    state.game?.let { game ->
                        Text(
                            stringResource(R.string.game_title, state.opponentName, GameWords.displayName(game)),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { moreOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.ux_game_actions))
                        }
                        DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.game_hide)) },
                                onClick = { moreOpen = false; viewModel.hide(); onBack() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.game_delete)) },
                                onClick = { moreOpen = false; confirmDelete = true },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        val game = state.game
        val derived = state.state
        if (state.loading || game == null || derived == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 32.dp),
        ) {
            item {
                Scoreboard(
                    state = derived,
                    me = state.me,
                    opponentName = state.opponentName,
                )
            }
            item {
                TurnLine(state = state, derived = derived)
            }
            if (derived.game.pick == dev.forgesworn.skative.core.PickRule.BOTH_BAGS && state.leftByPubkey == null) {
                item {
                    PickPanel(
                        state = state,
                        derived = derived,
                        onShare = viewModel::shareBag,
                        onSetOwnTrick = viewModel::setOwnTrick,
                        onLeave = {
                            viewModel.delete()
                            onBack()
                        },
                    )
                }
            }
            if (state.myTurn && !state.pickBlocksMove) {
                item {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (state.bagAllowed) {
                            OutlinedButton(
                                onClick = { viewModel.openPicker(true) },
                                enabled = !state.busy,
                            ) { Text(stringResource(R.string.game_from_the_bag)) }
                        }
                        Button(onClick = { onRecordLive(gameId) }, enabled = !state.busy) {
                            Icon(Icons.Filled.Videocam, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
                            Text(stringResource(R.string.game_live))
                        }
                    }
                }
            }
            item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }

            if (state.moves.isEmpty()) {
                item {
                    Text(
                        stringResource(R.string.game_no_moves),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            // Keyed on the claim rather than on the index: two moves can
            // genuinely claim one index -- both phones offline, both making
            // move 4 -- and the list would then have two rows with one key.
            items(state.moves, key = { "move-" + it.derived.move.claimAddress }) { row ->
                MoveCard(
                    row = row,
                    opponentName = state.opponentName,
                    canAsk = !row.mine && !state.busy,
                    onOpen = {
                        if (row.mine) {
                            row.claimId?.let { onOpenDeck(PlayerDeck.clip(it, dev.forgesworn.skative.ui.player.ClipOrigin.GAME)) }
                        } else {
                            onOpenDeck(PlayerDeck.friends(row.derived.move.claimAddress))
                        }
                    },
                    onAskAngle = { viewModel.startAngleAsk(row.index) },
                )
            }
        }
    }

    if (state.showingPicker) {
        ClipPicker(state = state, onPick = viewModel::playFromBag, onDismiss = { viewModel.openPicker(false) })
    }

    state.askingAngleFor?.let { moveIndex ->
        AngleDialog(
            opponentName = state.opponentName,
            note = state.angleNote,
            onNoteChanged = viewModel::onAngleNoteChanged,
            onSend = viewModel::sendAngleAsk,
            onDismiss = { viewModel.startAngleAsk(null) },
            moveIndex = moveIndex,
        )
    }

    if (confirmDelete) {
        val ownClips = state.moves.count { it.mine }
        val opponentClips = state.moves.count { !it.mine }
        val running = state.leftByPubkey == null && state.state?.finished != true
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.game_delete_title)) },
            text = {
                Text(
                    if (running) {
                        stringResource(R.string.game_delete_body_running, state.opponentName, ownClips, opponentClips)
                    } else {
                        stringResource(R.string.game_delete_body_finished, ownClips, opponentClips)
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.delete()
                        onBack()
                    },
                ) { Text(stringResource(R.string.game_delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/**
 * "S K _ _ _" against "_ _ _ _ _", the way it is kept at a park.
 *
 * The rider's own side is drawn first and named "You", because a scoreboard
 * you have to work out which half is yours is not one.
 */
@Composable
private fun Scoreboard(state: GameState, me: String, opponentName: String) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ScoreRow(stringResource(R.string.game_you), state.scoreboardFor(me))
        ScoreRow(opponentName, state.scoreboardFor(state.game.otherRider(me)))
    }
}

@Composable
private fun ScoreRow(name: String, letters: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = letters,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * A random trick from both bags (§19a): what the game is waiting for, or the
 * trick it picked. The disclosure line sits on the accept button, as it sits
 * under the challenger's switch.
 */
@Composable
private fun PickPanel(
    state: GameUiState,
    derived: GameState,
    onShare: () -> Unit,
    onSetOwnTrick: () -> Unit,
    onLeave: () -> Unit,
) {
    val caption: @Composable (String) -> Unit = { text ->
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        caption(stringResource(R.string.game_pick_badge))
        when (derived.pickStatus) {
            PickStatus.AWAITING_BAG -> if (state.challenged) {
                val preview = state.sharePreview
                // Deviation 2: the challenger did not wait, so the first set
                // is theirs, and the opponent is told before sharing.
                if (derived.moves.any { it.counted }) {
                    Text(
                        stringResource(R.string.game_pick_challenger_set_first, state.opponentName),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                when {
                    // Nothing to accept (the challenge came without a bag, or
                    // the preview failed): leaving is still a way out (review P3-1).
                    preview == null -> TextButton(onClick = onLeave, enabled = !state.busy) {
                        Text(stringResource(R.string.game_pick_leave))
                    }
                    preview.isEmpty -> {
                        Text(stringResource(R.string.game_pick_nothing_in_common), style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {}, enabled = false) { Text(stringResource(R.string.game_pick_accept)) }
                            TextButton(onClick = onLeave, enabled = !state.busy) {
                                Text(stringResource(R.string.game_pick_leave))
                            }
                        }
                    }
                    else -> {
                        Button(onClick = onShare, enabled = !state.busy) { Text(stringResource(R.string.game_pick_accept)) }
                        caption(stringResource(R.string.game_pick_disclosure, state.opponentName))
                    }
                }
            } else {
                Text(stringResource(R.string.game_pick_waiting, state.opponentName), style = MaterialTheme.typography.bodyMedium)
                if (state.myTurn && !state.settingOwnTrick) {
                    TextButton(onClick = onSetOwnTrick) { Text(stringResource(R.string.game_pick_dont_wait)) }
                    caption(stringResource(R.string.game_pick_dont_wait_caption, state.opponentName))
                }
            }
            PickStatus.ACTIVE -> {
                val label = state.pickLabel
                when {
                    derived.finished || derived.turnRole != MoveRole.SET -> Unit
                    // The seed is the last mover's clip hash: theirs for this
                    // rider's set (one that never came is setter's choice),
                    // this rider's own while it is still uploading.
                    label == null && derived.pickWaitingOnUpload -> if (state.myTurn) {
                        caption(stringResource(R.string.game_pick_no_seed, state.opponentName))
                    } else {
                        caption(stringResource(R.string.game_pick_waiting_upload, state.opponentName))
                    }
                    label == null -> Unit
                    state.myTurn -> Unit // TurnLine already gives the selected variant as the instruction.
                    else -> Text(
                        stringResource(R.string.game_pick_their_trick, state.opponentName, label),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (label != null && !derived.finished && derived.turnRole == MoveRole.SET) {
                    when (derived.pickRepeatCount) {
                        0 -> Unit
                        1 -> caption(stringResource(R.string.game_pick_second))
                        2 -> caption(stringResource(R.string.game_pick_third))
                        else -> caption(stringResource(R.string.game_pick_nth, derived.pickRepeatCount + 1))
                    }
                }
            }
            PickStatus.DECLINED -> if (!state.challenged) {
                caption(stringResource(R.string.game_pick_declined, state.opponentName))
            }
            PickStatus.UNPLAYABLE -> caption(stringResource(R.string.game_pick_unplayable))
            PickStatus.OFF -> Unit
        }
    }
}

/** Whose move it is and what it has to be, in one sentence. */
@Composable
private fun TurnLine(state: GameUiState, derived: GameState) {
    val text = when {
        // §40: the opponent forfeited by deleting their copy. Said plainly,
        // ahead of whatever the letters themselves would otherwise say.
        state.leftByPubkey != null -> stringResource(R.string.game_left_by_them, state.opponentName)
        derived.finished && derived.winner?.equals(state.me, ignoreCase = true) == true ->
            stringResource(R.string.game_won)
        derived.finished -> stringResource(R.string.game_lost, state.opponentName)
        !state.myTurn -> stringResource(R.string.game_turn_theirs, state.opponentName)
        derived.turnRole == MoveRole.MATCH ->
            stringResource(R.string.game_turn_match, derived.setLabel.orEmpty())
        state.turnTargetLabel != null ->
            stringResource(R.string.ux_game_turn_target, state.turnTargetLabel ?: "")
        else -> stringResource(R.string.game_turn_set)
    }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        // Only worth saying when the game allows more than one, which is the
        // case a rider will not be expecting.
        if (state.myTurn && derived.game.tries > 1 && derived.turnRole == MoveRole.MATCH) {
            Text(
                stringResource(R.string.game_tries_left, derived.triesUsed + 1, derived.game.tries),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (derived.game.mode == dev.forgesworn.skative.core.GameMode.LIVE) {
            Text(
                stringResource(R.string.game_mode_live_caption),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MoveCard(
    row: MoveRow,
    opponentName: String,
    canAsk: Boolean,
    onOpen: () -> Unit,
    onAskAngle: () -> Unit,
) {
    val move = row.derived.move
    Card(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(56.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    val thumb = row.thumbnailPath?.let(::File)?.takeIf { it.exists() }
                    if (thumb != null) {
                        AsyncImage(
                            model = thumb,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        // The opponent's move is an encrypted blob until the
                        // player fetches and opens it, exactly as a friend's
                        // clip is anywhere else in the app.
                        Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            move.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.size(6.dp))
                        OutcomeBadge(move.outcome)
                    }
                    Text(
                        text = listOf(
                            stringResource(R.string.game_move_number, move.index + 1),
                            if (row.mine) stringResource(R.string.game_you) else opponentName,
                            if (move.role == MoveRole.SET) "set" else "match",
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                ModeBadge(move.mode)
            }

            row.derived.flags.forEach { flag -> FlagLine(flag) }
            if (row.derived.letterTo != null) {
                Text(
                    text = if (row.mine) {
                        stringResource(R.string.game_letter_yours)
                    } else {
                        stringResource(R.string.game_letter_theirs, opponentName)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (row.questioned) {
                Text(
                    stringResource(R.string.game_angle_asked),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (canAsk) {
                TextButton(onClick = onAskAngle) { Text(stringResource(R.string.game_ask_angle)) }
            }
        }
    }
}

/** §19: every move says whether it was one take or a clip out of the bag. */
@Composable
private fun ModeBadge(mode: MoveMode) {
    val label = when (mode) {
        MoveMode.LIVE -> R.string.game_badge_live
        MoveMode.COLLECTION -> R.string.game_badge_bag
    }
    Surface(
        color = if (mode == MoveMode.LIVE) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceVariant
        },
        shape = RoundedCornerShape(50),
    ) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

/**
 * Why a move does not count, or why it is worth a second look.
 *
 * In words rather than an icon: "out of turn" and "filmed first" mean quite
 * different things -- one is the rules and one is evidence -- and a single
 * warning triangle for both would say neither.
 */
@Composable
private fun FlagLine(flag: MoveFlag) {
    val text = when (flag) {
        MoveFlag.OUT_OF_TURN -> R.string.game_flag_out_of_turn
        MoveFlag.WRONG_TRICK -> R.string.game_flag_wrong_trick
        MoveFlag.NOT_LIVE -> R.string.game_flag_not_live
        MoveFlag.OUT_OF_ORDER -> R.string.game_flag_out_of_order
        MoveFlag.OFF_PICK -> R.string.game_flag_off_pick
    }
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/** The clips this rider could legally play, and nothing else (§19). */
@Composable
private fun ClipPicker(state: GameUiState, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text(
                stringResource(R.string.game_pick_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (state.turnTargetLabel != null) {
                    stringResource(R.string.game_pick_match, state.turnTargetLabel ?: "")
                } else {
                    stringResource(R.string.game_pick_set)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (state.pickable.isEmpty()) {
                Text(
                    if (state.matchingClipsUsed) {
                        stringResource(R.string.ux_game_matching_used, state.matchingTrickName.orEmpty())
                    } else if (state.matchingTrickName != null) {
                        stringResource(R.string.ux_game_no_matching_clip, state.matchingTrickName ?: "")
                    } else {
                        stringResource(R.string.game_pick_none)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                )
            }
        }
        LazyColumn(Modifier.fillMaxWidth().height(360.dp)) {
            items(state.pickable, key = { it.claim.id }) { detail ->
                ListItem(
                    headlineContent = { Text(detail.claim.label) },
                    supportingContent = {
                        Text(SessionGrouper.localDate(detail.claim.performedAt))
                    },
                    leadingContent = {
                        val thumb = detail.clip?.thumbnailPath?.let(::File)?.takeIf { it.exists() }
                        Box(
                            Modifier
                                .size(48.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp)),
                        ) {
                            if (thumb != null) {
                                AsyncImage(
                                    model = thumb,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    },
                    trailingContent = { OutcomeBadge(detail.claim.outcome) },
                    // The whole row, not a chip beside it: a picker whose tap
                    // target is a word the width of two fingers is a picker
                    // used with the phone put down.
                    modifier = Modifier.clickable { onPick(detail.claim.id) },
                )
            }
        }
    }
}

/**
 * "Show me another angle" (§19).
 *
 * The body says out loud where this goes, because a rider about to question
 * somebody's clip should know it is a private message and not a public mark
 * against them -- §2's fourth resolution, in the one place it is visible.
 */
@Composable
private fun AngleDialog(
    opponentName: String,
    note: String,
    moveIndex: Int,
    onNoteChanged: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.game_ask_angle_title)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.game_move_number, moveIndex + 1),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = onNoteChanged,
                    label = { Text(stringResource(R.string.game_ask_angle)) },
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(R.string.game_ask_angle_body, opponentName),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = { TextButton(onClick = onSend) { Text(stringResource(R.string.game_ask_angle_send)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
