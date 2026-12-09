@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.import

import android.app.Application
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Rotate90DegreesCw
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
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
import dev.forgesworn.skative.ui.common.rememberPlayerFailed
import dev.forgesworn.skative.ui.common.PlayerFailure
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The add-clip stepper: pick, trim, sticker, tag, save. One vertical scroll so
 * the rider can see how far along they are and jump back a step.
 */
@Composable
fun AddClipScreen(
    sport: Sport,
    onSaved: (String) -> Unit,
    onCancel: () -> Unit,
    spotId: String? = null,
    sourceVideoId: String? = null,
    /** The trick page's "Add a clip of this", and a "next variant" chip (§35 review). */
    trickId: String? = null,
    contextId: String? = null,
    /** The rolls shelf's way into To sort (decisions-v0.2 §38b). */
    onOpenToSort: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: AddClipViewModel = viewModel(
        key = "add-clip-${sport.id}-${spotId.orEmpty()}-${sourceVideoId.orEmpty()}-${trickId.orEmpty()}-${contextId.orEmpty()}",
        factory = AddClipViewModel.factory(application, sport, spotId, sourceVideoId, trickId, contextId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(state.savedClaimId) {
        state.savedClaimId?.let { claimId ->
            // §25m: the clip is saved, but the take did not end up where the
            // rider asked. A toast rather than this screen's error card,
            // because this screen is on its way out -- the message has to
            // arrive over whatever comes back.
            state.takeNotice?.let { notice ->
                Toast.makeText(application, notice, Toast.LENGTH_LONG).show()
            }
            onSaved(claimId)
        }
    }

    // Several at once, because the rider cannot tell four attempts at the same
    // trick apart from the picker's thumbnails; the pick step plays them
    // instead. Eight is as many as fit a strip that is read at a glance.
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = CANDIDATE_LIMIT),
    ) { uris ->
        viewModel.onVideosPicked(uris)
    }

    fun openPicker() {
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    /**
     * Back, and the two different things it now means.
     *
     * Mid-stepper it steps back: out of the trim or the sticker and onto the
     * shortlist with it intact, so realising this is the wrong try of the trick
     * costs a tap rather than the whole screen and a fresh trip through the
     * picker. Only from the pick step -- where there is nothing left to
     * reconsider -- does back leave.
     *
     * A save in flight is the exception, and it keeps the rule it already had:
     * [AddClipUiState.steppedBack] never intercepts while saving, so back falls
     * through to here, cancels the save and goes. Left to finish in the
     * background it would have no screen to report a claim id to, and half a
     * trim is worth less than the storage it holds.
     */
    fun leaveStep() {
        if (viewModel.onBack()) return
        if (state.saving) viewModel.cancelSave()
        onCancel()
    }

    BackHandler(onBack = ::leaveStep)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.add_clip_title, sport.displayName)) },
                navigationIcon = {
                    IconButton(onClick = ::leaveStep) {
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
                StepCard(
                    number = 1,
                    title = stringResource(R.string.step_pick),
                    summary = state.source?.let { source ->
                        // The turned size, not the source's: once the rider has
                        // rotated the clip this line is describing the shape
                        // that will be written, and it has to agree with the
                        // preview above it.
                        val (width, height) = state.turnedSourceSize ?: (source.width to source.height)
                        stringResource(R.string.step_pick_summary, formatDuration(source.durationMs), width, height)
                    },
                    expanded = state.step == AddClipStep.PICK,
                    enabled = true,
                    onClick = { viewModel.onStepSelected(AddClipStep.PICK) },
                ) {
                    PickStep(
                        state = state,
                        onCandidateSelected = viewModel::onCandidateSelected,
                        onUseCandidate = viewModel::useSelectedCandidate,
                        onRollPicked = viewModel::onRollPicked,
                        onRemoveRoll = viewModel::removeRoll,
                        onPick = ::openPicker,
                        onOpenToSort = onOpenToSort,
                    )
                }

                StepCard(
                    number = 2,
                    title = stringResource(R.string.step_trim),
                    summary = state.sourceUri?.let {
                        stringResource(R.string.step_trim_summary, formatDuration(state.trimDurationMs))
                    },
                    expanded = state.step == AddClipStep.TRIM,
                    enabled = state.sourceUri != null,
                    onClick = { viewModel.onStepSelected(AddClipStep.TRIM) },
                ) {
                    TrimStep(state = state, viewModel = viewModel)
                }

                StepCard(
                    number = 3,
                    title = stringResource(R.string.step_sticker),
                    summary = state.sourceUri?.let { stringResource(R.string.step_sticker_summary) },
                    expanded = state.step == AddClipStep.STICKER,
                    enabled = state.sourceUri != null,
                    onClick = { viewModel.onStepSelected(AddClipStep.STICKER) },
                ) {
                    StickerStep(state = state, viewModel = viewModel)
                }

                StepCard(
                    number = 4,
                    title = stringResource(R.string.step_tag),
                    summary = state.trick?.name,
                    expanded = state.step == AddClipStep.TAG,
                    enabled = state.sourceUri != null,
                    onClick = { viewModel.onStepSelected(AddClipStep.TAG) },
                ) {
                    TagStep(state = state, viewModel = viewModel)
                }

                state.error?.let { message ->
                    ErrorCard(message = message, onRetry = viewModel::save, onDismiss = viewModel::dismissError)
                }

                Spacer(Modifier.height(48.dp))
            }

            if (state.saving) {
                SavingOverlay(state = state)
            }
        }
    }
}

@Composable
internal fun StepCard(
    number: Int,
    title: String,
    summary: String?,
    expanded: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (expanded) {
                MaterialTheme.colorScheme.surfaceVariant
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (summary != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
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
                    summary?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                    }
                }
                if (!expanded && enabled) {
                    androidx.compose.material3.TextButton(onClick = onClick) {
                        Text(stringResource(R.string.edit))
                    }
                }
            }
            if (expanded) {
                Spacer(Modifier.height(8.dp))
                content()
            }
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun TrimStep(state: AddClipUiState, viewModel: AddClipViewModel) {
    val context = LocalContext.current
    val uri = state.sourceUri ?: return
    val player = remember(uri) { ExoPlayer.Builder(context).build() }

    DisposableEffect(player) {
        onDispose { player.release() }
    }
    PauseOnStop(player)

    // The source goes in once and stays in. Rebuilding a clipped MediaItem on
    // every drag frame was what made the preview flash black and then jump:
    // each change tore the playback pipeline down and re-prepared it. The
    // selected range is looped by the position poll below instead, so a drag
    // is nothing but a seek on a player that is already prepared.
    LaunchedEffect(uri) {
        player.setMediaItem(MediaItem.fromUri(uri))
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.prepare()
        player.seekTo(viewModel.state.value.trimStartMs)
        player.playWhenReady = true
    }

    var scrubbing by remember(uri) { mutableStateOf(false) }
    var positionMs by remember(uri) { mutableLongStateOf(state.trimStartMs) }

    fun rangeNow(): LongRange {
        val snapshot = viewModel.state.value
        val from = snapshot.trimStartMs
        return from..maxOf(snapshot.trimEndMs, from + 1)
    }

    fun beginScrub() {
        if (scrubbing) return
        scrubbing = true
        // Paused, or the player carries on from wherever the last seek landed
        // the moment the finger stops moving.
        player.playWhenReady = false
        // Scrubbing mode is built for exactly this: it keeps the decoder warm
        // and renders each seek's frame instead of blanking between them.
        player.setScrubbingModeEnabled(true)
        player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
    }

    // Clamped to the *view window*, not to the selection: since §25l the
    // filmstrip shows the window, so a finger dragged across it has to be able
    // to reach the frames either side of the cut -- and the playhead has to
    // stay under the finger while it does. The loop below pulls playback back
    // inside the in-point and out-point as soon as the finger lets go.
    fun scrubTo(ms: Long) {
        val window = viewModel.state.value.viewWindow
        val target = ms.coerceIn(window.startMs, window.endMs)
        positionMs = target
        player.seekTo(target)
    }

    fun endScrub(resumeFromMs: Long) {
        if (!scrubbing) return
        scrubbing = false
        player.setScrubbingModeEnabled(false)
        // Settle on the exact frame the finger left, not the nearest keyframe.
        player.setSeekParameters(SeekParameters.EXACT)
        player.seekTo(resumeFromMs)
        positionMs = resumeFromMs
        player.playWhenReady = true
    }

    // One poll drives both the playhead and the range loop.
    LaunchedEffect(player, uri) {
        while (true) {
            if (!scrubbing) {
                val bounds = rangeNow()
                val current = player.currentPosition
                if (current >= bounds.last || current + LOOP_SLACK_MS < bounds.first) {
                    player.seekTo(bounds.first)
                    positionMs = bounds.first
                } else {
                    positionMs = current.coerceIn(bounds.first, bounds.last)
                }
            }
            delay(PLAYHEAD_POLL_MS)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        if (rememberPlayerFailed(player)) {
            // The picker's grant is what this is playing, and a grant does not
            // survive the picker session -- so the honest line is about the
            // source rather than about the app.
            PlayerFailure(stringResource(R.string.player_failed_source), Modifier.fillMaxWidth().height(TRIM_FRAME_HEIGHT))
        } else {
            // ExoPlayer cannot turn its own surface, so the rotate button
            // turns the view instead -- and a turned view has to be laid out
            // at the size it will be *before* the turn, or a quarter turn of a
            // box the width of the screen ends up that tall.
            //
            // The box is measured rather than left to the player: `graphicsLayer`
            // rotates what is drawn and not what was laid out, so the frame the
            // rider sees is only the right size if this works out the shape the
            // clip will be, fits that inside the row, and then hands the player
            // the un-turned version of it.
            // shrinkToFit = false: the slider and filmstrip below are laid
            // out at a fixed row height and must not move when the rider
            // switches to a wide clip -- see MeasuredVideoBox's doc comment.
            MeasuredVideoBox(
                rotatedSize = state.turnedSourceSize,
                maxHeight = TRIM_FRAME_HEIGHT,
                shrinkToFit = false,
            ) { shownWidth, shownHeight ->
                // required*, not width/height: a quarter turn's box is
                // taller than the row it sits in, and the ordinary size
                // modifiers are clamped by the parent's constraints --
                // which silently shrank the preview to a third of the
                // width. Nothing is drawn out of bounds, because what
                // is drawn is the turned version, and that fits.
                val sized = if (ClipRotation.swapsSides(state.rotation)) {
                    Modifier.requiredWidth(shownHeight).requiredHeight(shownWidth)
                } else {
                    Modifier.requiredWidth(shownWidth).requiredHeight(shownHeight)
                }
                AndroidView(
                    // Inflated rather than constructed: `surface_type` is an
                    // XML-only attribute, and this one has to be a texture
                    // view for the turn above to reach the picture. The
                    // layout also carries the two settings this preview always
                    // wanted -- no controller, and hold the last frame rather
                    // than dropping to the shutter between frames.
                    factory = { viewContext ->
                        LayoutInflater.from(viewContext)
                            .inflate(R.layout.trim_preview_player, null) as PlayerView
                    },
                    update = { view -> view.player = player },
                    modifier = sized.graphicsLayer { rotationZ = state.rotation.toFloat() },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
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

        val bounds = state.trimStartMs..maxOf(state.trimEndMs, state.trimStartMs + 1)
        // What the bar is showing, which everything below reads from: the
        // strip's twelve frames, the slider's value range, the playhead on
        // both, and where a finger on the strip lands (§25l).
        val window = state.viewWindow
        if (state.filmstrip.isNotEmpty()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .height(FILMSTRIP_HEIGHT)
                    // Pinch zooms the timeline; one finger pans it once it is
                    // zoomed in, and scrubs when it is not. The range handles
                    // live on the slider below and are left alone.
                    .timelineGestures(
                        key = uri,
                        zoomed = {
                            val snapshot = viewModel.state.value
                            snapshot.viewWindow.isZoomedIn(snapshot.sourceDurationMs)
                        },
                        onZoom = viewModel::onTimelineZoom,
                        onPan = viewModel::onTimelinePan,
                        onScrub = { fraction ->
                            beginScrub()
                            scrubTo(timeAtFraction(viewModel, fraction))
                        },
                        onSettled = {
                            endScrub(positionMs)
                            viewModel.onTimelineSettled()
                        },
                    )
                    .pointerInput(uri) {
                        detectTapGestures { offset ->
                            val target = timeAtFraction(viewModel, offset.x / size.width)
                            positionMs = target
                            player.seekTo(target)
                            player.playWhenReady = true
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
                // The window's fraction, which is exactly what the slider's
                // track draws below: one position, two controls.
                //
                // Inset by TRIM_TRACK_INSET, because the strip spans the whole
                // width and the track below it does not -- Material's track
                // begins half a thumb in from each edge. Without the inset the
                // two markers are the same fraction of two different widths
                // and drift apart by up to 10dp, which is exactly the "they
                // are not one control" this was meant to fix.
                val played = window.fractionOf(positionMs)
                val trackWidth = (maxWidth - TRIM_TRACK_INSET * 2).coerceAtLeast(0.dp)
                Box(
                    modifier = Modifier
                        .offset(x = TRIM_TRACK_INSET + trackWidth * played - PLAYHEAD_WIDTH / 2)
                        .width(PLAYHEAD_WIDTH)
                        .fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
            // Clamped into the cut: the scrub can now reach frames either side
            // of it (the strip shows the whole window), and "how far into the
            // clip you are" has no honest reading outside the clip -- least of
            // all a negative one.
            val intoClip = (positionMs - bounds.first).coerceIn(0L, state.trimDurationMs)
            Text(
                "${formatDuration(intoClip)} / ${formatDuration(state.trimDurationMs)}",
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        // The selection as the slider is shown it: both ends pulled inside the
        // window. Derived rather than held in a `remember`, because the
        // selection lives in the view model and the window can move under it
        // at any moment -- and because handing Material a start above its own
        // end is a crash, not a wrong picture.
        val shown = window.shownRange(state.trimStartMs, state.trimEndMs)
        // The cut as it stood when a second finger came down on the bar: the
        // slider jumps a handle to the first finger as it lets go, and this is
        // what puts it back (see trimBarPinch).
        val heldCut = remember { longArrayOf(0L, 0L) }
        TrimTrack(
            // Pinch zooms the window from the bar as well as the strip -- the
            // bar is where the rider's fingers already are, and without the
            // strip (it has not loaded yet, or never will) it is the only way
            // in. One finger is still the slider's (§43).
            modifier = Modifier.trimBarPinch(
                key = uri,
                onHold = {
                    val cut = viewModel.state.value
                    heldCut[0] = cut.trimStartMs
                    heldCut[1] = cut.trimEndMs
                },
                onRelease = { viewModel.onTrimChanged(heldCut[0], heldCut[1]) },
                onZoom = viewModel::onTimelineZoom,
                onPan = viewModel::onTimelinePan,
                onSettled = viewModel::onTimelineSettled,
            ),
            range = shown,
            // The window, not the whole source: that is what makes the handles
            // spread out when the rider pinches.
            valueRange = window.startMs.toFloat()..window.endMs.toFloat(),
            playheadFraction = window.fractionOf(positionMs),
            onValueChange = { next ->
                beginScrub()
                // Follow whichever handle the finger is on, so the preview
                // shows the frame that handle is choosing.
                val movedEnd = abs(next.endInclusive - shown.endInclusive) >=
                    abs(next.start - shown.start)
                // Only the handle that moved is written back. The other one is
                // sent its *real* value, not the value the slider was shown:
                // a handle parked on the window's edge because the cut runs
                // off it would otherwise be rewritten to that edge the moment
                // the rider nudged the other one.
                val cut = viewModel.state.value
                if (movedEnd) {
                    viewModel.onTrimChanged(cut.trimStartMs, next.endInclusive.toLong())
                } else {
                    viewModel.onTrimChanged(next.start.toLong(), cut.trimEndMs)
                }
                scrubTo((if (movedEnd) next.endInclusive else next.start).toLong())
            },
            onValueChangeFinished = {
                endScrub(viewModel.state.value.trimStartMs)
                viewModel.onTrimSettled()
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration(state.trimStartMs), style = MaterialTheme.typography.labelMedium)
            Text(
                stringResource(R.string.trim_length, formatDuration(state.trimDurationMs)),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(formatDuration(state.trimEndMs), style = MaterialTheme.typography.labelMedium)
        }
        Button(
            onClick = { viewModel.onStepSelected(AddClipStep.STICKER) },
            // A cut shorter than half a second is not a clip, and three steps
            // further on it is a failed export. The floor in `onTrimChanged`
            // means this only refuses a selection that arrived some other way
            // -- a source that is itself shorter than the floor gets its whole
            // self as the floor, so this is never a dead end.
            enabled = state.trimIsUsable,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            Text(stringResource(R.string.next))
        }
    }
}

/**
 * Where in the *shown window* a fraction of the filmstrip's width lands --
 * which is the same stretch the twelve frames under the finger were cut from,
 * and the same one the slider spans (§25l).
 */
private fun timeAtFraction(viewModel: AddClipViewModel, fraction: Float): Long =
    viewModel.state.value.viewWindow.timeAt(fraction)

@Composable
private fun StickerStep(state: AddClipUiState, viewModel: AddClipViewModel) {
    Column(Modifier.fillMaxWidth()) {
        val preview = state.stickerPreview
        // The box is shaped by the *last frame decoded*, which the view model
        // keeps, rather than by the bitmap on screen: the shape survives the
        // moment a preview is null, and it is one value for the coarse drag
        // frame and the settled frame that replaces it. Not that the box never
        // re-measures -- a 720 frame and the 360 one before it round their
        // aspect slightly differently, and a rotate changes it outright -- but
        // it no longer re-measures from whichever bitmap happens to have
        // landed.
        val frameAspect = if (state.stickerFrameWidth > 0 && state.stickerFrameHeight > 0) {
            state.stickerFrameWidth.toFloat() / state.stickerFrameHeight.toFloat()
        } else {
            null
        }
        if (preview == null || frameAspect == null) {
            Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            // heightIn, not height: a landscape frame laid out from its height
            // first comes out wider than the card and is clipped on both sides,
            // which hides the frame's real left and right edges and puts the
            // crop square somewhere other than where it is being dragged.
            BoxWithConstraints(
                modifier = Modifier
                    .heightIn(max = STICKER_PREVIEW_HEIGHT)
                    .aspectRatio(frameAspect),
            ) {
                val boxWidth = maxWidth
                val boxHeight = maxHeight
                val shorterSide = minOf(boxWidth, boxHeight)

                // A frame that arrives while the finger is still moving is
                // swapped in hard -- the rider is scrubbing and wants the
                // picture now -- and the settled frame that replaces it is
                // faded in, because that one lands after the finger has
                // stopped and a hard swap there is the "then it jumps".
                Crossfade(
                    targetState = preview,
                    animationSpec = tween(if (state.stickerPreviewPrecise) SETTLE_FADE_MS else 0),
                    label = "sticker frame",
                ) { frame ->
                    Image(
                        bitmap = frame.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }

                // The gestures live on the frame, not on the square: `size`
                // inside pointerInput is the node's own size, so hanging them
                // off the square divided the pan by the square's side instead
                // of the frame's and the crop ran away from the finger.
                //
                // Keyed on the source and not on the preview bitmap: keyed on
                // the bitmap, every decoded frame tore the gesture detector
                // down and built a new one, so a drag in flight when a frame
                // landed was simply dropped. Everything the block needs is
                // read when the finger moves -- the node's own `size`, and the
                // crop out of the view model -- so nothing here goes stale.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(state.sourceUri) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val current = viewModel.state.value
                                viewModel.onCropChanged(
                                    x = current.cropX + pan.x / size.width,
                                    y = current.cropY + pan.y / size.height,
                                    size = current.cropSize * zoom,
                                )
                            }
                        },
                ) {
                    Box(
                        modifier = Modifier
                            .offset(x = boxWidth * state.cropX, y = boxHeight * state.cropY)
                            .size(shorterSide * state.cropSize)
                            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp)),
                    )
                }
            }
            }
        }

        Text(
            stringResource(R.string.sticker_hint),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 8.dp),
        )

        var scrub by remember(state.trimStartMs, state.trimEndMs) {
            mutableStateOf(state.stickerFrameMs.toFloat())
        }
        Slider(
            value = scrub.coerceIn(state.trimStartMs.toFloat(), state.trimEndMs.toFloat().coerceAtLeast(1f)),
            onValueChange = {
                scrub = it
                viewModel.onStickerFrameChanged(it.toLong())
            },
            valueRange = state.trimStartMs.toFloat()..state.trimEndMs.toFloat().coerceAtLeast(state.trimStartMs + 1f),
            onValueChangeFinished = { viewModel.onStickerFrameSettled() },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                stringResource(R.string.sticker_size, (state.cropSize * 100).roundToInt()),
                style = MaterialTheme.typography.labelMedium,
            )
            Text(formatDuration(state.stickerFrameMs), style = MaterialTheme.typography.labelMedium)
        }
        Slider(
            value = state.cropSize,
            onValueChange = { viewModel.onCropChanged(state.cropX, state.cropY, it) },
            valueRange = 0.1f..1f,
        )
        Button(
            onClick = { viewModel.onStepSelected(AddClipStep.TAG) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.next))
        }
    }
}

@Composable
private fun ErrorCard(message: String, onRetry: () -> Unit, onDismiss: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                stringResource(R.string.save_failed),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                androidx.compose.material3.TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
            }
        }
    }
}

@Composable
private fun SavingOverlay(state: AddClipUiState) {
    Surface(
        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.85f),
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(
                    when (state.progressStep) {
                        SaveStage.TRIMMING -> R.string.saving_trimming
                        SaveStage.STICKER -> R.string.saving_sticker
                        else -> R.string.saving_writing
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.inverseOnSurface,
            )
            Spacer(Modifier.height(16.dp))
            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** As many videos as a rider can hold in their head at once, and a strip can show. */
private const val CANDIDATE_LIMIT = 8

/** Tall enough to frame a sticker, short enough to leave the sliders visible. */
private val STICKER_PREVIEW_HEIGHT = 300.dp

/**
 * How long the settled sticker frame takes to replace the coarse one. Long
 * enough to read as the picture resolving rather than as it changing, short
 * enough that the rider is not waiting for it.
 */
private const val SETTLE_FADE_MS = 180

/** The trim preview's cap: the slider and filmstrip below it must stay reachable. */
private val TRIM_FRAME_HEIGHT = 220.dp

private val FILMSTRIP_HEIGHT = 48.dp
private val PLAYHEAD_WIDTH = 2.dp

/** Fast enough that the playhead reads as continuous, cheap enough to poll. */
private const val PLAYHEAD_POLL_MS = 50L

/** Never re-seek to the range start over a rounding error's worth of drift. */
private const val LOOP_SLACK_MS = 100L

internal fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    val tenths = (millis % 1000) / 100
    return if (minutes > 0) {
        "%d:%02d.%d".format(minutes, seconds, tenths)
    } else {
        "%d.%ds".format(seconds, tenths)
    }
}
