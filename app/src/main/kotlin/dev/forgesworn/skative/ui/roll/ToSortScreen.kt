@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.roll

import android.app.Application
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.import.formatDuration
import java.text.DateFormat
import java.util.Date

/**
 * To sort (decisions-v0.2 §38b): the takes kept with **Keep & roll on**,
 * newest first, each playable. Pick the best and tag it, tag several as the
 * same trick, and discard the rest.
 *
 * [onTag] opens the ordinary tagging flow on one take, with a trick already
 * chosen when this is the second or later take of a "same trick" run.
 */
@Composable
fun ToSortScreen(rollId: String?, onBack: () -> Unit, onTag: (sourceVideoId: String, trickId: String?) -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: ToSortViewModel = viewModel(factory = ToSortViewModel.factory(application, rollId))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbars = remember { SnackbarHostState() }

    // A resume is how the view model learns the rider is back from tagging
    // one take of a run, and whether they tagged it.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentViewModel by rememberUpdatedState(viewModel)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) currentViewModel.onResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val request = state.tagRequest
    LaunchedEffect(request?.at) {
        if (request == null) return@LaunchedEffect
        viewModel.onTagShown()
        onTag(request.sourceVideoId, request.trickId)
    }
    val stoppedMessage = stringResource(R.string.to_sort_run_stopped)
    LaunchedEffect(state.runStopped) {
        if (!state.runStopped) return@LaunchedEffect
        viewModel.onRunStoppedShown()
        snackbars.showSnackbar(stoppedMessage)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.to_sort_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbars) },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val context = LocalContext.current
            if (state.all.isNotEmpty()) {
                Text(
                    stringResource(R.string.to_sort_space, Formatter.formatShortFileSize(context, state.spaceBytes)),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (state.rollId != null && state.elsewhere > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = !state.showAll,
                        onClick = { viewModel.onShowAll(false) },
                        label = { Text(stringResource(R.string.to_sort_this_roll)) },
                    )
                    FilterChip(
                        selected = state.showAll,
                        onClick = { viewModel.onShowAll(true) },
                        label = { Text(stringResource(R.string.to_sort_all, state.all.size)) },
                    )
                }
            }
            state.run?.let { run ->
                Text(
                    stringResource(R.string.to_sort_run_progress, run.index + 1, run.queue.size),
                    style = MaterialTheme.typography.labelLarge,
                )
            }

            val visible = state.visible
            if (!state.loading && visible.isEmpty()) {
                Text(stringResource(R.string.to_sort_empty), style = MaterialTheme.typography.bodyMedium)
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(visible, key = { it.source.id }) { item ->
                    ToSortRow(
                        item = item,
                        selected = item.source.id in state.selected,
                        onToggle = { viewModel.onToggleSelected(item.source.id) },
                        onPlay = { viewModel.onPlay(item) },
                        onTag = { viewModel.onTag(item.source.id) },
                    )
                }
            }

            if (visible.isNotEmpty()) {
                val selectedCount = visible.count { it.source.id in state.selected }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (selectedCount >= 2) {
                        Button(onClick = viewModel::onTagSelectedAsOne, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.to_sort_tag_same, selectedCount))
                        }
                    }
                    // With nothing selected, only this roll's rest; opened on
                    // every roll, only a selection (ToSortList.discardTargets).
                    if (selectedCount > 0 || state.restOfRoll > 0) {
                        OutlinedButton(onClick = viewModel::onDiscard, modifier = Modifier.weight(1f)) {
                            Text(
                                if (selectedCount > 0) {
                                    stringResource(R.string.to_sort_discard_selected, selectedCount)
                                } else {
                                    stringResource(R.string.to_sort_discard_rest, state.restOfRoll)
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    state.confirmDiscard?.let { targets ->
        AlertDialog(
            onDismissRequest = viewModel::onDiscardCancelled,
            title = { Text(stringResource(R.string.to_sort_discard_title, targets.size)) },
            text = { Text(stringResource(R.string.to_sort_discard_body)) },
            confirmButton = {
                TextButton(onClick = viewModel::onDiscardConfirmed) { Text(stringResource(R.string.to_sort_discard)) }
            },
            dismissButton = {
                TextButton(onClick = viewModel::onDiscardCancelled) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    state.playing?.let { item ->
        TakePlayerDialog(item = item, onDismiss = { viewModel.onPlay(null) })
    }
}

@Composable
private fun ToSortRow(
    item: ToSortItem,
    selected: Boolean,
    onToggle: () -> Unit,
    onPlay: () -> Unit,
    onTag: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val takeLabel = stringResource(R.string.to_sort_take_label, formatDuration(item.source.durationMs))
        Checkbox(
            checked = selected,
            onCheckedChange = { onToggle() },
            modifier = Modifier.semantics { contentDescription = takeLabel },
        )
        Box(
            modifier = Modifier
                .width(112.dp)
                .height(72.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .clickable(onClick = onPlay),
            contentAlignment = Alignment.Center,
        ) {
            val thumbnail = item.thumbnail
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
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                shape = RoundedCornerShape(50),
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = stringResource(R.string.to_sort_play),
                    modifier = Modifier.padding(4.dp).size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(formatDuration(item.source.durationMs), style = MaterialTheme.typography.titleSmall)
            item.source.capturedAt?.let { at ->
                Text(
                    DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at)),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        TextButton(onClick = onTag) { Text(stringResource(R.string.to_sort_tag)) }
    }
}

/**
 * One take, looping, to judge whether it is the one (§38b's "each playable").
 * Sound on: unlike the picker's strip of near-identical tries, this is one
 * take at a time and the rider asked to hear it.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun TakePlayerDialog(item: ToSortItem, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)
    LaunchedEffect(item.source.id) {
        val uri = item.source.contentUri ?: return@LaunchedEffect
        player.setMediaItem(MediaItem.fromUri(uri))
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.prepare()
        player.playWhenReady = true
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.End) {
                val ratio = if (item.source.width > 0 && item.source.height > 0) {
                    item.source.width.toFloat() / item.source.height
                } else {
                    16f / 9f
                }
                AndroidView(
                    factory = { viewContext ->
                        PlayerView(viewContext).apply {
                            useController = false
                            setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                            this.player = player
                        }
                    },
                    modifier = Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(0.4f, 2.5f)),
                )
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
            }
        }
    }
}
