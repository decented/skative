@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.tutorial

import android.app.Application
import android.view.LayoutInflater
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Rotate90DegreesCw
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.import.MeasuredVideoBox
import dev.forgesworn.skative.ui.import.RollShelf
import dev.forgesworn.skative.ui.import.TRIM_TRACK_INSET
import dev.forgesworn.skative.ui.import.TrimTrack
import dev.forgesworn.skative.ui.trick.ShareSwitch
import dev.forgesworn.skative.ui.trick.TutorialUploads
import dev.forgesworn.skative.ui.trick.VariantChips
import dev.forgesworn.skative.ui.train.formatMs
import kotlinx.coroutines.delay

/**
 * Uploading a video as a tutorial for one trick (§29a): pick, trim to at most
 * three minutes, then tag, title and share. The pick and trim pieces are the
 * ones the train and line flows use.
 */
@Composable
fun AddTutorialScreen(
    sport: Sport,
    trickId: String,
    onSaved: () -> Unit,
    onCancel: () -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: AddTutorialViewModel = viewModel(
        key = "add-tutorial-${sport.id}-$trickId",
        factory = AddTutorialViewModel.factory(application, sport, trickId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.savedId) { if (state.savedId != null) onSaved() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let(viewModel::onVideoPicked)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tutorial_add_upload)) },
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
                    .imePadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    stringResource(R.string.tutorial_upload_for, state.trickName),
                    style = MaterialTheme.typography.titleMedium,
                )
                when {
                    state.sourceUri == null || state.step == AddTutorialStep.PICK -> PickStep(state, viewModel) {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                    }
                    state.step == AddTutorialStep.TRIM -> TrimStep(state, viewModel)
                    else -> DetailsStep(state, viewModel)
                }

                state.error?.let { message ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                            TextButton(onClick = viewModel::dismissError) { Text(stringResource(R.string.dismiss)) }
                        }
                    }
                }
                Spacer(Modifier.height(48.dp))
            }

            if (state.saving) SavingOverlay(state.progress)
        }
    }
}

@Composable
private fun PickStep(state: AddTutorialUiState, viewModel: AddTutorialViewModel, onPick: () -> Unit) {
    if (state.busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.reading_video))
        }
        return
    }
    // A take is the app's rather than the gallery's, so the shelf is offered above the picker.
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

/** The video, its filmstrip and the two handles; the cut can be at most three minutes. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun TrimStep(state: AddTutorialUiState, viewModel: AddTutorialViewModel) {
    val context = LocalContext.current
    val uri = state.sourceUri ?: return
    val cut = state.cut ?: return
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

    TextButton(onClick = { viewModel.onStepSelected(AddTutorialStep.PICK) }) {
        Text(stringResource(R.string.pick_another_video))
    }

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
    }
    Text("${formatMs(state.playheadMs)} / ${formatMs(state.durationMs)}", style = MaterialTheme.typography.labelSmall)

    Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp + TRIM_TRACK_INSET)) {
        TrimTrack(
            range = cut.startMs.toFloat()..cut.endMs.toFloat(),
            valueRange = 0f..durationMs.toFloat(),
            playheadFraction = (state.playheadMs.toFloat() / durationMs).coerceIn(0f, 1f),
            onValueChange = { range ->
                val start = range.start.toLong()
                val end = range.endInclusive.toLong()
                viewModel.onRangeChanged(start, end)
                // Show the frame under the handle being dragged.
                seek(if (end != cut.endMs) end else start)
            },
            onValueChangeFinished = {},
            modifier = Modifier.fillMaxWidth(),
        )
    }
    Text("${formatMs(cut.startMs)} – ${formatMs(cut.endMs)}", style = MaterialTheme.typography.labelSmall)
    if (state.showsCapNotice) {
        Text(
            stringResource(R.string.tutorial_trim_selected_cap),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Button(
        onClick = { viewModel.onStepSelected(AddTutorialStep.DETAILS) },
        enabled = state.canContinue,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.next)) }
}

@Composable
private fun Filmstrip(
    state: AddTutorialUiState,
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

/** The variant chips, the title, the share switch (off until the rider turns it on) and Save. */
@Composable
private fun DetailsStep(state: AddTutorialUiState, viewModel: AddTutorialViewModel) {
    TextButton(onClick = { viewModel.onStepSelected(AddTutorialStep.TRIM) }) {
        Text(stringResource(R.string.back))
    }
    val titleFocus = remember { FocusRequester() }
    LaunchedEffect(state.titleMissing) { if (state.titleMissing) titleFocus.requestFocus() }
    OutlinedTextField(
        value = state.title,
        onValueChange = viewModel::onTitleChanged,
        label = { Text(stringResource(R.string.tutorial_upload_title_label)) },
        placeholder = { Text(stringResource(R.string.tutorial_upload_title_placeholder)) },
        isError = state.titleMissing,
        supportingText = { if (state.titleMissing) Text(stringResource(R.string.tutorial_upload_title_error)) },
        modifier = Modifier.fillMaxWidth().focusRequester(titleFocus),
    )
    Text(stringResource(R.string.tutorial_for_variant), style = MaterialTheme.typography.titleSmall)
    VariantChips(
        contexts = state.contexts,
        modifiers = state.modifiers,
        contextId = state.contextId,
        onContext = viewModel::onContextSelected,
        selected = state.modifierIds,
        onModifier = viewModel::onModifierToggled,
        discloseModifiers = true,
    )
    ShareSwitch(state.shared, hint = R.string.tutorial_upload_share_hint, label = R.string.tutorial_upload_share_label, onChange = viewModel::onSharedChanged)
    if (state.shared) NotForU18Box(state.notForU18, viewModel::onNotForU18Changed)
    Button(onClick = viewModel::save, enabled = !state.saving, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (state.shared) R.string.tutorial_save_share else R.string.tutorial_save_local))
    }
}

@Composable
private fun SavingOverlay(progress: Float) {
    Surface(color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.85f), modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(R.string.tutorial_upload_working),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.inverseOnSurface,
            )
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

private val PREVIEW_HEIGHT = 220.dp
private val FILMSTRIP_HEIGHT = 48.dp
private val PLAYHEAD_WIDTH = 2.dp
private const val PLAYHEAD_POLL_MS = 50L
