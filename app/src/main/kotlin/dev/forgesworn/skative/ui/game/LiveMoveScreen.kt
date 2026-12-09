@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.game

import android.Manifest
import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.ui.common.labelRes
import dev.forgesworn.skative.ui.roll.CameraPreview
import dev.forgesworn.skative.ui.roll.displayRotation
import dev.forgesworn.skative.ui.roll.elapsed
import dev.forgesworn.skative.ui.roll.granted

/**
 * §19's live move: one take, sent the moment it stops.
 *
 * The screen has exactly two states and no way back between them. While the
 * camera is up there is the trick the turn owes, a timer, and one button:
 * Record, then Stop. After Stop there is the take, three outcomes, and Send.
 * No window presets, no Keep-and-continue, no trim, no sticker scrub and no
 * retake -- every one of those is a way to make the clip say something other
 * than what happened, which is the one thing this mode exists to prevent.
 *
 * Leaving does not delete anything. The take is already in the gallery and in
 * the bag as an untagged roll, because footage is never deleted; it simply is
 * not sent, and the game is where the rider left it.
 */
@Composable
fun LiveMoveScreen(gameId: String, onDone: () -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: LiveMoveViewModel = viewModel(
        key = "live-$gameId",
        factory = LiveMoveViewModel.factory(application, gameId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    var cameraGranted by remember { mutableStateOf(context.granted(Manifest.permission.CAMERA)) }
    var audioGranted by remember { mutableStateOf(context.granted(Manifest.permission.RECORD_AUDIO)) }
    var confirmLeave by remember { mutableStateOf(false) }

    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        cameraGranted = result[Manifest.permission.CAMERA] ?: cameraGranted
        audioGranted = result[Manifest.permission.RECORD_AUDIO] ?: audioGranted
    }

    LaunchedEffect(Unit) {
        if (!cameraGranted || !audioGranted) {
            permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    LaunchedEffect(state.sent, state.missing) { if (state.sent || state.missing) onDone() }

    // The rider is not touching the phone while they film, so the screen must
    // not sleep -- §16's rule, and a live move is shorter but no different.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val configuration = LocalConfiguration.current
    LaunchedEffect(configuration) { viewModel.onRotationChanged(context.displayRotation()) }

    val snackbars = remember { SnackbarHostState() }
    state.error?.let { message ->
        LaunchedEffect(message) {
            snackbars.showSnackbar(message)
            viewModel.dismissError()
        }
    }

    // A take that has not been sent is the one thing worth asking about: the
    // file is safe either way, but "you filmed that and it went nowhere" is
    // worth one tap of confirmation.
    val leaving = { if (state.take != null && !state.sent) confirmLeave = true else onDone() }
    BackHandler(enabled = true) { leaving() }

    Scaffold(snackbarHost = { SnackbarHost(snackbars) }) { padding ->
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (cameraGranted && state.take == null) {
                CameraPreview(
                    quality = state.quality,
                    withAudio = audioGranted,
                    onSurfaceReady = viewModel::onSurfaceReady,
                    onSurfaceLost = viewModel::onSurfaceLost,
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = leaving) {
                        Icon(
                            Icons.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = Color.White,
                        )
                    }
                    if (state.recording) {
                        Icon(
                            Icons.Filled.Circle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            elapsed(state.elapsedMs),
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                // The trick the turn owes, named on the screen the rider is
                // aiming with -- §19's "opens with the trick set for the turn".
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            text = if (state.role == MoveRole.MATCH) {
                                stringResource(R.string.live_move_match, state.setLabel.orEmpty())
                            } else if (state.pickedLabel != null) {
                                stringResource(R.string.game_pick_the_trick, state.pickedLabel.orEmpty())
                            } else {
                                stringResource(R.string.live_move_set)
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            stringResource(R.string.live_move_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (!cameraGranted) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                    ) {
                        Text(
                            stringResource(R.string.live_move_camera_needed),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }

            if (state.take == null) {
                RecordButton(
                    recording = state.recording,
                    enabled = cameraGranted && state.previewing,
                    onRecord = viewModel::record,
                    onStop = viewModel::stop,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            } else {
                OutcomeStep(
                    state = state,
                    onOutcome = viewModel::chooseOutcome,
                    onTrickQuery = viewModel::onTrickQueryChanged,
                    onTrick = viewModel::chooseTrick,
                    onSend = viewModel::send,
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
            Spacer(Modifier.padding(padding))
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.live_move_leaving_title)) },
            text = { Text(stringResource(R.string.live_move_leaving_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmLeave = false
                        onDone()
                    },
                ) { Text(stringResource(R.string.live_move_leave)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmLeave = false }) {
                    Text(stringResource(R.string.live_move_keep_going))
                }
            },
        )
    }
}

/** One button, and it says which of the two things it is. */
@Composable
private fun RecordButton(
    recording: Boolean,
    enabled: Boolean,
    onRecord: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Button(
            onClick = { if (recording) onStop() else onRecord() },
            enabled = enabled,
            colors = if (recording) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier.fillMaxWidth().height(64.dp),
        ) {
            Text(
                stringResource(if (recording) R.string.live_move_stop else R.string.live_move_record),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * The one screen after Stop: how it went, and -- for a set only -- what it
 * was.
 *
 * A match's trick is not a choice: it is the trick that was set, and offering
 * a picker would be offering the rider a way to file a move their opponent's
 * device will ignore.
 */
@Composable
private fun OutcomeStep(
    state: LiveMoveUiState,
    onOutcome: (Outcome) -> Unit,
    onTrickQuery: (String) -> Unit,
    onTrick: (String) -> Unit,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(R.string.live_move_outcome),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Outcome.entries.forEach { outcome ->
                    FilterChip(
                        selected = state.outcome == outcome,
                        onClick = { onOutcome(outcome) },
                        label = { Text(stringResource(outcome.labelRes())) },
                    )
                }
            }

            if (!state.trickFixed) {
                OutlinedTextField(
                    value = state.trickQuery,
                    onValueChange = onTrickQuery,
                    label = { Text(stringResource(R.string.live_move_set)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(Modifier.fillMaxWidth().height(160.dp)) {
                    items(state.trickResults, key = { it.id }) { trick ->
                        ListItem(
                            headlineContent = { Text(trick.name) },
                            trailingContent = {
                                if (state.trickId == trick.id) Text("✓")
                            },
                            modifier = Modifier.clickable { onTrick(trick.id) },
                        )
                    }
                }
            }

            Button(
                onClick = onSend,
                enabled = state.canSend,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Text(
                    stringResource(
                        if (state.sending) R.string.live_move_sending else R.string.live_move_send,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}
