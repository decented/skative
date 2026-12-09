package dev.forgesworn.skative.ui.part

import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.rememberPlayerFailed
import dev.forgesworn.skative.ui.import.TrimTrack
import dev.forgesworn.skative.ui.import.TrimWindow
import dev.forgesworn.skative.ui.import.formatDuration
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs

/**
 * Trimming one clip of a part (§37a.1): one ExoPlayer preview looping the cut, and the trim
 * bar built from the same pure pieces as the add-clip flow ([TrimTrack], [TrimWindow], and
 * the half-second floor the view model applies through `TrimSelection`).
 *
 * The cut is hoisted: [row] is the current cut and [onTrimChanged] reports a handle the rider
 * moved, in the claim's own time (0 to its length). The player plays the file, so it seeks to
 * [PartRow.toClip]'s `fileRangeMs` -- the same range the export cuts.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun PartTrimSheet(
    row: PartRow,
    onTrimChanged: (inMs: Long, outMs: Long) -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val filePath = row.candidate.filePath
    val player = remember(filePath) { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)

    val current by rememberUpdatedState(row)
    val offset = row.candidate.rangeStartInFileMs
    val durationMs = row.candidate.durationMs.coerceAtLeast(1L)
    // The bar spans the whole claim: a part's clips are already cut, so there is little to zoom.
    val window = TrimWindow.full(durationMs)

    LaunchedEffect(player, filePath) {
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(filePath))))
        player.prepare()
        player.seekTo(current.toClip().fileRangeMs.first)
        player.playWhenReady = true
    }

    var scrubbing by remember(filePath) { mutableStateOf(false) }
    var positionMs by remember(filePath) { mutableLongStateOf(row.inMs) }

    // One poll drives the playhead and loops the cut.
    LaunchedEffect(player, filePath) {
        while (true) {
            if (!scrubbing) {
                val (start, end) = current.toClip().fileRangeMs
                val now = player.currentPosition
                if (now >= end || now + LOOP_SLACK_MS < start) {
                    player.seekTo(start)
                    positionMs = start - offset
                } else {
                    positionMs = (now - offset).coerceIn(0L, durationMs)
                }
            }
            delay(PLAYHEAD_POLL_MS)
        }
    }

    fun scrubTo(claimMs: Long) {
        if (!scrubbing) {
            scrubbing = true
            player.playWhenReady = false
            player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
        }
        positionMs = claimMs
        player.seekTo(offset + claimMs)
    }

    fun endScrub() {
        if (!scrubbing) return
        scrubbing = false
        player.setSeekParameters(SeekParameters.EXACT)
        val start = current.toClip().fileRangeMs.first
        player.seekTo(start)
        positionMs = start - offset
        player.playWhenReady = true
    }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            row.candidate.label,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (rememberPlayerFailed(player)) {
            PlayerFailure(stringResource(R.string.player_failed_source), Modifier.fillMaxWidth().height(PREVIEW_HEIGHT))
        } else {
            AndroidView(
                // The trim step's own player layout: a texture view, which behaves inside a sheet
                // that slides, no controller, and the last frame held between seeks.
                factory = { viewContext ->
                    LayoutInflater.from(viewContext).inflate(R.layout.trim_preview_player, null) as PlayerView
                },
                update = { view -> view.player = player },
                modifier = Modifier.fillMaxWidth().height(PREVIEW_HEIGHT),
            )
        }

        val shown = window.shownRange(row.inMs, row.outMs)
        TrimTrack(
            range = shown,
            valueRange = window.startMs.toFloat()..window.endMs.toFloat(),
            playheadFraction = window.fractionOf(positionMs),
            onValueChange = { next ->
                val movedEnd = abs(next.endInclusive - shown.endInclusive) >= abs(next.start - shown.start)
                val cut = current
                if (movedEnd) {
                    onTrimChanged(cut.inMs, next.endInclusive.toLong())
                } else {
                    onTrimChanged(next.start.toLong(), cut.outMs)
                }
                scrubTo((if (movedEnd) next.endInclusive else next.start).toLong())
            },
            onValueChangeFinished = ::endScrub,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatDuration(row.inMs), style = MaterialTheme.typography.labelMedium)
            Text(
                stringResource(R.string.trim_length, formatDuration(row.lengthMs)),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(formatDuration(row.outMs), style = MaterialTheme.typography.labelMedium)
        }
        Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.done))
        }
    }
}

private val PREVIEW_HEIGHT = 240.dp
private const val PLAYHEAD_POLL_MS = 50L
private const val LOOP_SLACK_MS = 100L
