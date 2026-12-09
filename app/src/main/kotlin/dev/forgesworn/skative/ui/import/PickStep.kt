package dev.forgesworn.skative.ui.import

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.media.VideoPoster
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.rememberPlayerFailed

/**
 * Step one of add-clip: choosing which video, and being sure of it.
 *
 * The step used to be a button. A rider with four attempts at the same trick in
 * their camera roll cannot tell them apart from the system picker's thumbnails,
 * and the old flow only told them they had the wrong one after it had hashed
 * the whole file, read its metadata and drawn a filmstrip -- by which point
 * the only way back was out of the screen and in through the picker again.
 *
 * So the picker now returns a shortlist and this step plays it: the selected
 * candidate loops at the top, the others sit under it as frames the rider can
 * tap between, and nothing is imported until "Use this one" (decisions-v0.2
 * §7 -- the sha256 and the source row *are* the import).
 */
@Composable
internal fun PickStep(
    state: AddClipUiState,
    onCandidateSelected: (String) -> Unit,
    onUseCandidate: () -> Unit,
    onRollPicked: (RollShelfItem) -> Unit,
    onRemoveRoll: (RollShelfItem) -> Unit,
    onPick: () -> Unit,
    onOpenToSort: () -> Unit = {},
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        if (state.busy) {
            CircularProgressIndicator(Modifier.padding(16.dp))
            Text(stringResource(R.string.reading_video), style = MaterialTheme.typography.bodySmall)
            return@Column
        }

        if (state.candidates.isNotEmpty()) {
            CandidateShortlist(
                candidates = state.candidates,
                selected = state.selectedCandidate,
                frames = state.candidateFrames,
                onCandidateSelected = onCandidateSelected,
                onUseCandidate = onUseCandidate,
                onPick = onPick,
            )
            Spacer(Modifier.height(12.dp))
        }

        // §16: what the roll camera kept. It is the footage the rider filmed
        // *for this*, and it is minutes old, not months. It stays where it was,
        // below whatever the picker has put on the shortlist.
        if (state.rolls.isNotEmpty()) {
            RollShelf(
                rolls = state.rolls,
                onRollPicked = onRollPicked,
                onRemoveRoll = onRemoveRoll,
                toSortCount = state.toSortCount,
                onOpenToSort = onOpenToSort,
            )
            Spacer(Modifier.height(12.dp))
        }

        if (state.candidates.isEmpty()) {
            Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.VideoLibrary, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(if (state.sourceUri != null) R.string.pick_another_video else R.string.pick_video),
                )
            }
        }
    }
}

/** The shortlist: one playing, the rest waiting, and the two ways out. */
@Composable
private fun CandidateShortlist(
    candidates: List<String>,
    selected: String?,
    frames: Map<String, VideoPoster>,
    onCandidateSelected: (String) -> Unit,
    onUseCandidate: () -> Unit,
    onPick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        selected?.let { CandidatePlayer(candidate = it, poster = frames[it]) }

        Text(
            stringResource(R.string.candidate_hint),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp),
        )

        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(candidates, key = { it }) { candidate ->
                CandidateThumbnail(
                    poster = frames[candidate],
                    isSelected = candidate == selected,
                    onClick = { onCandidateSelected(candidate) },
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onUseCandidate,
            enabled = selected != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.candidate_use_this))
        }
        OutlinedButton(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.VideoLibrary, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.candidate_choose_different))
        }
    }
}

/**
 * The candidate under consideration, looping straight off its content URI.
 *
 * One player for the whole step, not one per candidate: switching is a
 * `setMediaItem` on a pipeline that is already up, which is the difference
 * between comparing two tries and waiting for each of them to start. Sound is
 * off -- the rider is looking for which attempt landed, and a camera roll of
 * near-identical tries is not something anyone wants to hear four times.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun CandidatePlayer(candidate: String, poster: VideoPoster?) {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)

    var paused by remember { mutableStateOf(false) }

    LaunchedEffect(candidate) {
        player.setMediaItem(MediaItem.fromUri(candidate))
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.volume = 0f
        player.prepare()
        paused = false
        player.playWhenReady = true
    }

    // The field report this fixes was a portrait video shown as a sliver of
    // itself in a box the shape of a landscape one. The cap is a fraction of
    // the screen rather than the trim step's fixed 220dp so a portrait
    // candidate is actually tall enough to judge a trick by -- the whole
    // point of this step existing.
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * CANDIDATE_PLAYER_HEIGHT_FRACTION
    if (rememberPlayerFailed(player)) {
        // A candidate the phone cannot decode, or one whose picker grant went
        // with the picker session. Said on the video rather than left as a
        // black rectangle, which would read as "this try was a blank".
        PlayerFailure(
            stringResource(R.string.player_failed_candidate),
            Modifier.fillMaxWidth().height(maxHeight),
        )
    } else {
        val rotatedSize = poster?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width to it.height }
        MeasuredVideoBox(
            rotatedSize = rotatedSize,
            maxHeight = maxHeight,
            // shrinkToFit = true: the box itself is meant to be the video's
            // shape -- tall for portrait, short for landscape -- which is the
            // whole point of this step existing (see MeasuredVideoBox's doc
            // comment for the trim step's opposite need).
            shrinkToFit = true,
            modifier = Modifier.pointerInput(Unit) {
                detectTapGestures {
                    paused = !paused
                    player.playWhenReady = !paused
                }
            },
        ) { width, height ->
            AndroidView(
                factory = { viewContext ->
                    PlayerView(viewContext).apply {
                        useController = false
                        setKeepContentOnPlayerReset(true)
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        this.player = player
                    }
                },
                modifier = Modifier.fitVideoBox(width, height),
            )
            if (paused) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.candidate_resume),
                    tint = MaterialTheme.colorScheme.inverseOnSurface,
                    modifier = Modifier.size(48.dp),
                )
            }
        }
    }
}

/**
 * One candidate in the strip: a frame from a second in, and how long it runs.
 *
 * A second in rather than the first frame because the first frame of a clip
 * filmed from a pocket is a pocket; a second in, the rider is on the board.
 */
@Composable
private fun CandidateThumbnail(
    poster: VideoPoster?,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    Column(modifier = Modifier.width(96.dp).clickable(onClick = onClick)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .border(
                    width = if (isSelected) 2.dp else 0.dp,
                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape = RoundedCornerShape(8.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            val frame = poster?.frame
            if (frame != null) {
                Image(
                    bitmap = frame.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                CircularProgressIndicator(Modifier.size(20.dp))
            }
        }
        Text(
            poster?.durationMs?.let(::formatDuration).orEmpty(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

/** The rolls the camera kept, newest first (decisions-v0.2 §16). */
@Composable
internal fun RollShelf(
    rolls: List<RollShelfItem>,
    onRollPicked: (RollShelfItem) -> Unit,
    onRemoveRoll: (RollShelfItem) -> Unit = {},
    toSortCount: Int = 0,
    onOpenToSort: () -> Unit = {},
) {
    // §35 session 3 (review): confirmed before it goes, same as everywhere
    // else in the app a delete is one tap from an accident.
    var confirmRemove by remember { mutableStateOf<RollShelfItem?>(null) }

    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.your_rolls),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            // §38b: "the rolls shelf later opens To sort".
            if (toSortCount > 0) {
                TextButton(onClick = onOpenToSort) { Text(stringResource(R.string.to_sort_count, toSortCount)) }
            }
        }
        Text(stringResource(R.string.your_rolls_hint), style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(rolls, key = { it.source.id }) { roll ->
                Column(
                    modifier = Modifier
                        .width(112.dp)
                        .clickable { onRollPicked(roll) },
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center,
                    ) {
                        val thumbnail = roll.thumbnail
                        if (thumbnail != null) {
                            AsyncImage(
                                model = thumbnail,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(Icons.Filled.PhotoCamera, contentDescription = null)
                        }
                        if (roll.clipCount > 0) {
                            // A marker, not a count: this is also the reason
                            // "Remove" is not offered on this tile (§35
                            // session 3, review) -- a source with clips cut
                            // from it is never one this app deletes, the
                            // same rule the dead-roll sweep already keeps.
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(bottomEnd = 8.dp, topStart = 8.dp),
                                modifier = Modifier.align(Alignment.TopStart),
                            ) {
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = stringResource(R.string.roll_clips_cut),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(3.dp).size(14.dp),
                                )
                            }
                        } else {
                            IconButton(
                                onClick = { confirmRemove = roll },
                                modifier = Modifier.align(Alignment.TopEnd),
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f),
                                    shape = RoundedCornerShape(50),
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = stringResource(R.string.roll_remove),
                                        modifier = Modifier.padding(2.dp).size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                    Text(
                        formatDuration(roll.durationMs),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    confirmRemove?.let { roll ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text(stringResource(R.string.roll_remove_title)) },
            text = { Text(stringResource(R.string.roll_remove_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemove = null
                        onRemoveRoll(roll)
                    },
                ) { Text(stringResource(R.string.roll_remove)) }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/**
 * The candidate preview's cap, as a fraction of the screen: tall enough that
 * a portrait video reads as the whole trick and not a strip of it, short
 * enough that the thumbnails and the two buttons below it stay reachable
 * without scrolling on an ordinary phone.
 */
private const val CANDIDATE_PLAYER_HEIGHT_FRACTION = 0.6f
