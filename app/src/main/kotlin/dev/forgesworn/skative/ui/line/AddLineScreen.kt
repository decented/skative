@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.line

import android.app.Application
import android.view.LayoutInflater
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Rotate90DegreesCw
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.TrainSaveStage
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.labelRes
import dev.forgesworn.skative.ui.import.MeasuredVideoBox
import dev.forgesworn.skative.ui.import.RollShelf
import dev.forgesworn.skative.ui.import.TRIM_TRACK_INSET
import dev.forgesworn.skative.ui.import.TrimTrack
import dev.forgesworn.skative.ui.spots.SpotPickerField
import dev.forgesworn.skative.ui.train.formatMs
import dev.forgesworn.skative.ui.train.riderColour
import kotlinx.coroutines.delay

/**
 * Tagging a line (decisions-v0.2 §25o, §35 session 12): pick the take, say where,
 * then add each trick in turn, fit it with the handles and tag it.
 */
@Composable
fun AddLineScreen(
    sport: Sport,
    onSaved: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: AddLineViewModel = viewModel(
        key = "add-line-${sport.id}",
        factory = AddLineViewModel.factory(application, sport),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.savedLineId) { state.savedLineId?.let(onSaved) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(viewModel::onVideoPicked)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.line_add_title, sport.displayName)) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cancel))
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.line_explainer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (state.step == AddLineStep.PICK || state.sourceUri == null) {
                    PickStep(state, viewModel) {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    }
                } else {
                    TextButton(onClick = { viewModel.onStepSelected(AddLineStep.PICK) }) {
                        Text(stringResource(R.string.pick_another_video))
                    }
                    WhereStep(state, viewModel)
                    MarkStep(state, viewModel)
                }

                state.error?.let { message ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            TextButton(onClick = viewModel::dismissError) { Text(stringResource(R.string.dismiss)) }
                        }
                    }
                }
                Spacer(Modifier.height(48.dp))
            }

            if (state.saving) SavingOverlay(state)
        }
    }

    state.editing?.let { draft -> TagSheet(state = state, draft = draft, viewModel = viewModel) }
}

@Composable
private fun PickStep(state: AddLineUiState, viewModel: AddLineViewModel, onPick: () -> Unit) {
    if (state.busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.reading_video))
        }
        return
    }
    // §25m: the roll camera is how a filmer shoots a line, and a take is the
    // app's rather than the gallery's, so the shelf is offered above the picker.
    if (state.rolls.isNotEmpty()) {
        RollShelf(rolls = state.rolls, onRollPicked = viewModel::onRollPicked)
        Spacer(Modifier.height(12.dp))
    }
    Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.VideoLibrary, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(if (state.sourceUri != null) R.string.pick_another_video else R.string.pick_video))
    }
}

/** Where and when, asked once for the whole take. */
@Composable
private fun WhereStep(state: AddLineUiState, viewModel: AddLineViewModel) {
    var showDatePicker by remember { mutableStateOf(false) }
    Text(
        stringResource(R.string.line_step_where),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    SpotPickerField(
        name = state.spotName,
        pickedId = state.spotId,
        suggestions = state.spotSuggestions,
        hasLocation = state.spotHasLocation,
        onNameChanged = viewModel::onSpotNameChanged,
        onPicked = viewModel::onSpotPicked,
        onKeepAsNew = viewModel::onKeepSpotAsNew,
        onLocationPermission = viewModel::onSpotLocationPermission,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.performed_on, SessionGrouper.localDate(state.performedAt)),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(onClick = { showDatePicker = true }) { Text(stringResource(R.string.change)) }
    }
    if (showDatePicker) {
        val pickerState = androidx.compose.material3.rememberDatePickerState(initialSelectedDateMillis = state.performedAt)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let(viewModel::onPerformedAtChanged)
                        showDatePicker = false
                    },
                ) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text(stringResource(R.string.cancel)) } },
        ) { DatePicker(state = pickerState) }
    }
}

/**
 * The take, a filmstrip with every trick drawn along it, the handles for the
 * selected trick, and the list of tricks.
 *
 * The player is prepared once and never re-prepared, as the train's and the
 * trim step's are: a handle drag is a seek, not a new pipeline.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun MarkStep(state: AddLineUiState, viewModel: AddLineViewModel) {
    val context = LocalContext.current
    val uri = state.sourceUri ?: return
    val player = remember(uri) { ExoPlayer.Builder(context).build() }
    var scrubbing by remember(uri) { mutableStateOf(false) }

    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)

    LaunchedEffect(uri) {
        player.setMediaItem(MediaItem.fromUri(uri))
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.prepare()
        player.playWhenReady = false
    }
    LaunchedEffect(player, uri) {
        while (true) {
            if (!scrubbing) viewModel.onPlayheadMoved(player.currentPosition)
            delay(PLAYHEAD_POLL_MS)
        }
    }

    fun seek(ms: Long) {
        viewModel.onPlayheadMoved(ms)
        player.seekTo(ms)
    }

    Text(
        stringResource(R.string.line_step_tricks),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )

    MeasuredVideoBox(rotatedSize = state.turnedSourceSize, maxHeight = PREVIEW_HEIGHT, shrinkToFit = false) { shownWidth, shownHeight ->
        val sized = if (ClipRotation.swapsSides(state.rotation)) {
            Modifier.requiredWidth(shownHeight).requiredHeight(shownWidth)
        } else {
            Modifier.requiredWidth(shownWidth).requiredHeight(shownHeight)
        }
        AndroidView(
            factory = { viewContext ->
                LayoutInflater.from(viewContext).inflate(R.layout.trim_preview_player, null) as PlayerView
            },
            update = { view ->
                view.player = player
                view.useController = state.rotation == ClipRotation.NONE
            },
            modifier = sized.graphicsLayer { rotationZ = state.rotation.toFloat() },
        )
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = viewModel::onRotateClicked) {
            Icon(Icons.Filled.Rotate90DegreesCw, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.trim_rotate))
        }
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.trim_rotate_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val durationMs = maxOf(state.durationMs, 1L)
    if (state.filmstrip.isNotEmpty()) {
        Filmstrip(state, durationMs, uri, onSeek = ::seek, onScrub = { on ->
            scrubbing = on
            player.setScrubbingModeEnabled(on)
            if (on) player.playWhenReady = false
            player.setSeekParameters(if (on) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
        })
        ChapterBar(state, durationMs, onTap = viewModel::editSegment)
    }
    Text("${formatMs(state.playheadMs)} / ${formatMs(state.durationMs)}", style = MaterialTheme.typography.labelSmall)

    // The handles for the selected trick, against the room around it.
    val index = state.selectedIndex
    if (index >= 0) {
        val spans = state.spans()
        val span = spans[index]
        val window = remember(state.selectedId, state.segments.size, state.durationMs) {
            LineMarks.window(state.spans(), index, state.durationMs)
        }
        Text(
            stringResource(R.string.line_trim_hint, index + 1),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.fillMaxWidth().padding(horizontal = TRIM_TRACK_INSET)) {
            TrimTrack(
                range = window.shownRange(span.startMs, span.endMs),
                valueRange = window.startMs.toFloat()..window.endMs.toFloat(),
                playheadFraction = window.fractionOf(state.playheadMs),
                onValueChange = { range ->
                    val start = range.start.toLong()
                    val end = range.endInclusive.toLong()
                    viewModel.onSelectedRangeChanged(start, end)
                    // Show the frame under the handle being dragged.
                    seek(if (end != span.endMs) end else start)
                },
                onValueChangeFinished = {},
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            "${formatMs(span.startMs)} – ${formatMs(span.endMs)}",
            style = MaterialTheme.typography.labelSmall,
        )
    }

    state.segments.forEachIndexed { i, draft ->
        LineRow(
            index = i,
            draft = draft,
            selected = draft.id == state.selectedId,
            fault = state.faults.firstOrNull { it.index == i },
            contextName = state.contexts.firstOrNull { it.id == draft.contextId }?.name,
            onTrim = {
                viewModel.select(draft.id)
                seek(draft.startMs)
            },
            onTag = { viewModel.editSegment(draft.id) },
        )
    }

    state.faults.forEach { fault ->
        Text(faultText(fault), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }

    OutlinedButton(onClick = viewModel::addNext, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Filled.Add, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.line_add_next))
    }
    if (state.segments.size < Lines.MIN_SEGMENTS) {
        Text(
            stringResource(R.string.line_need_two),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Button(
        onClick = viewModel::save,
        enabled = state.canSave && !state.saving,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.line_save)) }
}

@Composable
private fun Filmstrip(
    state: AddLineUiState,
    durationMs: Long,
    uri: android.net.Uri,
    onSeek: (Long) -> Unit,
    onScrub: (Boolean) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(FILMSTRIP_HEIGHT)
            .pointerInput(uri) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        onScrub(true)
                        onSeek((durationMs * (offset.x / size.width).coerceIn(0f, 1f)).toLong())
                    },
                    onDragEnd = { onScrub(false) },
                    onDragCancel = { onScrub(false) },
                ) { change, _ -> onSeek((durationMs * (change.position.x / size.width).coerceIn(0f, 1f)).toLong()) }
            }
            .pointerInput(uri) {
                detectTapGestures { offset -> onSeek((durationMs * (offset.x / size.width).coerceIn(0f, 1f)).toLong()) }
            },
    ) {
        Row(Modifier.fillMaxSize()) {
            state.filmstrip.forEach { frame ->
                Image(
                    bitmap = frame.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
        Box(
            modifier = Modifier
                .offset(x = maxWidth * (state.playheadMs.toFloat() / durationMs).coerceIn(0f, 1f) - PLAYHEAD_WIDTH / 2)
                .width(PLAYHEAD_WIDTH)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

/** Coloured blocks along the take, one per trick, numbered; the selected one is outlined by its colour being solid. */
@Composable
private fun ChapterBar(state: AddLineUiState, durationMs: Long, onTap: (String) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(CHAPTER_HEIGHT)) {
        val full = maxWidth
        Box(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp)),
        )
        state.segments.forEachIndexed { index, draft ->
            val left = full * (draft.startMs.toFloat() / durationMs).coerceIn(0f, 1f)
            val width = full * ((draft.endMs - draft.startMs).toFloat() / durationMs).coerceIn(0.01f, 1f)
            Box(
                modifier = Modifier
                    .offset(x = left)
                    .width(width)
                    .fillMaxHeight()
                    .background(
                        riderColour(index).copy(alpha = if (draft.id == state.selectedId) 1f else 0.7f),
                        RoundedCornerShape(4.dp),
                    )
                    .clickable { onTap(draft.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "${index + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color = androidx.compose.ui.graphics.Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

@Composable
private fun LineRow(
    index: Int,
    draft: LineDraft,
    selected: Boolean,
    fault: Lines.Fault?,
    contextName: String?,
    onTrim: () -> Unit,
    onTag: () -> Unit,
) {
    Surface(
        tonalElevation = if (selected) 3.dp else 0.dp,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp).clickable(onClick = onTag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        R.string.line_row_title,
                        index + 1,
                        draft.trickName.ifBlank { stringResource(R.string.line_row_untagged) },
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = if (fault != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    listOfNotNull(contextName, "${formatMs(draft.startMs)} – ${formatMs(draft.endMs)}").joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onTrim) { Text(stringResource(R.string.line_trim)) }
            TextButton(onClick = onTag) { Text(stringResource(R.string.line_tag)) }
        }
    }
}

/** Trick, obstacle, modifiers and outcome for one trick: the sport is the line's. */
@Composable
private fun TagSheet(state: AddLineUiState, draft: LineDraft, viewModel: AddLineViewModel) {
    val number = state.segments.indexOfFirst { it.id == draft.id } + 1
    AlertDialog(
        onDismissRequest = viewModel::closeEditor,
        title = { Text(stringResource(R.string.line_tag_title, number, formatMs(draft.startMs), formatMs(draft.endMs))) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.trickQuery,
                    onValueChange = viewModel::onTrickQueryChanged,
                    label = { Text(stringResource(R.string.trick)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.trickResults.take(TRICK_CHIPS).forEach { trick ->
                        AssistChip(onClick = { viewModel.onTrickSelected(trick) }, label = { Text(trick.name) })
                    }
                }

                Text(
                    stringResource(R.string.line_obstacle_label),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.contexts.forEach { obstacle ->
                        FilterChip(
                            selected = draft.contextId == obstacle.id,
                            onClick = { viewModel.onContextSelected(obstacle.id) },
                            label = { Text(obstacle.name) },
                        )
                    }
                }

                state.modifierGroups.forEach { (group, modifiers) ->
                    Text(
                        group.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        modifiers.forEach { modifier ->
                            FilterChip(
                                selected = modifier.id in draft.modifierIds,
                                onClick = { viewModel.onModifierToggled(modifier.id) },
                                label = { Text(modifier.name) },
                            )
                        }
                    }
                }

                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    Outcome.entries.forEachIndexed { i, outcome ->
                        SegmentedButton(
                            selected = draft.outcome == outcome,
                            onClick = { viewModel.onOutcomeChanged(outcome) },
                            shape = SegmentedButtonDefaults.itemShape(i, Outcome.entries.size),
                        ) { Text(stringResource(outcome.labelRes())) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::closeEditor, enabled = draft.isComplete) { Text(stringResource(R.string.done)) }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.deleteSegment(draft.id) }) { Text(stringResource(R.string.line_delete_trick)) }
        },
    )
}

@Composable
private fun SavingOverlay(state: AddLineUiState) {
    val progress = state.progress
    Surface(color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.85f), modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(
                    when (progress?.stage) {
                        TrainSaveStage.STICKER -> R.string.saving_sticker
                        TrainSaveStage.WRITING -> R.string.saving_writing
                        else -> R.string.saving_trimming
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.inverseOnSurface,
            )
            progress?.let {
                Text(
                    stringResource(R.string.line_saving_step, it.stepIndex + 1, it.stepCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                )
            }
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(
                progress = { progress?.fraction?.coerceIn(0f, 1f) ?: 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun faultText(fault: Lines.Fault): String = when (fault.problem) {
    Lines.Problem.TOO_SHORT -> stringResource(R.string.line_fault_short, fault.index + 1)
    Lines.Problem.OUT_OF_RANGE -> stringResource(R.string.line_fault_range, fault.index + 1)
    Lines.Problem.OUT_OF_ORDER -> stringResource(R.string.line_fault_order, fault.index + 1, (fault.otherIndex ?: 0) + 1)
    Lines.Problem.OVERLAP -> stringResource(R.string.line_fault_overlap, fault.index + 1, (fault.otherIndex ?: 0) + 1)
}

private val PREVIEW_HEIGHT = 220.dp
private val FILMSTRIP_HEIGHT = 48.dp
private val CHAPTER_HEIGHT = 22.dp
private val PLAYHEAD_WIDTH = 2.dp
private const val PLAYHEAD_POLL_MS = 50L
private const val TRICK_CHIPS = 10
