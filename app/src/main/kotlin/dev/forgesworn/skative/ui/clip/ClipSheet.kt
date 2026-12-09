@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.clip

import android.app.Application
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SportsScore
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import dev.forgesworn.skative.ui.brands.RidesForRow
import dev.forgesworn.skative.ui.brands.rememberMySponsorships
import dev.forgesworn.skative.ui.common.reportLabel
import dev.forgesworn.skative.ui.common.rememberIsDependant
import dev.forgesworn.skative.ui.common.userMessage
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.common.labelRes
import dev.forgesworn.skative.ui.common.sendFile
import dev.forgesworn.skative.ui.common.stickerToSend
import java.io.File
import kotlinx.coroutines.launch
import dev.forgesworn.skative.core.Visibility as LocalVisibility
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.ui.common.QrCode
import dev.forgesworn.skative.ui.spots.SpotPickerField

/**
 * Everything the old clip screen offered, as the player's sheet
 * (decisions-v0.2 §20b).
 *
 * The clip screen is gone: a rider watches a clip in the player now, and this
 * is what a tap on its overlay slides up. It is the same view model and the
 * same dialogs the screen used, drawn without the video and without the top
 * bar, because the video is already playing behind the sheet and the bar's
 * actions are buttons in here.
 *
 * [onGone] is how the player learns the clip has been deleted from under it.
 */
@Composable
fun ClipSheet(
    claimId: String,
    onOpenTrain: (String) -> Unit = {},
    /** §25o: a clip that is one trick of a line goes back to the line. */
    onOpenLine: (String) -> Unit = {},
    /** §19: a clip that is a move goes back to the game it was played in. */
    onOpenGame: (String) -> Unit = {},
    /** §17: a tagged brand chip goes to the brand's listing, which is a spot. */
    onOpenSpot: (String) -> Unit = {},
    onGone: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: ClipViewModel = viewModel(
        key = "clip-$claimId",
        factory = ClipViewModel.factory(application, claimId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    var confirmDelete by remember { mutableStateOf(false) }

    LaunchedEffect(state.deleted, state.missing) {
        if (state.deleted || state.missing) onGone()
    }

    if (state.loading) {
        Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    state.sessionChoices?.let { choices ->
        SessionPickerSheet(
            choices = choices,
            onPick = viewModel::moveToSession,
            onDismiss = viewModel::closeSessionPicker,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = state.claim?.label.orEmpty(),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            // This clip's own outcome, not the variant's progression state
            // (§20a). The badge beside the title used to say "Landed" over a
            // clip whose Outcome row said Fail, because it was answering a
            // different question -- how the *trick* is going, which the
            // Variant row below says in words.
            state.claim?.let { OutcomeBadge(it.outcome) }
        }

        if (state.modifierNames.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.modifierNames.forEach { name ->
                    AssistChip(onClick = {}, label = { Text(name) })
                }
            }
        }

        // §17: the rider's own proved sponsorships. This is a clip of theirs,
        // so the author line is theirs -- and this is a brand's word about
        // them, drawn quite differently from the "Tagged brands" chips further
        // down, which are their own.
        RidesForRow(rememberMySponsorships())

        // §31: the rider's own note, shown the way the open feed already
        // shows somebody else's (RemoteSheets.kt) -- there was never anywhere
        // to write one before, so this is the first time a rider can see their
        // own note read back to them.
        state.claim?.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            Text(caption, style = MaterialTheme.typography.bodyMedium)
        }

        if (state.taggedBrands.isNotEmpty()) {
            Text(
                stringResource(R.string.tagged_brands),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.taggedBrands.forEach { brand ->
                    AssistChip(onClick = { onOpenSpot(brand.id) }, label = { Text(brand.name) })
                }
            }
        }

        state.claim?.let { claim ->
            DetailRow(stringResource(R.string.detail_filmed), SessionGrouper.localDate(claim.performedAt))
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.detail_outcome),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(110.dp),
                )
                Text(
                    text = stringResource(claim.outcome.labelRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            // Three outcomes, so three choices rather than a toggle (§20a):
            // "mark as bail" on a fail was the only thing on offer, and a
            // toggle cannot say which of the two not-landed outcomes a rider
            // means. Picking one goes through the same re-tag path, so a
            // published claim is republished and the rider is told what that
            // does to its vouches.
            SingleChoiceSegmentedButtonRow {
                Outcome.entries.forEachIndexed { index, outcome ->
                    SegmentedButton(
                        selected = claim.outcome == outcome,
                        onClick = { viewModel.setOutcome(outcome) },
                        enabled = !state.busy,
                        shape = SegmentedButtonDefaults.itemShape(index, Outcome.entries.size),
                    ) {
                        Text(stringResource(outcome.labelRes()))
                    }
                }
            }
            if (claim.outcome.isAttempt) {
                Text(
                    stringResource(R.string.bails_are_worth_keeping),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // §15: a clip cut out of a train says so, and goes back to the run
            // it came from -- which is where the other riders' segments are,
            // and the only place they are.
            claim.trainId?.let { trainId ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.train_part_of),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(110.dp),
                    )
                    TextButton(onClick = { onOpenTrain(trainId) }) {
                        Text(stringResource(R.string.train_open))
                    }
                }
            }
            // §25o: one trick of a line says so, and goes back to the whole take.
            claim.lineId?.takeIf { state.lineTrickCount > 0 }?.let { lineId ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.line_part_of, state.lineTrickCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { onOpenLine(lineId) }) {
                        Text(stringResource(R.string.line_open))
                    }
                }
            }
            // §19: a move is an ordinary claim, and this is the one line that
            // says which game it was played in -- and the way back to it.
            state.gameMove?.let { move ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(
                            R.string.game_clip_part_of,
                            state.gameOpponentName.orEmpty(),
                            move.moveIndex + 1,
                            state.gameWord ?: GameWords.forSport(state.claim?.sport ?: Sport.SKATE),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onOpenGame(move.gameId) }) {
                        Text(stringResource(R.string.game_open))
                    }
                }
            }
            // §3: a credit is one rider's word; a confirmation is the person
            // behind the camera's. The row says which, and offers the one thing
            // that would turn the first into the second.
            state.filmedBy?.let { filmedBy ->
                DetailRow(
                    stringResource(R.string.detail_filmed_by),
                    stringResource(
                        if (filmedBy.confirmed) {
                            R.string.filmed_by_confirmed
                        } else {
                            R.string.filmed_by_unconfirmed
                        },
                        filmedBy.name,
                    ),
                )
                if (filmedBy.askToShare) {
                    Text(
                        text = stringResource(R.string.filmed_by_share_to_confirm, filmedBy.name),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            state.spotName?.let { DetailRow(stringResource(R.string.detail_spot), it) }
            state.session?.let { DetailRow(stringResource(R.string.detail_session), it.date) }
            DetailRow(
                stringResource(R.string.detail_variant),
                pluralStringResource(
                    R.plurals.variant_progress,
                    state.variantClipCount,
                    state.variantClipCount,
                    stringResource(state.variantState.labelRes()),
                ),
            )
        }

        // The old top bar's actions, as buttons: a sheet has no bar, and these
        // are the whole of what a rider can do to their own clip.
        val sendFailedText = stringResource(R.string.send_failed)
        val sendScope = androidx.compose.runtime.rememberCoroutineScope()
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // "Publish" (the Nostr tier sheet) and "Send clip"/"Send sticker"
            // (hand the file to another app) are kept apart in word and in
            // icon: one changes who can see the claim on relays, the other
            // does not touch the outbox, the tier or relays at all -- it just
            // sends the file, exactly as stored, no watermark or logo on it.
            SheetAction(Icons.Filled.Share, stringResource(R.string.action_share)) {
                viewModel.openShareSheet(true)
            }
            state.clip?.let { clip ->
                SheetAction(Icons.Filled.Send, stringResource(R.string.action_send_clip)) {
                    // §42: an accepted whole train goes out as the rider's own
                    // segment, cut first -- never the train.
                    sendScope.launch {
                        val file = viewModel.sendableClipFile(clip)
                        val sent = file != null && sendFile(
                            context = application,
                            file = file,
                            mime = "video/mp4",
                            text = state.claim?.label,
                        )
                        if (!sent) Toast.makeText(application, sendFailedText, Toast.LENGTH_SHORT).show()
                    }
                }
                val stickerFile = stickerToSend(state.stickerPath?.let(::File), File(clip.thumbnailPath))
                if (stickerFile != null) {
                    SheetAction(Icons.Filled.IosShare, stringResource(R.string.action_send_sticker)) {
                        val sent = sendFile(application, stickerFile, "image/jpeg", text = null)
                        if (!sent) Toast.makeText(application, sendFailedText, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            SheetAction(Icons.Filled.Verified, stringResource(R.string.action_witness)) {
                viewModel.showWitnessCode(true)
            }
            SheetAction(Icons.Filled.Edit, stringResource(R.string.edit)) { viewModel.startEditingTags() }
            SheetAction(Icons.Filled.Image, stringResource(R.string.edit_sticker)) {
                viewModel.startEditingSticker()
            }
            SheetAction(Icons.Filled.MoreVert, stringResource(R.string.action_move_session)) {
                viewModel.openSessionPicker()
            }
            // §19: the loop that brings a second person in, offered where the
            // rider is already looking at a trick they are pleased with.
            SheetAction(Icons.Filled.SportsScore, stringResource(
                    R.string.game_from_clip,
                    GameWords.forSport(state.claim?.sport ?: Sport.SKATE),
                ),
            ) {
                viewModel.openChallengePicker(true)
            }
            SheetAction(Icons.Filled.Delete, stringResource(R.string.delete)) { confirmDelete = true }
        }

        SharingSection(state = state, viewModel = viewModel)
        ReportedSection(state = state, viewModel = viewModel)

        Spacer(Modifier.height(24.dp))
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_clip_title)) },
            text = { Text(stringResource(R.string.delete_clip_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.delete()
                    },
                ) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (state.showingShareSheet) {
        ShareDialog(state = state, viewModel = viewModel)
    }

    state.witnessPayload?.let { payload ->
        WitnessCodeDialog(payload = payload, onDismiss = { viewModel.showWitnessCode(false) })
    }

    if (state.editingTags) {
        EditTagsDialog(state = state, viewModel = viewModel)
    }

    if (state.editingSticker) {
        EditStickerDialog(state = state, viewModel = viewModel)
    }

    state.challengeChoices?.let { friends ->
        ChallengePicker(
            friends = friends,
            onPick = viewModel::challengeWithThisClip,
            onDismiss = { viewModel.openChallengePicker(false) },
        )
    }
}

/**
 * Who to challenge with this clip (decisions-v0.2 §19).
 *
 * A list of friends and nothing else: the terms are the defaults -- the
 * sport's own word (§19b), one try, either kind of move -- because the clip is already the set and a
 * game that started from one cannot be live-only anyway. Riders who want to
 * set the terms start the game from the friend's own row.
 */
@Composable
private fun ChallengePicker(
    friends: List<dev.forgesworn.skative.social.Friend>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.game_from_clip_title)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.game_from_clip_body),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (friends.isEmpty()) {
                    Text(
                        "No friends yet. Swap codes in person first.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
                friends.forEach { friend ->
                    ListItem(
                        headlineContent = { Text(friend.displayName) },
                        modifier = Modifier.clickable { onPick(friend.pubkey) },
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** One of the sheet's actions: an icon over its word, so nothing is a mystery glyph. */
@Composable
private fun SheetAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 6.dp))
        Text(label)
    }
}

/**
 * The code a witness scans to say they were there.
 *
 * No upload, no relay, nothing published: the payload carries the claim's
 * coordinate and its content hash, and the witness's vouch binds to that hash
 * (decisions v0.2 section 2, resolution 3). It works on a Private clip, which
 * is the whole reason the in-person vouch is in the MVP.
 *
 * The text is selectable and copyable underneath, because a camera in a dark
 * car park does not always cooperate and because it is what makes the
 * two-device run-through drivable from `adb shell input text`.
 */
@Composable
private fun WitnessCodeDialog(payload: String, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Get a witness") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Have whoever saw you land it scan this. Nothing is uploaded — " +
                        "their word is signed against this exact claim.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    QrCode(contents = payload)
                }
                SelectionContainer {
                    Text(
                        text = payload,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { clipboard.setText(AnnotatedString(payload)) }) { Text("Copy code") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(110.dp),
        )
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EditTagsDialog(state: ClipUiState, viewModel: ClipViewModel) {
    AlertDialog(
        onDismissRequest = viewModel::cancelEditing,
        title = { Text(stringResource(R.string.edit_tags_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.warnsAboutVouches) {
                    Text(
                        stringResource(R.string.vouch_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = state.trickQuery,
                    onValueChange = viewModel::onTrickQueryChanged,
                    label = { Text(stringResource(R.string.trick)) },
                    singleLine = true,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.trickResults.take(8).forEach { trick ->
                        FilterChip(
                            selected = state.draftTrickId == trick.id,
                            onClick = { viewModel.onTrickSelected(trick) },
                            label = { Text(trick.name) },
                        )
                    }
                }
                Text(stringResource(R.string.context_label), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.contexts.forEach { context ->
                        FilterChip(
                            selected = state.draftContextId == context.id,
                            onClick = { viewModel.onContextSelected(context.id) },
                            label = { Text(context.name) },
                        )
                    }
                }
                Text(stringResource(R.string.modifiers_label), style = MaterialTheme.typography.titleSmall)
                state.modifierGroups.forEach { (_, modifiers) ->
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        modifiers.forEach { modifier ->
                            FilterChip(
                                selected = modifier.id in state.draftModifierIds,
                                onClick = { viewModel.onModifierToggled(modifier.id) },
                                label = { Text(modifier.name) },
                            )
                        }
                    }
                }
                SingleChoiceSegmentedButtonRow {
                    Outcome.entries.forEachIndexed { index, outcome ->
                        SegmentedButton(
                            selected = state.draftOutcome == outcome,
                            onClick = { viewModel.onOutcomeChanged(outcome) },
                            shape = SegmentedButtonDefaults.itemShape(index, Outcome.entries.size),
                        ) {
                            Text(stringResource(outcome.labelRes()))
                        }
                    }
                }
                // §31: an optional note on the trick, beyond what the tags
                // already say.
                Text(stringResource(R.string.note_label), style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = state.draftCaption,
                    onValueChange = viewModel::onCaptionChanged,
                    placeholder = { Text(stringResource(R.string.note_hint)) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                // Where it was (§20c). The same picker the add-clip flow
                // uses, with "No spot" as well: a clip filmed before the
                // rider knew the park's name could not be put on the map
                // afterwards, and a spot tagged wrongly could not be undone.
                Text(stringResource(R.string.detail_spot), style = MaterialTheme.typography.titleSmall)
                SpotPickerField(
                    name = state.draftSpotName,
                    pickedId = state.draftSpotId,
                    suggestions = state.spotSuggestions,
                    hasLocation = state.spotHasLocation,
                    onNameChanged = viewModel::onSpotNameChanged,
                    onPicked = viewModel::onSpotPicked,
                    onKeepAsNew = viewModel::onKeepSpotAsNew,
                    onLocationPermission = viewModel::onSpotLocationPermission,
                    onCleared = viewModel::onSpotCleared,
                )
            }
        },
        confirmButton = {
            Button(onClick = viewModel::saveTags, enabled = !state.busy) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = viewModel::cancelEditing) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun EditStickerDialog(state: ClipUiState, viewModel: ClipViewModel) {
    // The claimed range in the file: the whole file for most clips, the
    // rider's segment of a whole train for an accepted §42 offer.
    val rangeStart = state.clip?.rangeStartInFileMs ?: 0L
    val rangeEnd = (state.clip?.rangeEndInFileMs ?: 1L).coerceAtLeast(rangeStart + 1)
    AlertDialog(
        onDismissRequest = viewModel::cancelEditing,
        title = { Text(stringResource(R.string.edit_sticker)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.warnsAboutVouches) {
                    Text(
                        stringResource(R.string.vouch_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(stringResource(R.string.sticker_frame_at, state.draftStickerFrameMs / 1000f))
                Slider(
                    value = state.draftStickerFrameMs.toFloat().coerceIn(rangeStart.toFloat(), rangeEnd.toFloat()),
                    onValueChange = { viewModel.onStickerFrameChanged(it.toLong()) },
                    valueRange = rangeStart.toFloat()..rangeEnd.toFloat(),
                )
                Text(stringResource(R.string.sticker_size, (state.draftCropSize * 100).toInt()))
                Slider(
                    value = state.draftCropSize,
                    onValueChange = viewModel::onCropSizeChanged,
                    valueRange = 0.1f..1f,
                )
            }
        },
        confirmButton = {
            Button(onClick = viewModel::saveSticker, enabled = !state.busy) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = viewModel::cancelEditing) { Text(stringResource(R.string.cancel)) }
        },
    )
}

private fun ProgressionState.labelRes(): Int = when (this) {
    ProgressionState.IN_THE_BAG -> R.string.badge_in_the_bag
    ProgressionState.LANDED -> R.string.badge_landed
    else -> R.string.badge_working
}

/**
 * Where this clip stands: which tier it is on, what the outbox is doing about
 * it, and who has vouched.
 */
@Composable
private fun SharingSection(state: ClipUiState, viewModel: ClipViewModel) {
    val running = state.runningJob
    val queued = state.queuedJob
    val failed = state.failedJob

    Text(
        text = "Sharing",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp),
    )
    Text(
        text = when (state.visibility) {
            LocalVisibility.PRIVATE -> "Private — this never leaves the phone."
            LocalVisibility.FRIENDS -> "Friends — encrypted, only your friends get the key."
            LocalVisibility.PUBLIC -> "Public — anyone can watch this."
        },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    when {
        running != null && running.progress in 1..99 ->
            Text("Uploading ${running.progress}%…", style = MaterialTheme.typography.bodySmall)
        running != null ->
            Text("Publishing…", style = MaterialTheme.typography.bodySmall)
        // A queued job that has already failed once is not "waiting its turn",
        // it is waiting to try again -- and the rider is owed the reason.
        queued != null && queued.attempts > 0 -> {
            Text(
                text = "Retrying after: ${queued.lastError.userMessage(stringResource(R.string.error_something_wrong))}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (state.cancellableJob != null) {
                OutlinedButton(onClick = viewModel::cancelQueuedShare) { Text("Cancel") }
            }
        }
        queued != null -> {
            Text(queued.lastError.userMessage("Queued — it goes out when you have signal."), style = MaterialTheme.typography.bodySmall)
            if (state.cancellableJob != null) {
                OutlinedButton(onClick = viewModel::cancelQueuedShare) { Text("Cancel") }
            }
        }
        failed != null -> {
            Text(
                text = "Couldn't publish: ${failed.lastError.userMessage(stringResource(R.string.error_something_wrong))}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(onClick = viewModel::retryPublish) { Text("Retry") }
        }
        state.isPublished ->
            Text("Published.", style = MaterialTheme.typography.bodySmall)
    }

    if (state.vouches.isNotEmpty()) {
        val supporters = rememberSupporters()
        Text(
            text = "Vouched by",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 12.dp),
        )
        state.vouches.forEach { vouch ->
            val stale = state.currentContentHash != null &&
                !vouch.claimContentHash.equals(state.currentContentHash, ignoreCase = true) &&
                // §42: the filmer's vouch on an accepted whole train names it
                // with the train as its clip, and still stands.
                !vouch.claimContentHash.equals(state.currentSourceContentHash, ignoreCase = true)
            Row(verticalAlignment = Alignment.CenterVertically) {
                // §15: a filmer's vouch gets the camera, because "I filmed
                // it" is a different kind of being there from "I watched".
                Icon(
                    imageVector = when {
                        vouch.role == dev.forgesworn.skative.protocol.FilmerVouch.FILMER ->
                            Icons.Filled.Videocam
                        vouch.method == "witnessed-in-person" -> Icons.Filled.Visibility
                        else -> Icons.Filled.PlayCircle
                    },
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp),
                )
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = state.voucherNames[vouch.voucherPubkey.lowercase()] ?: dev.forgesworn.skative.social.shortIdentifier(vouch.voucherPubkey),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        // §14: a voucher who supports the project is badged
                        // next to their name, riders included.
                        SupporterBadge(supporters[vouch.voucherPubkey.lowercase()])
                    }
                    Text(
                        text = buildString {
                            append(
                                when {
                                    // §15: the tag says *how* the witness came
                                    // to be there, which is the one thing the
                                    // method does not already say.
                                    vouch.role == dev.forgesworn.skative.protocol.FilmerVouch.FILMER ->
                                        "Filmed this"
                                    vouch.method == "witnessed-in-person" -> "Saw it in person"
                                    else -> "Watched the clip"
                                },
                            )
                            if (vouch.clean) append(" · clean")
                            if (stale) append(" · stale, the claim changed after this")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (stale) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

/**
 * What others have reported about this clip (report abuse v1a, decision 10):
 * "Reported as <type> · by a friend / by <name> / by N people you don't
 * know", and "Ask for a second look" with an optional message. Withdrawn
 * reports have already dropped off. The ask is hidden for a dependant: it
 * goes through their guardian, which waits on My Signet (v1b).
 */
@Composable
private fun ReportedSection(state: ClipUiState, viewModel: ClipViewModel) {
    if (state.reportedLines.isEmpty()) return
    val dependant = rememberIsDependant()
    var asking by remember { mutableStateOf(false) }
    var message by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    state.reportedLines.forEach { line ->
        val who = (
            line.names + listOfNotNull(
                pluralStringResource(R.plurals.reported_by_strangers, line.strangers, line.strangers).takeIf { line.strangers > 0 },
            )
        ).joinToString(", ")
        Text(
            text = stringResource(R.string.reported_line, reportLabel(line.type), who),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    if (!dependant) {
        if (state.secondLookAsked) {
            Text(stringResource(R.string.second_look_sent), style = MaterialTheme.typography.bodySmall)
        } else {
            OutlinedButton(onClick = { asking = true }) { Text(stringResource(R.string.second_look_button)) }
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.second_look_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val names = state.reportedLines.flatMap { it.names }.distinct()
                    Text(
                        if (names.size == 1 && state.reportedLines.all { it.strangers == 0 }) stringResource(R.string.second_look_named, names.single())
                        else stringResource(R.string.second_look_body),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = message,
                        onValueChange = { message = it.take(280) },
                        label = { Text(stringResource(R.string.second_look_message)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    viewModel.askSecondLook(message)
                    message = ""
                }) { Text(stringResource(R.string.second_look_send)) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/**
 * The three tiers, said plainly.
 *
 * Decisions-v0.2 §2 resolution 2: a Public clip is world-readable and the UI
 * has to say so before the rider taps it, not afterwards.
 */
@Composable
private fun ShareDialog(state: ClipUiState, viewModel: ClipViewModel) {
    // Public is the one tier that cannot be taken back, so it gets a second,
    // deliberate tap. Private and Friends apply immediately.
    var confirmPublic by remember { mutableStateOf(false) }
    // The share sheet's per-claim opt-in (decisions v0.2 §4, extended): off by
    // default, and only ever offered when the claim has a spot to name.
    var showSpotPublicly by remember(state.claim?.id) { mutableStateOf(state.claim?.showSpotPublicly ?: false) }
    // "Not for under-18s" (report abuse v1a, decision 9): the sharer's own tag, which acts as tier B for a dependant viewer.
    var notForU18 by remember(state.claim?.id) { mutableStateOf(state.claim?.notForU18 ?: false) }
    var postToNostrFeed by remember(state.claim?.id) { mutableStateOf(state.claim?.postToNostrFeed ?: false) }
    val hasSpot = state.claim?.spotId != null
    if (confirmPublic) {
        AlertDialog(
            onDismissRequest = { confirmPublic = false },
            title = { Text("Make this clip public?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Anyone on Nostr will be able to watch it, and copies cannot be recalled later. " +
                            "Only do this if you are happy for strangers to see this clip.",
                    )
                    if (showSpotPublicly) {
                        Text(
                            "The park's name will be shown too.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmPublic = false
                    viewModel.share(LocalVisibility.PUBLIC, showSpotPublicly = showSpotPublicly, notForU18 = notForU18, postToNostrFeed = postToNostrFeed)
                }) { Text("Make public") }
            },
            dismissButton = { TextButton(onClick = { confirmPublic = false }) { Text("Back") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { viewModel.openShareSheet(false) },
        title = { Text("Who can see this?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ShareOption(
                    title = "Private",
                    body = if (state.visibility == LocalVisibility.PRIVATE) {
                        "Kept on this phone. Nobody can vouch for the video, only for being there."
                    } else {
                        "Your friends’ Skative drops it the next time it syncs. Anyone who saved a copy keeps it."
                    },
                    selected = state.visibility == LocalVisibility.PRIVATE,
                    onClick = { viewModel.share(LocalVisibility.PRIVATE, notForU18 = notForU18) },
                )
                ShareOption(
                    title = "Friends",
                    body = "The clip is encrypted before it is uploaded, and only the friends on your " +
                        "list are sent the key. Removing a friend later does not take back what they have.",
                    selected = state.visibility == LocalVisibility.FRIENDS,
                    onClick = { viewModel.share(LocalVisibility.FRIENDS, notForU18 = notForU18) },
                )
                ShareOption(
                    title = "Public",
                    // §4: a Signet-derived identity is private-by-default with
                    // Public disabled until the guardian opens it. Greyed out
                    // with the reason on it rather than hidden: a rider whose
                    // guardian *could* turn it on should be able to see that
                    // is what the answer is, and go and ask them.
                    body = if (!state.publicAllowed) {
                        "Public is off for a managed identity until your guardian turns it on in Signet."
                    } else {
                        "The clip is uploaded in the clear and anyone on Nostr can watch it. " +
                            "Unpublishing asks the relays to forget it; it cannot make copies disappear."
                    },
                    enabled = state.publicAllowed,
                    selected = state.visibility == LocalVisibility.PUBLIC,
                    onClick = {
                        if (state.visibility == LocalVisibility.PUBLIC) {
                            if (showSpotPublicly != (state.claim?.showSpotPublicly ?: false) ||
                                notForU18 != (state.claim?.notForU18 ?: false) ||
                                postToNostrFeed != (state.claim?.postToNostrFeed ?: false)
                            ) {
                                viewModel.share(LocalVisibility.PUBLIC, showSpotPublicly = showSpotPublicly, notForU18 = notForU18, postToNostrFeed = postToNostrFeed)
                            } else {
                                viewModel.openShareSheet(false)
                            }
                        } else {
                            confirmPublic = true
                        }
                    },
                )
                if (hasSpot) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 48.dp).clickable { showSpotPublicly = !showSpotPublicly },
                    ) {
                        Checkbox(checked = showSpotPublicly, onCheckedChange = { showSpotPublicly = it })
                        Column {
                            Text("Show which park this was at", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Off by default. Only applies to Public — Friends always sees it.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 48.dp).clickable { notForU18 = !notForU18 },
                ) {
                    Checkbox(checked = notForU18, onCheckedChange = { notForU18 = it })
                    Column {
                        Text(stringResource(R.string.share_not_u18), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.share_not_u18_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (state.publicAllowed) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 48.dp).clickable { postToNostrFeed = !postToNostrFeed },
                    ) {
                        Checkbox(checked = postToNostrFeed, onCheckedChange = { postToNostrFeed = it })
                        Column {
                            Text("Post to my Nostr feed", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Also posts it as a note that other Nostr apps show to everyone who follows you. " +
                                    "Once a note has spread, deleting it can't be guaranteed everywhere.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (state.warnsAboutVouches) {
                    Text(
                        "This claim is published. Changing what it says invalidates the vouches on it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { viewModel.openShareSheet(false) }) { Text("Cancel") } },
    )
}

/**
 * "Move to another session" (decisions-v0.2 §3).
 *
 * Sessions are grouped by time, which is a guess, and the guess is wrong often
 * enough to matter: two evenings at the same park run together, or a clip
 * filmed on the way home is counted as part of the session. This is the
 * smallest thing that lets a rider say otherwise -- the sessions within a day
 * either side, and "a session of its own" for a clip that belongs with
 * nothing.
 */
@Composable
private fun SessionPickerSheet(
    choices: List<SessionChoiceUi>,
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                "Move to another session",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
            choices.forEach { choice ->
                ListItem(
                    headlineContent = {
                        Text(listOfNotNull(choice.spotName, choice.date).joinToString(" · "))
                    },
                    supportingContent = {
                        Text(
                            if (choice.isCurrent) {
                                "This clip is here now · ${clipCountText(choice.clipCount)}"
                            } else {
                                clipCountText(choice.clipCount)
                            },
                        )
                    },
                    modifier = Modifier.clickable(enabled = !choice.isCurrent) { onPick(choice.sessionId) },
                )
            }
            HorizontalDivider()
            ListItem(
                headlineContent = { Text("Start a new session") },
                supportingContent = { Text("This clip on its own, dated from when it was filmed.") },
                modifier = Modifier.clickable { onPick(null) },
            )
        }
    }
}

private fun clipCountText(count: Int): String = if (count == 1) "1 clip" else "$count clips"

@Composable
private fun ShareOption(
    title: String,
    body: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val faded = if (enabled) 1f else 0.5f
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = onClick, enabled = enabled)
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = faded),
            )
        }
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = faded),
            modifier = Modifier.padding(start = 48.dp),
        )
    }
}
