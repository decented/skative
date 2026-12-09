@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.line

import android.app.Application
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.rememberPlayerFailed
import dev.forgesworn.skative.ui.common.sendFile
import dev.forgesworn.skative.ui.common.userMessage
import dev.forgesworn.skative.ui.train.formatMs
import java.io.File

/**
 * One line: the whole take playing, each trick beneath it, and where each trick
 * got to (decisions-v0.2 §25o, §35 session 12). A tap on a trick opens its clip.
 */
@Composable
fun LineScreen(lineId: String, onBack: () -> Unit, onOpenClaim: (String) -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val context = LocalContext.current
    val viewModel: LineViewModel = viewModel(
        key = "line-$lineId",
        factory = LineViewModel.factory(application, lineId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }
    var confirmingDelete by remember { mutableStateOf(false) }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbars.showSnackbar(text)
            viewModel.dismissMessage()
        }
    }
    LaunchedEffect(state.missing, state.deleted) {
        if (state.missing || state.deleted) onBack()
    }
    // A delete that left some clips behind says so, then goes back.
    LaunchedEffect(state.deleteReport) {
        val report = state.deleteReport ?: return@LaunchedEffect
        snackbars.showSnackbar(report, duration = SnackbarDuration.Short)
        onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.line_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    IconButton(onClick = { confirmingDelete = true }, enabled = !state.busy) {
                        Icon(Icons.Filled.Delete, contentDescription = stringResource(R.string.line_delete))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        if (state.loading) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TakePlayer(state)

            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    listOfNotNull(state.spotName, state.date).joinToString(" · ")
                        .ifBlank { stringResource(R.string.line_title) },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.line_summary_tricks, state.trickCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.progress?.let { progress ->
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text(
                        stringResource(R.string.line_saving_step, progress.stepIndex + 1, progress.stepCount),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    LinearProgressIndicator(
                        progress = { progress.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            state.segments.forEachIndexed { index, ui ->
                TrickRow(index = index, ui = ui, onOpenClaim = onOpenClaim)
            }

            if (state.outstanding > 0) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.line_finish_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = viewModel::finishSaving,
                        enabled = !state.busy && !state.deleting,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.line_finish_saving, state.outstanding)) }
                }
            }

            // The whole take goes out through the share sheet and nowhere
            // else: nothing is published, and each trick stays its own clip.
            if (state.takeSpan != null) {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(
                        onClick = {
                            viewModel.shareTake { file ->
                                if (!sendFile(context, file, "video/mp4")) viewModel.shareFailed()
                            }
                        },
                        enabled = !state.sharing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (state.sharing) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.line_sharing))
                        } else {
                            Icon(Icons.Filled.Share, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.line_share_take))
                        }
                    }
                    Text(
                        stringResource(R.string.line_share_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(32.dp))
        }
    }

    if (confirmingDelete) {
        AlertDialog(
            onDismissRequest = { confirmingDelete = false },
            title = { Text(stringResource(R.string.line_delete_title)) },
            text = {
                Column {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.line_delete_keep)) },
                        supportingContent = { Text(stringResource(R.string.line_delete_keep_summary)) },
                        modifier = Modifier.clickable {
                            confirmingDelete = false
                            viewModel.deleteLineOnly()
                        },
                    )
                    if (state.inBagCount > 0) {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.line_delete_all, state.inBagCount)) },
                            supportingContent = { Text(stringResource(R.string.line_delete_all_summary)) },
                            modifier = Modifier.clickable {
                                confirmingDelete = false
                                viewModel.deleteLineAndClips()
                            },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { confirmingDelete = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/**
 * The whole take, from the first trick's start to the last one's end.
 *
 * Played off the source video: a line keeps no overview clip of its own (the
 * tricks' clips already hold the footage that matters, and a second copy of
 * nearly all of it would be the doubling §25m objects to). If this phone can no
 * longer reach the source, the player says so and the tricks beneath still play.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun TakePlayer(state: LineUiState) {
    val context = LocalContext.current
    val uri = state.sourceUri?.let(Uri::parse)
    val span = state.takeSpan
    val frame = Modifier.fillMaxWidth().height(240.dp)
    if (uri == null || span == null) {
        PlayerFailure(message = stringResource(R.string.line_no_video), modifier = frame)
        return
    }

    val player = remember(uri, span) { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)
    LaunchedEffect(player) {
        player.setMediaItem(
            MediaItem.Builder()
                .setUri(uri)
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(span.startMs)
                        .setEndPositionMs(span.endMs)
                        .build(),
                )
                .build(),
        )
        player.prepare()
    }

    if (rememberPlayerFailed(player)) {
        PlayerFailure(message = stringResource(R.string.player_failed_source), modifier = frame)
    } else {
        AndroidView(
            factory = { viewContext ->
                PlayerView(viewContext).apply {
                    useController = true
                    setKeepContentOnPlayerReset(true)
                    this.player = player
                }
            },
            modifier = frame.background(MaterialTheme.colorScheme.scrim),
        )
    }
}

/** One trick: its sticker, its label and outcome, and whether it is in the bag. A tap opens its clip. */
@Composable
private fun TrickRow(index: Int, ui: LineSegmentUi, onOpenClaim: (String) -> Unit) {
    val claimId = ui.segment.claimId
    Surface(
        shape = RoundedCornerShape(10.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Row(
            Modifier
                .clickable(enabled = claimId != null) { claimId?.let(onOpenClaim) }
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                ui.stickerPath?.let { path ->
                    AsyncImage(
                        model = File(path),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.line_row_title, index + 1, ui.trickName),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    (listOf(ui.contextName) + ui.modifierNames).joinToString(" · ") +
                        " · ${formatMs(ui.segment.durationMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ui.segment.lastError?.let { error ->
                    Text(
                        stringResource(
                            R.string.line_trick_failed,
                            error.userMessage(stringResource(R.string.error_something_wrong)),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (ui.isInBag) OutcomeBadge(ui.outcome)
        }
    }
}
