@file:OptIn(ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.roll

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Size
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.RollPreferences
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollRecorder
import dev.forgesworn.skative.ui.common.toastNoAppCanOpen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The rolling camera (decisions-v0.2 §16). Nothing is saved until Keep, and
 * the screen says so: a preview, a window picker, and since §38 two big
 * buttons -- **Keep & tag**, straight into trim, and **Keep & roll on**,
 * which keeps the take for To sort and leaves the camera rolling.
 */
@Composable
fun RollScreen(onBack: () -> Unit, onTagNow: (String) -> Unit, onToSort: (rollId: String?) -> Unit = {}) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: RollViewModel = viewModel(factory = RollViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val container = remember { SkativeContainer.get(application) }
    val coroutineScope = rememberCoroutineScope()

    var cameraGranted by remember { mutableStateOf(context.granted(Manifest.permission.CAMERA)) }
    var audioGranted by remember { mutableStateOf(context.granted(Manifest.permission.RECORD_AUDIO)) }
    // Persisted (RollPreferences.cameraAsked/micAsked), not just this
    // screen's life: a rider who has already had a dialog and refused it
    // must not see it attempted again on the next visit (bug sweep
    // 2026-09-15, review round 6). Tracked per permission, not as one
    // combined flag (review round 6 follow-up): the two are not always
    // asked together -- a rider who granted the camera on install and only
    // ever saw the mic dialog must still be asked for the camera if it is
    // later revoked in Settings, which one shared flag would have silently
    // skipped. `cameraAsked` also drives the bottom button/banner below,
    // since that section is entirely about the camera. Both start false and
    // are corrected by the LaunchedEffect before anything decides whether to
    // ask again.
    var cameraAsked by remember { mutableStateOf(false) }
    var micAsked by remember { mutableStateOf(false) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        cameraGranted = result[Manifest.permission.CAMERA] ?: cameraGranted
        audioGranted = result[Manifest.permission.RECORD_AUDIO] ?: audioGranted
        // Only the permissions this particular dialog actually asked for are
        // marked asked: a combined ask that included the camera must not
        // also mark the mic asked if the mic was not in the request (and
        // vice versa), or a permission that was never shown a dialog reads
        // as though it had been.
        if (Manifest.permission.CAMERA in result) {
            cameraAsked = true
            coroutineScope.launch { container.rollPreferences.setCameraAsked() }
        }
        if (Manifest.permission.RECORD_AUDIO in result) {
            micAsked = true
            coroutineScope.launch { container.rollPreferences.setMicAsked() }
        }
    }

    LaunchedEffect(Unit) {
        val cameraAlreadyAsked = container.rollPreferences.cameraAsked()
        val micAlreadyAsked = container.rollPreferences.micAsked()
        cameraAsked = cameraAlreadyAsked
        micAsked = micAlreadyAsked
        RollPermissions.toAsk(
            cameraGranted = cameraGranted,
            audioGranted = audioGranted,
            cameraAsked = cameraAlreadyAsked,
            micAsked = micAlreadyAsked,
        )
            .takeIf { it.isNotEmpty() }
            ?.let { permissions.launch(it.toTypedArray()) }
    }

    // §16: the screen stays on. A rider filming a trick is not touching the
    // phone, and a screen that sleeps takes the roll with it.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    // §16: rolling stops when the app leaves the foreground -- and picks up
    // again when it comes back, unless the rider was the one who stopped it.
    //
    // The surface is usually destroyed and recreated across that trip, which
    // would start it anyway, but not always: an ON_STOP with the surface
    // intact used to leave a live preview that was buffering nothing, and the
    // rider had no way to tell.
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentViewModel by rememberUpdatedState(viewModel)
    val currentContext by rememberUpdatedState(context)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> currentViewModel.stopRolling(byRider = false)
                Lifecycle.Event.ON_START -> {
                    // Read again, every time. The trip a rider makes to
                    // Settings to turn the camera on only *stops* this
                    // activity, so the composition -- and two booleans read
                    // once when it entered -- survives it. Without this the
                    // rider comes back to a black screen with a Grant button
                    // that does nothing, and granting the mic buys a silent
                    // roll for the rest of the screen's life.
                    cameraGranted = currentContext.granted(Manifest.permission.CAMERA)
                    audioGranted = currentContext.granted(Manifest.permission.RECORD_AUDIO)
                    currentViewModel.resumeRolling(audioGranted)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // §16's orientation hint. The activity declares `configChanges`, so the
    // rider who opens this in portrait and turns the phone sideways to film
    // gets no recreation and nothing else would ever notice; `LocalConfiguration`
    // is the one thing that still recomposes.
    val configuration = LocalConfiguration.current
    LaunchedEffect(configuration) {
        viewModel.onRotationChanged(context.displayRotation())
    }
    // ...and a display listener as well, because a half turn -- landscape one
    // way to landscape the other -- changes no configuration at all, and is
    // still a file that would play upside down (§43).
    DisposableEffect(context) {
        val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) viewModel.onRotationChanged(context.displayRotation())
            }
        }
        displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    // §43: landscape covers as little of the picture as possible, so Keep &
    // tag / Keep & roll on / Stop share one row and the window chips ride up
    // into the timer's row rather than each claiming a row of their own.
    // `configuration` is already read above for the rotation hint; this is
    // the same recomposition, not a second one.
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val snackbars = remember { SnackbarHostState() }
    val kept = state.kept
    LaunchedEffect(kept?.at) {
        if (kept == null) return@LaunchedEffect
        // §25m: Keep *is* "tag now". The take is in the app's own storage
        // rather than the rider's gallery, so there is nothing to go back to
        // if they walk away from the offer -- the trim step is where the
        // decision about this footage is made, and this is the way there.
        viewModel.onKeptShown()
        onTagNow(kept.sourceVideoId)
    }
    // §38b: Stop on a roll with quick keeps in it opens To sort on this roll.
    val openToSort = state.openToSort
    LaunchedEffect(openToSort) {
        if (openToSort == null) return@LaunchedEffect
        viewModel.onToSortShown()
        onToSort(openToSort)
    }
    // §38a: a buzz for every quick keep that lands, because the phone is
    // often on the floor or with the filmer and the screen is not where the
    // rider is looking.
    //
    // One long-lived collector, not an effect keyed on the count: a keyed
    // effect is cancelled and restarted by the next landing, mid-buzz, and
    // buzzes again for the one it had not yet marked done. Here every buzz is
    // followed by exactly one onBuzzed, so the buzzes match the takes.
    LaunchedEffect(viewModel) {
        viewModel.state.collect { current ->
            if (current.pendingBuzzes > 0) {
                context.buzz()
                // Two takes landing together are two buzzes, not one long one.
                kotlinx.coroutines.delay(BUZZ_GAP_MS)
                viewModel.onBuzzed()
            }
        }
    }
    // §38a: the queue is capped; a tap past it is said, not swallowed.
    val queueFullMessage = stringResource(R.string.roll_queue_full, QuickKeepGate.MAX_PENDING)
    LaunchedEffect(state.queueFull) {
        if (!state.queueFull) return@LaunchedEffect
        viewModel.onQueueFullShown()
        snackbars.showSnackbar(queueFullMessage)
    }
    // §38c: how many takes are waiting, on every roll, not only this one.
    val toSortCount by remember { container.scrapbook.observeToSort() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    state.error?.let { message ->
        LaunchedEffect(message) {
            snackbars.showSnackbar(message)
            viewModel.dismissError()
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbars) }) { padding ->
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            if (cameraGranted) {
                RollPreview(viewModel = viewModel, quality = state.quality, withAudio = audioGranted)
                // Over the preview, down the side the thumb is nearest, and
                // clear of both the chips above and the Keep button below
                // (§25j). Pinch does the same thing; this is the one-handed
                // way to do it.
                ZoomControl(
                    state = state,
                    onStep = viewModel::onZoomStep,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .navigationBarsPadding()
                        .padding(end = 12.dp),
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = Color.White,
                        )
                    }
                    RollingIndicator(state = state)
                    if (isLandscape) {
                        // §43: cover as little of the picture as possible --
                        // the window chips ride the timer's row here instead
                        // of claiming one of their own, taking all the room
                        // the row has left (it is their row now, so no spacer
                        // competes for it). WindowPicker scrolls whatever
                        // still does not fit.
                        WindowPicker(
                            selected = state.windowSeconds,
                            customSeconds = state.customWindowSeconds,
                            onChosen = viewModel::onWindowChosen,
                            onCustomChosen = viewModel::onCustomWindowChosen,
                            modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (toSortCount.isNotEmpty()) {
                        TextButton(
                            onClick = { onToSort(null) },
                            colors = ButtonDefaults.textButtonColors(contentColor = Color.White),
                        ) {
                            Text(stringResource(R.string.to_sort_count, toSortCount.size))
                        }
                    }
                    QualityToggle(
                        quality = state.quality,
                        onChosen = { viewModel.onQualityChosen(it, withAudio = audioGranted) },
                    )
                }
                if (!isLandscape) {
                    WindowPicker(
                        selected = state.windowSeconds,
                        customSeconds = state.customWindowSeconds,
                        onChosen = viewModel::onWindowChosen,
                        onCustomChosen = viewModel::onCustomWindowChosen,
                    )
                }
                if (state.showResetOrientation && !isLandscape) {
                    // §43: the phone has turned since this roll started, so
                    // a Keep now could span the turn. In landscape it rides
                    // the Keep row instead of taking a row of its own.
                    ResetOrientationButton(
                        onClick = { viewModel.resetOrientation(audioGranted) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.windowCapped) {
                    // "Pick 720p for longer" is only advice worth giving to a
                    // rider who is not already there; a phone whose heap caps
                    // 720p as well has nowhere lower to go.
                    val capped = if (state.quality == RollQuality.entries.last()) {
                        R.string.roll_window_capped_lowest
                    } else {
                        R.string.roll_window_capped
                    }
                    Banner(text = stringResource(capped, state.effectiveWindowSeconds, state.quality.label))
                }
                if (state.rolling && !state.withAudio) {
                    Banner(text = stringResource(R.string.roll_silent), icon = true)
                }
                if (state.heatWarning) {
                    Banner(text = stringResource(R.string.roll_heat))
                }
                if (!cameraGranted && cameraAsked) {
                    Banner(text = stringResource(R.string.roll_camera_needed))
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(
                        if (state.rolling) R.string.roll_nothing_saved else R.string.roll_not_rolling,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White,
                )
                if (cameraGranted) {
                    QuickKeptCount(state = state)
                    Text(
                        text = stringResource(R.string.roll_keep_window, state.effectiveWindowSeconds),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                    )
                    if (isLandscape) {
                        // §43: one row, no wrapping -- Stop rides along with
                        // the two Keep buttons instead of sitting under them,
                        // so the row covers as little of the picture as
                        // landscape allows. Compact rather than the portrait
                        // sizing: shorter buttons, tighter padding, one line
                        // of text each.
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Button(
                                onClick = viewModel::keep,
                                enabled = state.rolling && !state.tagPending,
                                modifier = Modifier.weight(1f).height(48.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.roll_keep_tag),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            // Never disabled by a take in flight: a second tap
                            // is queued, not refused (§38a).
                            Button(
                                onClick = viewModel::keepAndRollOn,
                                enabled = state.rolling,
                                modifier = Modifier.weight(1f).height(48.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.tertiary,
                                    contentColor = MaterialTheme.colorScheme.onTertiary,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.roll_keep_roll_on),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    if (state.rolling) viewModel.stopRolling() else viewModel.rollAgain(audioGranted)
                                },
                                modifier = Modifier.weight(1f).height(48.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                            ) {
                                Text(
                                    text = stringResource(if (state.rolling) R.string.roll_stop else R.string.roll_again),
                                    maxLines = 1,
                                )
                            }
                            if (state.showResetOrientation) {
                                ResetOrientationButton(
                                    onClick = { viewModel.resetOrientation(audioGranted) },
                                    modifier = Modifier.weight(1f).height(48.dp),
                                    compact = true,
                                )
                            }
                        }
                    } else {
                        // §38a: two large buttons plus Stop, the same window for both.
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                onClick = viewModel::keep,
                                enabled = state.rolling && !state.tagPending,
                                modifier = Modifier.weight(1f).height(64.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.roll_keep_tag),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            // Never disabled by a take in flight: a second tap is
                            // queued, not refused (§38a).
                            Button(
                                onClick = viewModel::keepAndRollOn,
                                enabled = state.rolling,
                                modifier = Modifier.weight(1f).height(64.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.tertiary,
                                    contentColor = MaterialTheme.colorScheme.onTertiary,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.roll_keep_roll_on),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                if (state.rolling) viewModel.stopRolling() else viewModel.rollAgain(audioGranted)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        ) {
                            Text(stringResource(if (state.rolling) R.string.roll_stop else R.string.roll_again))
                        }
                    }
                } else if (cameraAsked) {
                    // Android stops showing the dialog once it has already
                    // been asked and refused, so a second tap here would do
                    // nothing -- the app's own settings page is the only way
                    // back in (review round 6).
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", context.packageName, null),
                                    ),
                                )
                            }.onFailure { toastNoAppCanOpen(context) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    ) {
                        Text(stringResource(R.string.open_app_settings))
                    }
                } else {
                    Button(
                        onClick = {
                            permissions.launch(
                                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.roll_grant_camera))
                    }
                }
            }
            Spacer(Modifier.padding(padding))
        }
    }
}

/**
 * What the roll screen asks for, and when (decisions-v0.2 §16).
 *
 * Its own object because the decision is the whole of the fix and a composable
 * is not a thing that can be unit tested: CAMERA is what the screen needs and
 * RECORD_AUDIO is optional -- §16 says a denied mic is a silent roll, not a
 * broken screen.
 */
internal object RollPermissions {

    /**
     * The permissions to raise the system dialog for, or nothing.
     *
     * [cameraAsked] and [micAsked] are each true once *that* dialog has come
     * back for this rider, ever -- persisted (`RollPreferences.cameraAsked`/
     * `micAsked`), not just for this screen's life (bug sweep 2026-09-15,
     * review round 6, "once per screen entry, not once ever"). Tracked and
     * gated separately, not as one combined flag (review round 6 follow-up):
     * a rider who granted the camera on install and was only ever shown the
     * mic dialog has had no camera dialog at all, so a later camera
     * revocation in Settings must still be asked for -- which a shared flag,
     * set true by the mic-only ask, would have silently suppressed forever.
     * Android stops showing a permission's dialog at all after a couple of
     * refusals of *that* permission, so re-attempting it on a later visit
     * asks for nothing and just delays the "grant it in Settings" affordance
     * the rider actually needs at that point.
     */
    fun toAsk(cameraGranted: Boolean, audioGranted: Boolean, cameraAsked: Boolean, micAsked: Boolean): List<String> =
        listOfNotNull(
            Manifest.permission.CAMERA.takeIf { !cameraGranted && !cameraAsked },
            Manifest.permission.RECORD_AUDIO.takeIf { !audioGranted && !micAsked },
        )
}

/** §16's preview, which is §19's too: [CameraPreview] owns the arithmetic. */
@Composable
private fun RollPreview(viewModel: RollViewModel, quality: RollQuality, withAudio: Boolean) {
    CameraPreview(
        quality = quality,
        withAudio = withAudio,
        onSurfaceReady = viewModel::onSurfaceReady,
        onSurfaceLost = viewModel::onSurfaceLost,
        onZoomBy = viewModel::onZoomBy,
    )
}

/**
 * §43's "Reset to this way up": the phone has turned since this roll
 * started, so the ring holds footage filmed both ways up. Tapping this is a
 * stop and a start at the way the phone is held now, and drops whatever is
 * buffered and not yet kept. [compact] is the landscape Keep row's sizing.
 */
@Composable
private fun ResetOrientationButton(onClick: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    Button(
        onClick = onClick,
        modifier = modifier,
        contentPadding = if (compact) PaddingValues(horizontal = 8.dp) else ButtonDefaults.ContentPadding,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Text(
            text = stringResource(R.string.roll_reset_orientation),
            style = if (compact) MaterialTheme.typography.labelLarge else LocalTextStyle.current,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
        )
    }
}

/**
 * §25j's + / - pair, with the factor between them while it is saying something.
 *
 * The label is blank at 1x rather than reading "1.0x": a number that is always
 * on screen stops being a number the eye notices, and 1x is the state the
 * rider can already see out of the lens.
 */
@Composable
private fun ZoomControl(state: RollUiState, onStep: (Int) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClick = { onStep(1) }) {
            Icon(
                Icons.Filled.Add,
                contentDescription = stringResource(R.string.roll_zoom_in),
                tint = Color.White,
            )
        }
        // Always laid out, blank at 1x rather than absent: a label that comes
        // and goes moves both buttons under the thumb of a filmer who is
        // mid-adjustment, and this control is used while the eye is on the
        // rider rather than on the screen.
        Text(
            text = if (state.zoomed) stringResource(R.string.roll_zoom, state.zoomRatio) else "",
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
        )
        IconButton(onClick = { onStep(-1) }) {
            Icon(
                Icons.Filled.Remove,
                contentDescription = stringResource(R.string.roll_zoom_out),
                tint = Color.White,
            )
        }
    }
}

@Composable
private fun RollingIndicator(state: RollUiState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.Circle,
            contentDescription = null,
            tint = if (state.rolling) MaterialTheme.colorScheme.error else Color.Gray,
            modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (state.rolling) elapsed(state.elapsedMs) else stringResource(R.string.roll_paused),
            color = Color.White,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/**
 * §16's presets plus §25k's Custom chip.
 *
 * The Custom chip's tap does one of two things depending on what is already
 * known: with no custom length yet, or with the custom length already the
 * one selected, there is nothing to re-apply, so the tap opens the entry
 * dialog; otherwise a custom length is sitting there unused, and the tap
 * re-applies it directly, the same way tapping a preset does.
 */
@Composable
private fun WindowPicker(
    selected: Int,
    customSeconds: Int?,
    onChosen: (Int) -> Unit,
    onCustomChosen: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showCustomDialog by remember { mutableStateOf(false) }
    val customSelected = selected !in RollPreferences.WINDOWS

    // Six chips do not fit a phone's width at once, and the Custom chip is
    // the one a rider would lose if this just clipped off-screen -- a plain
    // Row with no scroll leaves it laid out past the edge and untappable.
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.horizontalScroll(rememberScrollState()),
    ) {
        RollPreferences.WINDOWS.forEach { seconds ->
            FilterChip(
                selected = seconds == selected,
                onClick = { onChosen(seconds) },
                label = { Text(stringResource(R.string.roll_seconds, seconds)) },
            )
        }
        FilterChip(
            selected = customSelected,
            onClick = {
                if (customSeconds != null && customSeconds != selected) {
                    onCustomChosen(customSeconds)
                } else {
                    showCustomDialog = true
                }
            },
            label = {
                Text(
                    if (customSeconds != null) {
                        stringResource(R.string.roll_window_custom_set, customSeconds)
                    } else {
                        stringResource(R.string.roll_window_custom)
                    },
                )
            },
            trailingIcon = if (customSeconds != null) {
                {
                    Icon(
                        Icons.Filled.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(FilterChipDefaults.IconSize),
                    )
                }
            } else {
                null
            },
        )
    }

    if (showCustomDialog) {
        CustomWindowDialog(
            initial = customSeconds ?: selected,
            onDismiss = { showCustomDialog = false },
            onConfirm = { seconds ->
                onCustomChosen(seconds)
                showCustomDialog = false
            },
        )
    }
}

/** The Custom chip's number entry (§25k), seconds only, clamped to 5..120. */
@Composable
private fun CustomWindowDialog(initial: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    var text by remember { mutableStateOf(initial.toString()) }
    val seconds = text.toIntOrNull()
    val valid = seconds != null && seconds in RollPreferences.MIN_WINDOW_SECONDS..RollPreferences.MAX_WINDOW_SECONDS

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.roll_window_custom_title)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = {
                    Text(
                        stringResource(
                            R.string.roll_window_custom_hint,
                            RollPreferences.MIN_WINDOW_SECONDS,
                            RollPreferences.MAX_WINDOW_SECONDS,
                        ),
                    )
                },
                singleLine = true,
                isError = text.isNotEmpty() && !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
        },
        confirmButton = {
            TextButton(onClick = { seconds?.let(onConfirm) }, enabled = valid) {
                Text(stringResource(R.string.roll_window_custom_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun QualityToggle(quality: RollQuality, onChosen: (RollQuality) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        RollQuality.entries.forEach { option ->
            FilterChip(
                selected = option == quality,
                onClick = { onChosen(option) },
                label = { Text(option.label) },
            )
        }
    }
}

@Composable
private fun Banner(text: String, icon: Boolean = false) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon) {
                Icon(Icons.Filled.MicOff, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * §38a's running count, big enough to read from ten metres: "3 kept", and
 * how many are still being written behind it.
 */
@Composable
private fun QuickKeptCount(state: RollUiState) {
    if (state.quickKept == 0 && state.quickPending == 0) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = pluralStringResource(R.plurals.roll_quick_kept, state.quickKept, state.quickKept),
            style = MaterialTheme.typography.displaySmall,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
        if (state.quickPending > 0) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = stringResource(R.string.roll_quick_saving, state.quickPending),
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
            )
        }
    }
}

/** One firm buzz: a quick keep landed (§38a). Nothing on a phone with no vibrator. */
private fun Context.buzz() {
    val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        getSystemService(VibratorManager::class.java)?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        getSystemService(Vibrator::class.java)
    } ?: return
    if (!vibrator.hasVibrator()) return
    runCatching { vibrator.vibrate(VibrationEffect.createOneShot(BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE)) }
}

private const val BUZZ_MS = 250L
private const val BUZZ_GAP_MS = 400L
