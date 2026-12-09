@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.part

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.media.ClipSound
import dev.forgesworn.skative.media.ClipSpeed
import dev.forgesworn.skative.ui.common.sendFile
import dev.forgesworn.skative.ui.import.StepCard
import dev.forgesworn.skative.ui.import.formatDuration
import java.io.File

/**
 * Make a part (§37a.1, §25a): pick clips, order and trim them, then add a track and make it.
 * One screen in three steps, in the add-clip flow's stepper idiom. Logged in only.
 */
@Composable
fun PartScreen(sport: Sport, onBack: () -> Unit, onSavedPart: (String) -> Unit = {}, onOpenParts: () -> Unit = {}) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: PartViewModel = viewModel(
        key = "part-${sport.id}",
        factory = PartViewModel.factory(application, sport),
    )
    val state by viewModel.state.collectAsState()

    fun leave() {
        if (state.exporting) {
            viewModel.cancelExport()
            return
        }
        if (viewModel.onBack()) return
        onBack()
    }
    BackHandler(onBack = ::leave)

    val pickTrack = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) viewModel.onTrackPicked(uri.toString(), displayName(context, uri))
    }

    // External export opens the share sheet; a private save opens its own detail screen.
    LaunchedEffect(state.exported) {
        val file = state.exported ?: return@LaunchedEffect
        if (!sendFile(context, file, "video/mp4")) {
            Toast.makeText(context, context.getString(R.string.share_no_app), Toast.LENGTH_SHORT).show()
        }
        viewModel.onExportedHandled()
    }
    LaunchedEffect(state.savedPartId) {
        state.savedPartId?.let { onSavedPart(it); viewModel.onSavedHandled() }
    }

    // Kept here, above the steps, so the grid is where the rider left it after a trip to Order.
    val pickGridState = rememberLazyGridState()

    // No foreground service in phase 1: the screen stays on while the part is made.
    if (state.exporting) {
        val view = LocalView.current
        DisposableEffect(view) {
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = false }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.part_title)) },
                actions = { TextButton(onClick = onOpenParts) { Text("Saved parts") } },
                navigationIcon = {
                    IconButton(onClick = ::leave) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cancel))
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val picked = state.rows.size
            if (state.step == PartStep.PICK) {
                // The pick step is a lazy grid of its own, so hundreds of clips are not all composed at once.
                PickStep(
                    state = state,
                    viewModel = viewModel,
                    gridState = pickGridState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StepCard(
                        number = 1,
                        title = stringResource(R.string.part_step_pick),
                        summary = if (picked > 0) pluralStringResource(R.plurals.part_picked, picked, picked) else null,
                        expanded = false,
                        enabled = true,
                        onClick = { viewModel.onStepSelected(PartStep.PICK) },
                    ) {}
                    StepCard(
                        number = 2,
                        title = stringResource(R.string.part_step_order),
                        summary = if (picked > 0) stringResource(R.string.part_total, formatDuration(state.totalMs)) else null,
                        expanded = state.step == PartStep.ORDER,
                        enabled = picked > 0,
                        onClick = { viewModel.onStepSelected(PartStep.ORDER) },
                    ) {
                        OrderStep(state, viewModel)
                    }
                    StepCard(
                        number = 3,
                        title = stringResource(R.string.part_step_finish),
                        summary = null,
                        expanded = state.step == PartStep.FINISH,
                        enabled = picked > 0,
                        onClick = { viewModel.onStepSelected(PartStep.FINISH) },
                    ) {
                        FinishStep(state, viewModel, onAddTrack = { pickTrack.launch(arrayOf("audio/*")) })
                    }
                    Spacer(Modifier.height(48.dp))
                }
            }

            if (state.exporting) {
                ExportingOverlay(progress = state.progress, onCancel = viewModel::cancelExport)
            }
        }
    }

    if (state.textSheet) {
        ModalBottomSheet(
            onDismissRequest = viewModel::closeTextSheet,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            PartTextSheet(state, viewModel)
        }
    }

    state.trimRow?.let { row ->
        ModalBottomSheet(
            onDismissRequest = viewModel::closeTrim,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            PartTrimSheet(
                row = row,
                onTrimChanged = { inMs, outMs -> viewModel.onTrimChanged(row.claimId, inMs, outMs) },
                onDone = viewModel::closeTrim,
            )
        }
    }
}

@Composable
private fun PickStep(state: PartUiState, viewModel: PartViewModel, gridState: LazyGridState, modifier: Modifier) {
    val picked = state.rows.size
    val selected = state.selected
    val shown = state.shown
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // The chips and notes are the grid's first item, so they scroll away with it.
        LazyVerticalGrid(
            columns = GridCells.Fixed(GRID_COLUMNS),
            state = gridState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.part_step_pick), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (picked > 0) {
                        Text(
                            pluralStringResource(R.plurals.part_picked, picked, picked),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PartFilter.entries.forEach { filter ->
                            FilterChip(
                                selected = state.filter == filter,
                                onClick = { viewModel.onFilter(filter) },
                                label = { Text(stringResource(filter.label())) },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PartQuickSelect.entries.forEach { quick ->
                            AssistChip(
                                onClick = { viewModel.onQuickSelect(quick) },
                                label = { Text(stringResource(quick.label())) },
                            )
                        }
                        if (state.rows.isNotEmpty()) {
                            AssistChip(onClick = viewModel::clearSelection, label = { Text(stringResource(R.string.part_clear)) })
                        }
                    }
                    if (state.atCap) {
                        Text(
                            stringResource(R.string.part_cap),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (state.missing > 0) {
                        Text(
                            pluralStringResource(R.plurals.part_missing, state.missing, state.missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.loaded && shown.isEmpty()) {
                        Text(
                            stringResource(R.string.part_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(shown, key = { it.claimId }) { candidate ->
                PickTile(
                    candidate = candidate,
                    picked = candidate.claimId in selected,
                    onClick = { viewModel.onToggle(candidate.claimId) },
                    modifier = Modifier,
                )
            }
        }

        Button(
            onClick = { viewModel.onStepSelected(PartStep.ORDER) },
            enabled = state.rows.isNotEmpty(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.part_next))
        }
    }
}

@Composable
private fun PickTile(candidate: PartCandidate, picked: Boolean, onClick: () -> Unit, modifier: Modifier) {
    Column(modifier.toggleable(value = picked, role = Role.Checkbox, onValueChange = { onClick() })) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface)
                .then(
                    if (picked) {
                        Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                    } else {
                        Modifier
                    },
                ),
        ) {
            candidate.stickerPath?.let { path ->
                AsyncImage(
                    model = File(path),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (picked) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        Text(
            candidate.label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun OrderStep(state: PartUiState, viewModel: PartViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(R.string.part_order_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.rows.size > 1) {
            AllGapsRow(
                current = state.gaps.distinct().singleOrNull()?.takeIf { it == state.allGaps },
                onPick = viewModel::setAllGaps,
            )
        }
        val gaps = state.gaps
        state.rows.forEachIndexed { index, row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { viewModel.openTrim(row.claimId) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    row.candidate.stickerPath?.let { path ->
                        AsyncImage(
                            model = File(path),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(row.candidate.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            formatDuration(row.playedMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        SpeedChip(row.speed, onClick = { viewModel.cycleSpeed(row.claimId) })
                    }
                }
                IconButton(onClick = { viewModel.moveUp(row.claimId) }, enabled = index > 0) {
                    Icon(Icons.Filled.ArrowUpward, contentDescription = stringResource(R.string.part_move_up))
                }
                IconButton(onClick = { viewModel.moveDown(row.claimId) }, enabled = index < state.rows.lastIndex) {
                    Icon(Icons.Filled.ArrowDownward, contentDescription = stringResource(R.string.part_move_down))
                }
                IconButton(onClick = { viewModel.remove(row.claimId) }) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.part_remove))
                }
            }
            gaps.getOrNull(index)?.let { transition ->
                GapControl(
                    from = row.candidate.label,
                    to = state.rows[index + 1].candidate.label,
                    transition = transition,
                    onClick = { viewModel.cycleTransition(index) },
                )
            }
        }
        if (state.rows.any { it.speed != ClipSpeed.NORMAL } && state.clipSound != ClipSound.OFF) {
            Text(
                stringResource(R.string.part_slowed_muted),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = { viewModel.onStepSelected(PartStep.FINISH) },
            enabled = state.rows.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        ) {
            Text(stringResource(R.string.part_next))
        }
    }
}

@Composable
private fun FinishStep(state: PartUiState, viewModel: PartViewModel, onAddTrack: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.part_title_cards), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = state.titleCards, onCheckedChange = viewModel::setTitleCards)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.part_opening_card), style = MaterialTheme.typography.bodyLarge)
                Text(
                    state.openingTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(checked = state.openingCard, onCheckedChange = viewModel::setOpeningCard)
        }
        TextRow(count = state.texts.size, onOpen = {
            if (state.texts.isEmpty()) viewModel.addText()
            viewModel.openTextSheet()
        })
        LookPicker(state, viewModel)

        if (state.trackUri == null) {
            OutlinedButton(onClick = onAddTrack) {
                Icon(Icons.Filled.MusicNote, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.part_track_add))
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.MusicNote, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    state.trackName ?: stringResource(R.string.part_track_unnamed),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = viewModel::removeTrack) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.part_track_remove))
                }
            }
        }
        // §37b: music comes from the rider; the saved part warns again before sharing.
        Text(
            stringResource(R.string.part_track_rights),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(stringResource(R.string.part_clip_sound), style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ClipSound.entries.forEach { sound ->
                FilterChip(
                    selected = state.clipSound == sound,
                    onClick = { viewModel.setClipSound(sound) },
                    enabled = sound != ClipSound.UNDER_TRACK || state.trackUri != null,
                    label = { Text(stringResource(sound.label())) },
                )
            }
        }

        Text(
            stringResource(R.string.part_total, formatDuration(state.totalMs)),
            style = MaterialTheme.typography.titleMedium,
        )
        if (state.failed) {
            Text(
                state.missingClip?.let { stringResource(R.string.part_clip_gone, it) } ?: stringResource(R.string.part_failed),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        androidx.compose.material3.OutlinedTextField(
            value = state.partTitle, onValueChange = viewModel::setPartTitle,
            label = { Text("Part title") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        )
        state.saveError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(onClick = viewModel::savePart, enabled = state.rows.isNotEmpty() && !state.exporting,
            modifier = Modifier.fillMaxWidth()) { Text("Save part privately") }
        Text("Save it on this phone, then choose who can watch it. Original clips keep their audiences.",
            style = MaterialTheme.typography.bodySmall)
        Button(
            onClick = {
                viewModel.dismissError()
                viewModel.makePart()
            },
            enabled = state.rows.isNotEmpty() && !state.exporting,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Export to another app")
        }
    }
}

@Composable
private fun ExportingOverlay(progress: Float?, onCancel: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.6f))
            // Swallows taps, so nothing underneath changes the part while it is being made.
            .clickable(enabled = true, onClick = {}),
        contentAlignment = Alignment.Center,
    ) {
        Card(Modifier.padding(24.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.part_making), style = MaterialTheme.typography.titleMedium)
                if (progress != null) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(stringResource(R.string.part_keep_open), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) {
                    Text(stringResource(R.string.cancel))
                }
            }
        }
    }
}

private fun PartFilter.label(): Int = when (this) {
    PartFilter.IN_THE_BAG -> R.string.part_filter_in_the_bag
    PartFilter.LANDED -> R.string.part_filter_landed
    PartFilter.EVERYTHING -> R.string.part_filter_everything
}

private fun PartQuickSelect.label(): Int = when (this) {
    PartQuickSelect.THIS_MONTH -> R.string.part_quick_month
    PartQuickSelect.THIS_YEAR -> R.string.part_quick_year
    PartQuickSelect.EVERYTHING_IN_THE_BAG -> R.string.part_quick_bag
}

private fun ClipSound.label(): Int = when (this) {
    ClipSound.ON -> R.string.part_sound_on
    ClipSound.UNDER_TRACK -> R.string.part_sound_under
    ClipSound.OFF -> R.string.part_sound_off
}

/** The picked file's name as the rider's file app shows it, or null when it will not say. */
private fun displayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

private const val GRID_COLUMNS = 3
