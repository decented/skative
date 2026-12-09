@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.tutorial

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.ui.common.FlagCover
import dev.forgesworn.skative.ui.common.FlagFineRow
import dev.forgesworn.skative.ui.common.FlagLine
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.rememberFlagLine
import dev.forgesworn.skative.ui.common.rememberFlagState
import dev.forgesworn.skative.ui.common.rememberIsDependant
import dev.forgesworn.skative.ui.clip.ReportedLine
import dev.forgesworn.skative.ui.feed.ReportAction
import dev.forgesworn.skative.ui.common.reportLabel
import dev.forgesworn.skative.ui.player.ClipSurface
import dev.forgesworn.skative.ui.player.FetchGate
import dev.forgesworn.skative.ui.player.PlayerVideo
import dev.forgesworn.skative.ui.trick.TutorialUploads
import dev.forgesworn.skative.ui.trick.VariantChips
import androidx.compose.ui.res.pluralStringResource
import java.io.File

/**
 * An uploaded tutorial's player (§29a): route `tutorial_video/{id}?from=...`.
 *
 * Its own screen rather than a deck of the clip player: a tutorial has no
 * outcome, no vouches and no same-trick swipe, and a clip's page would put a
 * false "landed" on it. It borrows the clip player's surface and its tap to
 * fetch, and the report filter's cover.
 */
@Composable
fun TutorialVideoScreen(from: String?, id: String, onBack: () -> Unit, downloadHash: String? = null) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: TutorialVideoViewModel = viewModel(
        key = "tutorial-video-${from.orEmpty()}-$id",
        factory = TutorialVideoViewModel.factory(application, from, id),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    var downloadConsumed by rememberSaveable(from, id, downloadHash) { mutableStateOf(false) }

    // Deleted, withdrawn, or the sender is no longer a friend: there is nothing left to watch.
    LaunchedEffect(state.gone) { if (state.gone) onBack() }

    // Not drawn until the report filter has judged it: a cached copy must not play for the moment before a cover.
    val item = state.item
    if (state.loading || item == null || !state.judged) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
            IconButton(onClick = onBack, modifier = Modifier.align(Alignment.TopStart).windowInsetsPadding(WindowInsets.safeDrawing)) {
                Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
            }
        }
        return
    }

    // The report filter's cover, as the clip player draws it: a flagged tutorial is not composed as a video
    // until the rider presses Show, so nothing plays underneath, and a dependant is given no Show at tier A or B.
    val flag = state.flag
    val flagState = rememberFlagState(item.address)
    val dependant = rememberIsDependant()
    val canShowFlag = flag != null && FlagLine.canShow(flag.verdict, dependant)
    val covered = flag != null && FlagLine.covers(flag.verdict) && (!flagState.revealed || !canShowFlag)

    LaunchedEffect(from, id, downloadHash, state.item?.blobHash, state.judgement, state.localPath, covered, downloadConsumed) {
        if (from != null && downloadHash != null) {
            when (TutorialDownloadConsent(from, id, downloadHash).decide(state, covered, downloadConsumed)) {
                TutorialDownloadConsent.Decision.WAIT -> Unit
                TutorialDownloadConsent.Decision.CONSUME -> downloadConsumed = true
                TutorialDownloadConsent.Decision.DOWNLOAD -> {
                    // Saved before starting: recomposition, a retry, or restored navigation never replays this tap.
                    downloadConsumed = true
                    viewModel.fetch(TutorialFetchGate.of(state, revealed = !covered))
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val video = state.video
        when {
            flag != null && covered -> FlagCover(
                line = rememberFlagLine(flag.itemKey, flag.verdict),
                canShow = canShowFlag,
                onShow = { if (canShowFlag) flagState.revealed = true },
                onDark = true,
                modifier = Modifier.fillMaxSize(),
            )
            video is PlayerVideo.Fetchable -> FetchGate(video, Modifier.fillMaxSize()) {
                viewModel.fetch(TutorialFetchGate.of(state, revealed = flagState.revealed && canShowFlag))
            }
            video is PlayerVideo.Local -> ClipSurface(
                uri = File(video.path).toURI().toString(),
                play = true,
                prepared = true,
                muted = false,
                storedWidth = item.width,
                storedHeight = item.height,
                modifier = Modifier.fillMaxSize(),
            )
            else -> PlayerFailure(stringResource(R.string.player_failed_clip), Modifier.fillMaxSize())
        }

        IconButton(
            onClick = onBack,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp),
        ) {
            Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back), tint = Color.White)
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // A covered tutorial's title is behind the cover too: it is the sharer's text.
            Text(
                TutorialUploads.shownTitle(item.tutorial.title, covered, stringResource(R.string.flag_hidden_title)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val by = if (item.isOwn) {
                stringResource(R.string.tutorial_row_own)
            } else {
                stringResource(R.string.tutorial_row_by, state.authorName)
            }
            Text(
                "$by · ${TutorialUploads.duration(item.tutorial.durationMs)} · ${state.variantLabel}",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (flag != null) {
                FlagFineRow(flag.itemKey, flag.verdict, flagState, contentWarningU18 = flag.contentWarningU18, onDark = true)
            }
            if (item.isOwn) {
                OwnTutorialActions(state, viewModel)
            } else {
                ReceivedTutorialActions(state, viewModel)
            }
            state.message?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, style = MaterialTheme.typography.bodySmall, color = Color.White, modifier = Modifier.weight(1f))
                    TextButton(onClick = viewModel::dismissMessage) { Text(stringResource(R.string.dismiss)) }
                }
            }
        }
    }

}

/** A friend's tutorial: Report, and "It worked for me" where the rider has landed the trick. No Vouch. */
@Composable
private fun ReceivedTutorialActions(state: TutorialVideoUiState, viewModel: TutorialVideoViewModel) {
    val item = state.item ?: return
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (item.workedAt != null) {
            Text(
                stringResource(R.string.tutorial_worked_done, state.authorName),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = viewModel::toggleWorked) { Text(stringResource(R.string.tutorial_worked_undo)) }
        } else {
            if (state.canMarkWorked) {
                OutlinedButton(onClick = viewModel::toggleWorked) { Text(stringResource(R.string.tutorial_worked_button)) }
            }
            Box(Modifier.weight(1f))
        }
        ReportAction(ReportItems.target(item), state.authorName) { viewModel.say(context.getString(R.string.report_sent)) }
    }
}

/** The rider's own tutorial: the share switch, Edit, Delete, who it worked for, what was reported, and the outbox. */
@Composable
private fun OwnTutorialActions(state: TutorialVideoUiState, viewModel: TutorialVideoViewModel) {
    val item = state.item ?: return
    var editing by remember { mutableStateOf(false) }
    var confirmingDelete by remember { mutableStateOf(false) }
    var confirmingShare by remember { mutableStateOf(false) }

    state.workedBy?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Color.White) }
    state.reportedLines.forEach { line -> ReportedLineText(line) }
    if (state.reportedLines.isNotEmpty()) SecondLookAsk(state, viewModel)
    JobLine(state.jobLine, onRetry = viewModel::retry)

    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.tutorial_upload_share_label), style = MaterialTheme.typography.bodyLarge, color = Color.White)
            Text(
                stringResource(R.string.tutorial_upload_share_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.7f),
            )
        }
        Switch(
            checked = item.tutorial.shared,
            onCheckedChange = { on -> if (on) confirmingShare = true else viewModel.setShared(false, item.notForU18) },
        )
    }
    if (!item.tutorial.shared) Text(stringResource(R.string.tutorial_saved_local), style = MaterialTheme.typography.bodySmall, color = Color.White)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { editing = true }) { Text(stringResource(R.string.tutorial_menu_edit)) }
        OutlinedButton(onClick = { confirmingDelete = true }) { Text(stringResource(R.string.tutorial_menu_delete)) }
    }

    if (confirmingShare) {
        var notForU18 by remember { mutableStateOf(item.notForU18) }
        AlertDialog(
            onDismissRequest = { confirmingShare = false },
            title = { Text(stringResource(R.string.tutorial_upload_share_label)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.tutorial_upload_share_hint))
                    NotForU18Box(notForU18) { notForU18 = it }
                }
            },
            confirmButton = {
                TextButton(onClick = { confirmingShare = false; viewModel.setShared(true, notForU18) }) {
                    Text(stringResource(R.string.tutorial_upload_share_label))
                }
            },
            dismissButton = { TextButton(onClick = { confirmingShare = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (confirmingDelete) {
        AlertDialog(
            onDismissRequest = { confirmingDelete = false },
            text = {
                Text(
                    stringResource(
                        if (item.tutorial.shared) R.string.tutorial_delete_shared else R.string.tutorial_delete_private,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmingDelete = false; viewModel.delete() }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { confirmingDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (editing) {
        EditUploadDialog(
            state = state,
            onDismiss = { editing = false },
            onSave = { title, contextId, modifierIds, notForU18 ->
                editing = false
                viewModel.edit(title, contextId, modifierIds, notForU18)
            },
        )
    }
}

@Composable
private fun ReportedLineText(line: ReportedLine) {
    val who = (
        line.names + listOfNotNull(
            pluralStringResource(R.plurals.reported_by_strangers, line.strangers, line.strangers).takeIf { line.strangers > 0 },
        )
    ).joinToString(", ")
    Text(
        stringResource(R.string.reported_line, reportLabel(line.type), who),
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White,
    )
}

/** "Ask for a second look" under the "Reported as" lines, as the clip sheet has it; a dependant's goes through My Signet. */
@Composable
private fun SecondLookAsk(state: TutorialVideoUiState, viewModel: TutorialVideoViewModel) {
    val dependant = rememberIsDependant()
    var asking by remember { mutableStateOf(false) }
    var message by rememberSaveable { mutableStateOf("") }
    if (!dependant) {
        if (state.secondLookAsked) {
            Text(stringResource(R.string.second_look_sent), style = MaterialTheme.typography.bodySmall, color = Color.White)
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
                        if (names.size == 1 && state.reportedLines.all { it.strangers == 0 }) stringResource(R.string.tutorial_second_look_named, names.single())
                        else stringResource(R.string.tutorial_second_look_body),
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

/** What the outbox is doing about the tutorial, as a clip's sharing section says it. */
@Composable
private fun JobLine(line: TutorialJobLine, onRetry: (String) -> Unit) {
    val refused = stringResource(R.string.tutorial_upload_refused)
    val small = MaterialTheme.typography.bodySmall
    when (line) {
        TutorialJobLine.Idle -> Unit
        is TutorialJobLine.Uploading -> Text("Uploading ${line.percent}%…", style = small, color = Color.White)
        TutorialJobLine.Publishing -> Text("Publishing…", style = small, color = Color.White)
        TutorialJobLine.Queued -> Text(stringResource(R.string.tutorial_waiting_share), style = small, color = Color.White)
        is TutorialJobLine.Retrying -> Text(
            if (line.tooBig) refused else stringResource(R.string.tutorial_share_retrying),
            style = small,
            color = Color.White,
        )
        is TutorialJobLine.Failed -> {
            Text(
                if (line.tooBig) refused else stringResource(R.string.tutorial_share_failed),
                style = small,
                color = Color.White,
            )
            OutlinedButton(onClick = { onRetry(line.jobId) }) { Text("Retry") }
        }
    }
}

/** Edit: title, where, modifiers and "Not for under-18s". The video is not re-uploaded. */
@Composable
private fun EditUploadDialog(
    state: TutorialVideoUiState,
    onDismiss: () -> Unit,
    onSave: (title: String, contextId: String?, modifierIds: List<String>, notForU18: Boolean) -> Unit,
) {
    val item = state.item ?: return
    var title by remember { mutableStateOf(item.tutorial.title) }
    var contextId by remember { mutableStateOf(item.tutorial.contextId.ifBlank { null }) }
    var modifiers by remember { mutableStateOf(item.tutorial.modifierIds.toSet()) }
    var notForU18 by remember { mutableStateOf(item.notForU18) }
    var triedBlank by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tutorial_edit_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.tutorial_upload_title_label)) },
                    isError = triedBlank && title.isBlank(),
                    supportingText = { if (triedBlank && title.isBlank()) Text(stringResource(R.string.tutorial_upload_title_error)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                VariantChips(
                    contexts = state.contexts,
                    modifiers = state.modifiers,
                    contextId = contextId,
                    onContext = { contextId = it },
                    selected = modifiers,
                    onModifier = { modifiers = if (it in modifiers) modifiers - it else modifiers + it },
                    discloseModifiers = true,
                )
                if (item.tutorial.shared) NotForU18Box(notForU18) { notForU18 = it }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (title.isBlank()) triedBlank = true else onSave(title, contextId, modifiers.sorted(), notForU18)
            }) { Text(stringResource(R.string.tutorial_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The "Not for under-18s" box, as the clip share dialog has it. */
@Composable
internal fun NotForU18Box(checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onChange(!checked) }) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Column {
            Text(stringResource(R.string.share_not_u18), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.share_not_u18_hint),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
