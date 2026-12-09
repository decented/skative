@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.train

import android.app.Application
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import dev.forgesworn.skative.R
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.ui.common.PauseOnStop
import dev.forgesworn.skative.ui.common.rememberPlayerFailed
import dev.forgesworn.skative.ui.common.PlayerFailure
import dev.forgesworn.skative.ui.common.userMessage
import java.io.File

/**
 * One train: the run played whole, a chapter bar of who did what, and where
 * each rider's clip got to (decisions-v0.2 §15).
 */
@Composable
fun TrainScreen(trainId: String, onBack: () -> Unit, onOpenClaim: (String) -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: TrainViewModel = viewModel(
        key = "train-$trainId",
        factory = TrainViewModel.factory(application, trainId),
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Train") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.openShareSheet(true) }) {
                        Icon(Icons.Filled.Share, contentDescription = "Publish train")
                    }
                    IconButton(onClick = { confirmingDelete = true }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Delete train")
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
            TrainPlayer(state)

            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    listOfNotNull(state.spotName, state.date).joinToString(" · ").ifBlank { "A train" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${state.segments.size} segments · ${state.riderCount} riders",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TierLine(state.visibility)
            }

            state.progress?.let { progress ->
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Text(
                        "Step ${progress.stepIndex + 1} of ${progress.stepCount}",
                        style = MaterialTheme.typography.labelSmall,
                    )
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { progress.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            state.segments.forEachIndexed { index, ui ->
                SegmentCard(
                    index = index,
                    ui = ui,
                    onOpenClaim = onOpenClaim,
                    onRetry = { viewModel.retry(ui.segment.id) },
                    onResend = { viewModel.resendOffer(ui.segment.id) },
                )
            }

            Spacer(Modifier.height(32.dp))
        }
    }

    if (state.showingShareSheet) {
        PublishTrainSheet(
            current = state.visibility,
            acceptedRiders = state.segments.count { it.segment.state == TrainSegmentState.ACCEPTED },
            waitingRiders = state.segments.count { it.segment.state == TrainSegmentState.OFFERED },
            onPick = viewModel::publish,
            onDismiss = { viewModel.openShareSheet(false) },
            publicAllowed = state.publicAllowed,
        )
    }

    if (confirmingDelete) {
        AlertDialog(
            onDismissRequest = { confirmingDelete = false },
            title = { Text("Delete this train?") },
            text = {
                Text(
                    "The clips your own segments became stay in your bag. This only forgets " +
                        "the run and who was in it. Your friends’ Skative drops it the next time it syncs. Anyone who saved a copy keeps it.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingDelete = false
                        viewModel.delete()
                    },
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmingDelete = false }) { Text("Cancel") } },
        )
    }
}

/**
 * The whole run, and the chapter bar under it.
 *
 * The train clip is preferred over the source video: a photo-picker grant
 * stops resolving once the picker session ends, so the source is only a
 * fallback for a train whose overview clip was never cut.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun TrainPlayer(state: TrainUiState) {
    val context = LocalContext.current
    val path = state.videoPath?.takeIf { File(it).exists() }
    val uri = path?.let { Uri.fromFile(File(it)) } ?: state.sourceUri?.let(Uri::parse)
    if (uri == null) {
        Box(
            Modifier.fillMaxWidth().height(200.dp).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text("The video for this train is no longer on this phone.", style = MaterialTheme.typography.bodySmall)
        }
        return
    }

    val player = remember(uri) { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) { onDispose { player.release() } }
    PauseOnStop(player)
    LaunchedEffect(uri) {
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
    }

    // A trimmed train clip starts at the first mark, so a segment's offset
    // inside it is measured from there; the source-video fallback is absolute.
    val origin = if (path != null) state.detail?.startMs ?: 0 else 0
    val span = maxOf(state.durationMs, 1L)

    Column {
        val frame = Modifier.fillMaxWidth().height(240.dp)
        if (rememberPlayerFailed(player)) {
            // A train falls back to the photo-picker source when its overview
            // clip was never cut, and that grant stops resolving once the
            // picker session ends -- which is a restart, not a bug in the file.
            PlayerFailure(
                message = stringResource(
                    if (path == null) R.string.player_failed_source else R.string.player_failed_clip,
                ),
                modifier = frame,
            )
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
        BoxWithConstraints(Modifier.fillMaxWidth().height(26.dp).padding(horizontal = 16.dp)) {
            val full = maxWidth
            Box(
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(4.dp)),
            )
            state.segments.forEachIndexed { index, ui ->
                val left = full * ((ui.segment.startMs - origin).toFloat() / span).coerceIn(0f, 1f)
                val width = full * (ui.segment.durationMs.toFloat() / span).coerceIn(0.02f, 1f)
                Box(
                    Modifier
                        .offset(x = left)
                        .width(width)
                        .fillMaxHeight()
                        .background(stateColour(ui, index), RoundedCornerShape(4.dp))
                        .clickable { player.seekTo((ui.segment.startMs - origin).coerceAtLeast(0)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        ui.riderName,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SegmentCard(
    index: Int,
    ui: TrainSegmentUi,
    onOpenClaim: (String) -> Unit,
    onRetry: () -> Unit,
    onResend: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (ui.hasFailed) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).background(stateColour(ui, index), RoundedCornerShape(3.dp)))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        "${ui.riderName} · ${ui.trickName}",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        (listOf(ui.contextName) + ui.modifierNames).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // The same badge the Bag, both feeds and the player wear
                // (§20a), rather than the outcome appended to the modifier
                // line as a word. It is the filmer's own tagging, and it is
                // now what the offer carries and what the rider's claim
                // becomes on accept -- so the train has to show it as plainly
                // as every other screen does.
                OutcomeBadge(ui.segment.outcome, Modifier.padding(end = 8.dp))
                if (ui.isVouched) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "Vouched",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Text(
                stateLine(ui),
                style = MaterialTheme.typography.labelMedium,
                color = if (ui.hasFailed) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(top = 6.dp),
            )
            ui.error?.let {
                Text(
                    it.userMessage(stringResource(R.string.error_generic)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                ui.segment.claimId?.let { claimId ->
                    OutlinedButton(onClick = { onOpenClaim(claimId) }) { Text("Open clip") }
                }
                if (ui.hasFailed) {
                    Button(onClick = onRetry) { Text("Try again") }
                }
                if (!ui.isMine && ui.segment.state == TrainSegmentState.OFFERED && !ui.hasFailed) {
                    TextButton(onClick = onResend) { Text("Resend offer") }
                }
            }
        }
    }
}

@Composable
private fun stateLine(ui: TrainSegmentUi): String = when {
    ui.hasFailed -> "That segment did not save."
    ui.isWorking -> "Sending the offer…"
    ui.isMine && ui.segment.claimId != null -> "In your bag"
    ui.isMine -> "Yours"
    else -> when (ui.segment.state) {
        // §15's automatic vouch only covers the trick the filmer filmed. A
        // rider who re-tagged before accepting gets no auto-vouch, and the row
        // says why rather than looking like an ordinary acceptance.
        TrainSegmentState.ACCEPTED -> if (ui.segment.acceptedWithChanges) {
            "${ui.riderName} took it and re-tagged it — vouch by hand if you saw that"
        } else {
            "${ui.riderName} took it — you vouched, as the filmer"
        }
        TrainSegmentState.OFFERED -> "Offered to ${ui.riderName} — waiting"
        TrainSegmentState.DECLINED -> "Declined"
        TrainSegmentState.EXPIRED -> "The offer lapsed"
        TrainSegmentState.OWN -> "Yours"
    }
}

@Composable
private fun TierLine(visibility: Visibility) {
    val (icon, text) = when (visibility) {
        Visibility.PRIVATE -> Icons.Filled.Lock to "On this phone only"
        Visibility.FRIENDS -> Icons.Filled.People to "Shared with your friends, encrypted"
        Visibility.PUBLIC -> Icons.Filled.Public to "Published for anyone to watch"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

/** The tier picker, saying plainly who gets named on a Public train. */
@Composable
private fun PublishTrainSheet(
    current: Visibility,
    acceptedRiders: Int,
    waitingRiders: Int,
    onPick: (Visibility) -> Unit,
    onDismiss: () -> Unit,
    /** §4: false for a managed identity whose guardian has not opened Public. */
    publicAllowed: Boolean = true,
) {
    var confirmingPublic by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Publish this train") },
        text = {
            Column {
                ListItem(
                    headlineContent = { Text("Private") },
                    supportingContent = { Text("Kept on this phone. Anyone who saved a shared copy keeps it.") },
                    modifier = Modifier.clickable { onPick(Visibility.PRIVATE) },
                )
                ListItem(
                    headlineContent = { Text("Friends") },
                    supportingContent = { Text("Encrypted, and sent to each friend on their own.") },
                    modifier = Modifier.clickable { onPick(Visibility.FRIENDS) },
                )
                ListItem(
                    headlineContent = {
                        Text(
                            "Public",
                            color = MaterialTheme.colorScheme.onSurface
                                .copy(alpha = if (publicAllowed) 1f else 0.5f),
                        )
                    },
                    supportingContent = {
                        // §4: a train is several people's riding, and a managed
                        // identity publishing one in the clear is the last
                        // thing the rule is meant to allow.
                        Text(
                            when {
                                !publicAllowed ->
                                    "Public is off for a managed identity until your guardian turns it " +
                                        "on in Signet."
                                waitingRiders > 0 ->
                                    "Anyone can watch it. Only the $acceptedRiders rider(s) who accepted are " +
                                        "named — $waitingRiders has not answered yet."
                                else ->
                                    "Anyone can watch it. Only the $acceptedRiders rider(s) who accepted are named."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                .copy(alpha = if (publicAllowed) 1f else 0.5f),
                        )
                    },
                    modifier = Modifier.clickable(enabled = publicAllowed) { confirmingPublic = true },
                )
                if (current != Visibility.PRIVATE) {
                    Text(
                        "Already shared at ${current.name.lowercase()}.",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )

    // Public is the one that cannot be taken back, so it asks twice -- the same
    // second tap the clip share sheet grew after two mis-taps in testing.
    if (confirmingPublic) {
        AlertDialog(
            onDismissRequest = { confirmingPublic = false },
            title = { Text("Publish publicly?") },
            text = { Text("The whole run becomes world-readable, and the relays may keep it.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingPublic = false
                        onPick(Visibility.PUBLIC)
                    },
                ) { Text("Publish") }
            },
            dismissButton = { TextButton(onClick = { confirmingPublic = false }) { Text("Cancel") } },
        )
    }
}

/**
 * The colour of a segment: its state where it has one worth showing, and its
 * position otherwise.
 *
 * Failure and acceptance are the two things the filmer is looking for on this
 * screen, so they get colours of their own; everything else falls back to the
 * per-position palette the tagging screen uses, so the bar reads the same in
 * both places.
 */
@Composable
private fun stateColour(ui: TrainSegmentUi, index: Int): Color = when {
    ui.hasFailed -> MaterialTheme.colorScheme.error
    ui.segment.state == TrainSegmentState.ACCEPTED -> MaterialTheme.colorScheme.primary
    ui.segment.state == TrainSegmentState.DECLINED ||
        ui.segment.state == TrainSegmentState.EXPIRED -> MaterialTheme.colorScheme.outline
    else -> riderColour(index)
}
