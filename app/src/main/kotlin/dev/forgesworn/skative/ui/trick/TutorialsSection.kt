@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.trick

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.YouTubeLinks
import dev.forgesworn.skative.social.SaveTutorialResult
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.CancellationException
import dev.forgesworn.skative.ui.common.FlagGate
import dev.forgesworn.skative.ui.common.rememberFlagLine

/**
 * The trick page's Tutorials section (§41, §32a): the rider's own saves, then
 * friends' grouped by video. A row is a title and a line under it; there is no
 * thumbnail, because a list of links must not report to Google who looked.
 */
@Composable
fun TutorialsSection(
    state: TutorialsUiState,
    onOpen: (String) -> Unit,
    /** An uploaded tutorial opens in Skative's own player: the friend who shared it (null for the rider's own) and its id. */
    onOpenUpload: (from: String?, id: String) -> Unit,
    /** "Upload a video" from the add choice: the upload flow. */
    onUpload: () -> Unit,
    onSave: (CleanResult.Ok, title: String, contextId: String, modifierIds: List<String>, share: Boolean) -> Unit,
    onEdit: (id: String, title: String, shared: Boolean) -> Unit,
    onDelete: (String) -> Unit,
    fetchTitle: suspend (CleanResult.Ok) -> String?,
) {
    var sheetOpen by remember { mutableStateOf(false) }
    var addOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<TutorialRowUi?>(null) }

    Text(
        text = stringResource(R.string.tutorials_section),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
    if (state.rows.isEmpty()) {
        Text(
            text = stringResource(R.string.tutorials_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.rows.forEach { item ->
        when (item) {
            is TutorialListItem.Link -> {
                val row = item.row
                TutorialRow(
                    row = row,
                    onOpen = { onOpen(row.url) },
                    onEdit = { editing = row },
                    onToggleShare = { row.rowId?.let { id -> onEdit(id, row.title, !row.shared) } },
                    onDelete = { row.rowId?.let(onDelete) },
                )
            }
            is TutorialListItem.Upload -> UploadedTutorialRow(item.row, onOpen = { onOpenUpload(item.row.fromPubkey, item.row.id) })
        }
    }
    // §29a: a YouTube link or a video of the rider's own.
    Box(Modifier.padding(top = 8.dp)) {
        AssistChip(
            onClick = { addOpen = true },
            leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
            label = { Text(stringResource(R.string.tutorial_add)) },
        )
        DropdownMenu(expanded = addOpen, onDismissRequest = { addOpen = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tutorial_save_link)) },
                onClick = { addOpen = false; sheetOpen = true },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.tutorial_add_upload)) },
                onClick = { addOpen = false; onUpload() },
            )
        }
    }

    if (sheetOpen) {
        SaveTutorialSheet(
            state = state,
            fetchTitle = fetchTitle,
            onDismiss = { sheetOpen = false },
            onSave = { link, title, context, modifiers, share ->
                onSave(link, title, context, modifiers, share)
                sheetOpen = false
            },
        )
    }
    editing?.let { row ->
        EditTutorialDialog(
            row = row,
            onDismiss = { editing = null },
            onConfirm = { title, shared ->
                row.rowId?.let { onEdit(it, title, shared) }
                editing = null
            },
        )
    }
}

/**
 * An uploaded tutorial: its title, "Your tutorial" or "Tutorial by <name>",
 * how long it runs and the variant. A row the report filter blurred or noted
 * carries the flag line under it; a blur hides the row's words, the sharer's
 * own text, until Show, as the lists of clips do, and the player covers the
 * video.
 */
@Composable
private fun UploadedTutorialRow(row: UploadedRowUi, onOpen: () -> Unit) {
    val download = LocalDownloadUploadedTutorial.current
    val container = SkativeContainer.get(LocalContext.current.applicationContext)
    val cached by produceState(row.fromPubkey == null, row.key, row.blobHash) {
        value = row.fromPubkey == null || try {
            container.tutorialVideos.cachedFile(row.fromPubkey, row.id) != null
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }
    val shared = stringResource(R.string.tutorial_shared_badge)
    val who = if (row.authorName == null) {
        stringResource(R.string.tutorial_row_own)
    } else {
        stringResource(R.string.tutorial_row_by, row.authorName)
    }
    val flagLine = row.flag?.let { rememberFlagLine(it.itemKey, it.verdict) }
    val content: @Composable () -> Unit = {
        ListItem(
            modifier = Modifier.clickable(onClick = onOpen),
            headlineContent = { Text(row.title, maxLines = 2) },
            supportingContent = {
                Column {
                    val line = listOfNotNull(
                        who,
                        TutorialUploads.duration(row.durationMs),
                        row.variantLabel,
                        shared.takeIf { row.shared },
                    ).joinToString(" \u00B7 ")
                    Text(line)
                    if (flagLine != null) {
                        Text(flagLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            trailingContent = {
                TextButton(onClick = {
                    val from = row.fromPubkey
                    val hash = row.blobHash
                    if (!cached && from != null && hash != null) download(from, row.id, hash) else onOpen()
                }) {
                    Text(stringResource(if (cached || row.fromPubkey == null) R.string.tutorial_play else R.string.tutorial_download_play))
                }
            },
        )
    }
    val flag = row.flag
    if (flag == null) {
        content()
    } else {
        FlagGate(flag.itemKey, flag.verdict, contentWarningU18 = flag.contentWarningU18, compact = true, content = content)
    }
}

@Composable
private fun TutorialRow(
    row: TutorialRowUi,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onToggleShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val fallback = if (row.isPlaylist) R.string.tutorial_untitled_playlist else R.string.tutorial_untitled_video
    val playlist = stringResource(R.string.tutorial_playlist)
    val shared = stringResource(R.string.tutorial_shared_badge)
    val title = row.title.ifBlank { stringResource(fallback) }
    ListItem(
        modifier = Modifier.clickable(onClick = onOpen),
        headlineContent = { Text(title, maxLines = 2) },
        supportingContent = {
            val line = listOfNotNull(
                playlist.takeIf { row.isPlaylist },
                row.savedBy,
                row.variantLabel,
                shared.takeIf { row.shared },
            ).joinToString(" · ")
            if (line.isNotEmpty()) Text(line)
        },
        trailingContent = if (row.rowId != null) {
            { OwnRowMenu(row, onEdit, onToggleShare, onDelete) }
        } else {
            null
        },
    )
}

@Composable
private fun OwnRowMenu(row: TutorialRowUi, onEdit: () -> Unit, onToggleShare: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.more_actions))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.tutorial_menu_edit)) }, onClick = { open = false; onEdit() })
            DropdownMenuItem(
                text = {
                    Text(stringResource(if (row.shared) R.string.tutorial_menu_unshare else R.string.tutorial_menu_share))
                },
                onClick = { open = false; onToggleShare() },
            )
            DropdownMenuItem(text = { Text(stringResource(R.string.tutorial_menu_delete)) }, onClick = { open = false; onDelete() })
        }
    }
}

@Composable
private fun EditTutorialDialog(row: TutorialRowUi, onDismiss: () -> Unit, onConfirm: (String, Boolean) -> Unit) {
    var title by remember(row.key) { mutableStateOf(row.title) }
    var shared by remember(row.key) { mutableStateOf(row.shared) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tutorial_edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.tutorial_title_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                ShareSwitch(shared) { shared = it }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(title, shared) }) { Text(stringResource(R.string.tutorial_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

@Composable
internal fun ShareSwitch(checked: Boolean, @StringRes hint: Int = R.string.tutorial_share_hint, @StringRes label: Int = R.string.tutorial_share_switch, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/**
 * The variant a tutorial is for, as chips: where it is done and which
 * modifiers it takes. The save sheet, the upload flow and the upload editor
 * share it. [contexts] empty (a trick that lists none) shows no "Where".
 */
@Composable
internal fun VariantChips(
    contexts: List<TutorialOptionUi>,
    modifiers: List<TutorialOptionUi>,
    contextId: String?,
    onContext: (String) -> Unit,
    selected: Set<String>,
    onModifier: (String) -> Unit,
    discloseModifiers: Boolean = false,
) {
    if (contexts.isNotEmpty()) {
        Text(stringResource(R.string.tutorial_context_label), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            contexts.forEach { option ->
                FilterChip(selected = contextId == option.id, onClick = { onContext(option.id) }, label = { Text(option.name) })
            }
        }
    }
    if (modifiers.isNotEmpty()) {
        var expanded by remember { mutableStateOf(!discloseModifiers) }
        if (discloseModifiers) TextButton(onClick = { expanded = !expanded }) {
            Text(stringResource(if (expanded) R.string.tutorial_less_detail else R.string.tutorial_more_detail))
        } else Text(stringResource(R.string.tutorial_modifiers_label), style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            modifiers.filter { expanded || it.id in selected }.forEach { option ->
                FilterChip(selected = option.id in selected, onClick = { onModifier(option.id) }, label = { Text(option.name) })
            }
        }
    }
}

/**
 * "Save a YouTube link": a paste field cleaned live, a title (fetched once
 * from YouTube's oEmbed when the link is good, or typed), the variant it is
 * for, and whether to share it. Sharing is off until the rider turns it on.
 */
@Composable
private fun SaveTutorialSheet(
    state: TutorialsUiState,
    fetchTitle: suspend (CleanResult.Ok) -> String?,
    onDismiss: () -> Unit,
    onSave: (CleanResult.Ok, title: String, contextId: String, modifierIds: List<String>, share: Boolean) -> Unit,
) {
    var pasted by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var titleTouched by remember { mutableStateOf(false) }
    var lookup by remember { mutableStateOf(LookupState.IDLE) }
    var contextId by remember { mutableStateOf(state.defaultContextId) }
    var modifiers by remember { mutableStateOf(emptySet<String>()) }
    var share by remember { mutableStateOf(false) }

    val cleaned = if (pasted.isBlank()) null else YouTubeLinks.clean(pasted)
    val link = cleaned as? CleanResult.Ok

    // One look-up per cleaned link, and only until the rider has typed a title of their own.
    LaunchedEffect(link?.url) {
        if (link == null) {
            lookup = LookupState.IDLE
            return@LaunchedEffect
        }
        lookup = LookupState.FETCHING
        val fetched = fetchTitle(link)
        lookup = if (fetched == null) LookupState.FAILED else LookupState.DONE
        if (fetched != null && !titleTouched) title = fetched
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.tutorial_sheet_title), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it },
                label = { Text(stringResource(R.string.tutorial_paste_label)) },
                singleLine = true,
                isError = cleaned is CleanResult.Refused,
                supportingText = {
                    when (cleaned) {
                        is CleanResult.Ok -> Text(stringResource(R.string.tutorial_link_ok, cleaned.url))
                        is CleanResult.Refused -> Text(stringResource(R.string.tutorial_link_refused))
                        null -> Unit
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = title,
                onValueChange = { title = it; titleTouched = true },
                label = { Text(stringResource(R.string.tutorial_title_label)) },
                enabled = link != null,
                supportingText = {
                    when (lookup) {
                        LookupState.FETCHING -> Text(stringResource(R.string.tutorial_title_fetching))
                        LookupState.FAILED -> Text(stringResource(R.string.tutorial_title_type_it))
                        else -> Unit
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Text(stringResource(R.string.tutorial_for_variant), style = MaterialTheme.typography.titleSmall)
            VariantChips(
                contexts = state.contexts,
                modifiers = state.modifiers,
                contextId = contextId,
                onContext = { contextId = it },
                selected = modifiers,
                onModifier = { modifiers = if (it in modifiers) modifiers - it else modifiers + it },
            )

            ShareSwitch(share) { share = it }
            Button(
                enabled = link != null,
                onClick = { link?.let { onSave(it, title, contextId, modifiers.sorted(), share) } },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.tutorial_save))
            }
        }
    }
}

private enum class LookupState { IDLE, FETCHING, DONE, FAILED }
