@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.train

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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Place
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
import androidx.compose.material3.InputChip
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
import androidx.compose.ui.graphics.Color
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
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.ui.common.labelRes
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.TrainSaveStage
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.protocol.TrainSegments
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.import.MeasuredVideoBox
import dev.forgesworn.skative.ui.import.RollShelf
import dev.forgesworn.skative.ui.spots.CoarseLocation
import kotlinx.coroutines.delay

/**
 * Tagging a train (decisions-v0.2 §15): pick the video, say where and on what
 * once, then mark in and out and say who was riding.
 */
@Composable
fun AddTrainScreen(
    sport: Sport,
    onSaved: (String) -> Unit,
    onCancel: () -> Unit,
    spotId: String? = null,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: AddTrainViewModel = viewModel(
        key = "add-train-${sport.id}-${spotId.orEmpty()}",
        factory = AddTrainViewModel.factory(application, sport, spotId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.savedTrainId) { state.savedTrainId?.let(onSaved) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(viewModel::onVideoPicked)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.train_add_title, sport.displayName)) },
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
                    stringResource(R.string.train_explainer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                StepCard(
                    number = 1,
                    title = stringResource(R.string.step_pick),
                    summary = state.source?.let {
                        stringResource(R.string.step_pick_summary, formatMs(it.durationMs), it.width, it.height)
                    },
                    expanded = state.step == AddTrainStep.PICK,
                    enabled = true,
                    onEdit = { viewModel.onStepSelected(AddTrainStep.PICK) },
                ) {
                    if (state.busy) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.reading_video))
                        }
                    } else {
                        // §25m: the roll camera is how a filmer shoots a train,
                        // and since §25m its takes are the app's rather than
                        // the gallery's -- so they are offered here, above the
                        // picker, exactly as the add-clip pick step offers them.
                        if (state.rolls.isNotEmpty()) {
                            RollShelf(rolls = state.rolls, onRollPicked = viewModel::onRollPicked)
                            Spacer(Modifier.height(12.dp))
                        }
                        Button(
                            onClick = {
                                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Filled.VideoLibrary, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(
                                    if (state.sourceUri != null) R.string.pick_another_video else R.string.pick_video,
                                ),
                            )
                        }
                    }
                }

                StepCard(
                    number = 2,
                    title = stringResource(R.string.train_step_details),
                    summary = state.contextId?.let { id ->
                        val obstacle = state.contexts.firstOrNull { it.id == id }?.name ?: id
                        listOfNotNull(obstacle, state.spotName.takeIf { it.isNotBlank() }).joinToString(" · ")
                    },
                    expanded = state.step == AddTrainStep.DETAILS,
                    enabled = state.sourceUri != null,
                    onEdit = { viewModel.onStepSelected(AddTrainStep.DETAILS) },
                ) {
                    DetailsStep(state, viewModel)
                }

                StepCard(
                    number = 3,
                    title = stringResource(R.string.train_step_segments),
                    summary = state.segments.takeIf { it.isNotEmpty() }?.let {
                        stringResource(R.string.train_segment_count, it.size)
                    },
                    expanded = state.step == AddTrainStep.SEGMENTS,
                    enabled = state.sourceUri != null && state.contextId != null,
                    onEdit = { viewModel.onStepSelected(AddTrainStep.SEGMENTS) },
                ) {
                    SegmentsStep(state, viewModel)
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

    state.editing?.let { draft ->
        SegmentEditorDialog(state = state, draft = draft, viewModel = viewModel)
    }
}

@Composable
private fun StepCard(
    number: Int,
    title: String,
    summary: String?,
    expanded: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (expanded) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (summary != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier.size(28.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (summary != null) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Text("$number", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    summary?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                }
                if (!expanded && enabled) {
                    TextButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                }
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

/** The obstacle, the spot and the date: asked once, because a train is one run. */
@Composable
private fun DetailsStep(state: AddTrainUiState, viewModel: AddTrainViewModel) {
    val context = LocalContext.current
    var showDatePicker by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onSpotLocationPermission(granted)
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.train_obstacle_label),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.contexts.forEach { obstacle ->
                FilterChip(
                    selected = state.contextId == obstacle.id,
                    onClick = { viewModel.onContextSelected(obstacle.id) },
                    label = { Text(obstacle.name) },
                )
            }
        }

        OutlinedTextField(
            value = state.spotName,
            onValueChange = viewModel::onSpotNameChanged,
            label = { Text(stringResource(R.string.spot_label)) },
            leadingIcon = { Icon(Icons.Filled.Place, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!state.spotHasLocation) {
                AssistChip(
                    onClick = {
                        if (CoarseLocation.granted(context)) {
                            viewModel.onSpotLocationPermission(true)
                        } else {
                            permission.launch(CoarseLocation.PERMISSION)
                        }
                    },
                    leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                    label = { Text(stringResource(R.string.use_my_location)) },
                )
            }
            state.spotSuggestions.forEach { suggestion ->
                AssistChip(
                    onClick = { viewModel.onSpotPicked(suggestion) },
                    label = { Text(suggestion.subtitle?.let { "${suggestion.name} · $it" } ?: suggestion.name) },
                )
            }
            if (state.spotName.isNotBlank() && state.spotId == null) {
                AssistChip(
                    onClick = viewModel::onKeepSpotAsNew,
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    label = { Text(stringResource(R.string.add_spot_named, state.spotName.trim())) },
                )
            }
        }

        // §17: whose boards were under the run. On the train and not on each
        // segment, like the sport and the obstacle -- the filmer is asked
        // once, and a rider who takes their segment as a claim tags their own.
        Text(
            stringResource(R.string.brands_label),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        if (state.taggedBrands.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.taggedBrands.forEach { brand ->
                    InputChip(
                        selected = true,
                        onClick = { viewModel.removeBrand(brand.id) },
                        label = { Text(brand.name) },
                        trailingIcon = {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.remove))
                        },
                    )
                }
            }
        }
        OutlinedTextField(
            value = state.brandQuery,
            onValueChange = viewModel::onBrandQuery,
            label = { Text(stringResource(R.string.brands_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.brandSuggestions.forEach { brand ->
                AssistChip(onClick = { viewModel.addBrand(brand.id) }, label = { Text(brand.name) })
            }
            if (state.canAddTypedBrand) {
                AssistChip(
                    onClick = viewModel::addTypedBrand,
                    leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    label = { Text(stringResource(R.string.add_brand_named, state.brandQuery.trim())) },
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.performed_on, SessionGrouper.localDate(state.performedAt)),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = { showDatePicker = true }) { Text(stringResource(R.string.change)) }
        }

        Button(
            onClick = { viewModel.onStepSelected(AddTrainStep.SEGMENTS) },
            enabled = state.contextId != null,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.next)) }
    }

    if (showDatePicker) {
        val pickerState = androidx.compose.material3.rememberDatePickerState(
            initialSelectedDateMillis = state.performedAt,
        )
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
 * The timeline: the whole source video, a filmstrip, a playhead, and the two
 * buttons that make a segment.
 *
 * The player is prepared once and never re-prepared, exactly as the trim step's
 * is: a mark is a seek, not a new pipeline.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun SegmentsStep(state: AddTrainUiState, viewModel: AddTrainViewModel) {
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

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // ExoPlayer cannot turn its own surface, so the rotate button turns
        // the view instead -- the same technique and the same
        // `trim_preview_player.xml` (texture-view-backed; see its own doc
        // comment for why a plain `PlayerView`'s default SurfaceView will not
        // do) the single-clip trim step uses, sized the same way: measured to
        // the shape the turned video will be, before the turn is applied, or
        // a quarter turn of a box the width of the screen ends up that tall.
        MeasuredVideoBox(
            rotatedSize = state.turnedSourceSize,
            maxHeight = PREVIEW_HEIGHT,
            shrinkToFit = false,
        ) { shownWidth, shownHeight ->
            val sized = if (ClipRotation.swapsSides(state.rotation)) {
                Modifier.requiredWidth(shownHeight).requiredHeight(shownWidth)
            } else {
                Modifier.requiredWidth(shownWidth).requiredHeight(shownHeight)
            }
            AndroidView(
                factory = { viewContext ->
                    LayoutInflater.from(viewContext)
                        .inflate(R.layout.trim_preview_player, null) as PlayerView
                },
                update = { view ->
                    view.player = player
                    // The native seek bar turns with the picture and is
                    // awkward to reach rotated; hidden while turned, and the
                    // filmstrip's own scrub below -- already time-based, not
                    // screen-based -- takes over marking in and out.
                    view.useController = state.rotation == ClipRotation.NONE
                },
                modifier = sized.graphicsLayer { rotationZ = state.rotation.toFloat() },
            )
        }

        // The single-clip flow's rotate control, once for the whole train
        // (§25g): every segment is cut from this one source, so there is one
        // answer to "which way is up", not one per rider.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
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
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(FILMSTRIP_HEIGHT)
                    .pointerInput(uri) {
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                scrubbing = true
                                player.playWhenReady = false
                                player.setScrubbingModeEnabled(true)
                                player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                                seek((durationMs * (offset.x / size.width).coerceIn(0f, 1f)).toLong())
                            },
                            onDragEnd = {
                                scrubbing = false
                                player.setScrubbingModeEnabled(false)
                                player.setSeekParameters(SeekParameters.EXACT)
                            },
                            onDragCancel = {
                                scrubbing = false
                                player.setScrubbingModeEnabled(false)
                                player.setSeekParameters(SeekParameters.EXACT)
                            },
                        ) { change, _ ->
                            seek((durationMs * (change.position.x / size.width).coerceIn(0f, 1f)).toLong())
                        }
                    }
                    .pointerInput(uri) {
                        detectTapGestures { offset ->
                            seek((durationMs * (offset.x / size.width).coerceIn(0f, 1f)).toLong())
                        }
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
                state.markInMs?.let { mark ->
                    Box(
                        modifier = Modifier
                            .offset(x = maxWidth * (mark.toFloat() / durationMs).coerceIn(0f, 1f))
                            .width(2.dp)
                            .fillMaxHeight()
                            .background(MaterialTheme.colorScheme.tertiary),
                    )
                }
                Box(
                    modifier = Modifier
                        .offset(
                            x = maxWidth * (state.playheadMs.toFloat() / durationMs).coerceIn(0f, 1f) -
                                PLAYHEAD_WIDTH / 2,
                        )
                        .width(PLAYHEAD_WIDTH)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary),
                )
            }

            // The chapter bar: every segment, in its place along the timeline.
            ChapterBar(state = state, durationMs = durationMs, onTap = viewModel::editSegment)
        }

        Text(
            "${formatMs(state.playheadMs)} / ${formatMs(state.durationMs)}",
            style = MaterialTheme.typography.labelSmall,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = viewModel::markIn, modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(
                        if (state.markInMs == null) R.string.train_mark_in else R.string.train_mark_in_move,
                    ),
                )
            }
            Button(
                onClick = viewModel::markOut,
                enabled = state.markInMs != null,
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(R.string.train_mark_out)) }
        }
        state.markInMs?.let { mark ->
            Text(
                stringResource(R.string.train_mark_in_at, formatMs(mark)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
            )
        }

        state.segments.forEachIndexed { index, draft ->
            SegmentRow(
                index = index,
                draft = draft,
                fault = state.faults.firstOrNull { it.index == index },
                onClick = { viewModel.editSegment(draft.id) },
                onDelete = { viewModel.deleteSegment(draft.id) },
            )
        }

        state.faults.forEach { fault ->
            Text(
                faultText(fault),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Button(
            onClick = viewModel::save,
            enabled = state.canSave && !state.saving,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.train_save)) }
    }
}

/** Coloured blocks along the timeline, one per segment, labelled rider and trick. */
@Composable
private fun ChapterBar(state: AddTrainUiState, durationMs: Long, onTap: (String) -> Unit) {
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
            val width = full * (draft.durationMs.toFloat() / durationMs).coerceIn(0.01f, 1f)
            Box(
                modifier = Modifier
                    .offset(x = left)
                    .width(width)
                    .fillMaxHeight()
                    .background(riderColour(index), RoundedCornerShape(4.dp))
                    .clickable { onTap(draft.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    draft.riderName.take(CHAPTER_LABEL_CHARS),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

@Composable
private fun SegmentRow(
    index: Int,
    draft: SegmentDraft,
    fault: TrainSegments.Fault?,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (fault != null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surface,
        onClick = onClick,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(12.dp).background(riderColour(index), RoundedCornerShape(3.dp)))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    draft.riderName + " · " + (draft.trickName.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.train_no_trick_yet)),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${formatMs(draft.startMs)}–${formatMs(draft.endMs)}" +
                        // §20a: whichever of the three it is, said once.
                        if (draft.outcome.isAttempt) " · ${stringResource(draft.outcome.labelRes())}" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.train_delete_segment))
            }
        }
    }
}

/** Who was riding, what they did, and whether they rolled away. */
@Composable
private fun SegmentEditorDialog(state: AddTrainUiState, draft: SegmentDraft, viewModel: AddTrainViewModel) {
    AlertDialog(
        onDismissRequest = viewModel::closeEditor,
        title = {
            Text(stringResource(R.string.train_segment_at, formatMs(draft.startMs), formatMs(draft.endMs)))
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.train_who_is_riding),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.riders.forEach { rider ->
                        FilterChip(
                            selected = draft.riderPubkey == rider.pubkey,
                            onClick = { viewModel.onRiderSelected(rider) },
                            label = { Text(rider.name) },
                        )
                    }
                }
                if (draft.riderPubkey != null) {
                    Text(
                        stringResource(R.string.train_offer_note, draft.riderName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedTextField(
                    value = state.trickQuery,
                    onValueChange = viewModel::onTrickQueryChanged,
                    label = { Text(stringResource(R.string.trick)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.trickResults.take(TRICK_CHIPS).forEach { trick ->
                        AssistChip(
                            onClick = { viewModel.onTrickSelected(trick) },
                            label = { Text(trick.name) },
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
                    Outcome.entries.forEachIndexed { index, outcome ->
                        SegmentedButton(
                            selected = draft.outcome == outcome,
                            onClick = { viewModel.onOutcomeChanged(outcome) },
                            shape = SegmentedButtonDefaults.itemShape(index, Outcome.entries.size),
                        ) {
                            Text(
                                stringResource(
                                    outcome.labelRes(),
                                ),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = viewModel::closeEditor, enabled = draft.isComplete) {
                Text(stringResource(R.string.done))
            }
        },
        dismissButton = {
            TextButton(onClick = { viewModel.deleteSegment(draft.id) }) {
                Text(stringResource(R.string.train_delete_segment))
            }
        },
    )
}

@Composable
private fun SavingOverlay(state: AddTrainUiState) {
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
                        TrainSaveStage.TRAIN_CLIP -> R.string.train_saving_whole
                        TrainSaveStage.STICKER -> R.string.saving_sticker
                        TrainSaveStage.OFFERING -> R.string.train_saving_offer
                        TrainSaveStage.WRITING -> R.string.saving_writing
                        else -> R.string.saving_trimming
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.inverseOnSurface,
            )
            progress?.let {
                Text(
                    stringResource(R.string.train_saving_step, it.stepIndex + 1, it.stepCount) +
                        (it.riderName?.let { name -> " · $name" } ?: ""),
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
private fun faultText(fault: TrainSegments.Fault): String = when (fault.problem) {
    TrainSegments.Problem.EMPTY_SPAN -> stringResource(R.string.train_fault_empty, fault.index + 1)
    TrainSegments.Problem.OUT_OF_RANGE -> stringResource(R.string.train_fault_range, fault.index + 1)
    TrainSegments.Problem.OUT_OF_ORDER -> stringResource(R.string.train_fault_order, fault.index + 1)
    TrainSegments.Problem.RIDER_OVERLAP -> stringResource(
        R.string.train_fault_overlap,
        fault.index + 1,
        (fault.otherIndex ?: 0) + 1,
    )
}

/**
 * A colour per segment, by position rather than by rider.
 *
 * The bar's job is to make the segments distinguishable at a glance; there are
 * rarely more than a handful, and colouring by rider would need a palette as
 * long as the friend list.
 */
internal fun riderColour(index: Int): Color = CHAPTER_COLOURS[index % CHAPTER_COLOURS.size]

private val CHAPTER_COLOURS = listOf(
    Color(0xFF3F7D58),
    Color(0xFF2E5EAA),
    Color(0xFFB4553E),
    Color(0xFF7A4E9B),
    Color(0xFF9A7A1E),
    Color(0xFF2F7F8F),
)

private val PREVIEW_HEIGHT = 220.dp
private val FILMSTRIP_HEIGHT = 48.dp
private val CHAPTER_HEIGHT = 22.dp
private val PLAYHEAD_WIDTH = 2.dp
private const val PLAYHEAD_POLL_MS = 50L
private const val CHAPTER_LABEL_CHARS = 8
private const val TRICK_CHIPS = 10

internal fun formatMs(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    val tenths = (millis % 1000) / 100
    return if (minutes > 0) "%d:%02d.%d".format(minutes, seconds, tenths) else "%d.%ds".format(seconds, tenths)
}
