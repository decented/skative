package dev.forgesworn.skative.ui.roll

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.util.Size
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The camera preview, shared by the roll recorder (§16) and the live move
 * (§19).
 *
 * Pulled out of [RollScreen] when §19 arrived rather than copied, because §19
 * asks for "the roll recorder, reused, not a new camera" and the difficult
 * part of a camera preview is not the camera: it is this file's arithmetic
 * about buffers, rotation and cropping, every line of which was learned on a
 * device and none of which is worth learning twice.
 *
 * A `SurfaceView`, not a `TextureView`: the camera's frames reach the display
 * without passing through the app, which is what keeps a 1080p preview and a
 * 1080p encode running side by side without dropping either.
 *
 * [onZoomBy] is §25j's pinch, reported as the gesture's scale since its last
 * frame rather than an absolute ratio -- the preview has no idea how far the
 * camera is already zoomed, and should not need one. It defaults to doing
 * nothing so §19's live move, which has no zoom control of its own yet, is
 * unchanged.
 */
@Composable
internal fun CameraPreview(
    quality: RollQuality,
    withAudio: Boolean,
    onSurfaceReady: (android.view.Surface, Int, Boolean) -> Unit,
    onSurfaceLost: () -> Unit,
    onZoomBy: (Float) -> Unit = {},
) {
    val context = LocalContext.current
    // `CameraManager.getCameraCharacteristics` is a binder call into the
    // camera service, and it was being made while laying this out -- on the
    // very frame the rider opens the camera on, which is the one frame that
    // must not stall.
    val previewSize by produceState(Size(quality.width, quality.height), quality, context) {
        value = withContext(Dispatchers.IO) { RollRecorder.previewSize(context, quality) }
    }
    // Keyed on the configuration, not remembered once: with `configChanges`
    // declared there is no recreation to re-read it, and a stale rotation is
    // both a stretched preview and a file that plays on its side.
    val configuration = LocalConfiguration.current
    val rotation = remember(configuration) { context.displayRotation() }
    // The buffer is landscape whichever way the phone is held; the display
    // rotates it, so the space it needs on screen is the other way round in
    // portrait.
    val portrait = rotation == 0 || rotation == 2
    val ratio = if (portrait) {
        previewSize.height.toFloat() / previewSize.width
    } else {
        previewSize.width.toFloat() / previewSize.height
    }

    // Full-screen, cropped rather than letterboxed.
    //
    // The buffer size is fixed to [previewSize] (§43), in the sensor's own
    // landscape shape whichever way the phone is held. Left to itself the
    // camera picks "the closest supported size" to the view's shape at the
    // moment the session opens, and holds it for the life of the session: on
    // the OnePlus 8T a portrait view (1265x2249) got a 1200x1200 stream, which
    // the compositor then scales axis by axis into the 16:9 box below --
    // stretched tall in portrait, stretched wide after a turn. A landscape
    // start happened to get 1920x1080 and looked right until it was turned
    // back. With the size fixed, SurfaceFlinger's dump shows a uniform scale
    // from buffer to box in all four cases (portrait or landscape start,
    // turned or not), and the camera's own display-inverse transform keeps
    // the picture upright through a turn with no restart.
    //
    // (An earlier note here said a fixed 1920x1080 drew into two thirds of
    // the Pixel's screen. That was before the box below was sized from the
    // buffer's ratio; it is the first thing to look at on the Pixel if the
    // preview ever comes out short again.)
    //
    // The callback below is created once, in an `AndroidView` factory, and
    // then lives as long as the `SurfaceView` does -- so the rotation and the
    // microphone flag it captured are whatever they were when the preview was
    // first laid out. A rider who turned the phone before the surface came
    // back got a roll written the wrong way up, and one who granted the
    // microphone at the permission prompt got a silent session.
    val currentReady by rememberUpdatedState(onSurfaceReady)
    val currentLost by rememberUpdatedState(onSurfaceLost)
    val currentAudio by rememberUpdatedState(withAudio)
    val currentZoomBy by rememberUpdatedState(onZoomBy)

    BoxWithConstraints(
        // `pointerInput(Unit)`, so the gesture detector is not torn down and
        // rebuilt every time the zoom changes -- which would end the pinch the
        // rider is in the middle of. The callback is read through
        // `rememberUpdatedState` for the same reason.
        Modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    if (zoom != 1f) currentZoomBy(zoom)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val screenRatio = maxWidth / maxHeight
        // `required*`, not `width`/`height`: a plain size is clamped by the
        // box's own constraints, and the whole point is to overflow the box on
        // the axis that has to be cropped.
        val previewModifier = if (ratio < screenRatio) {
            Modifier.requiredWidth(maxWidth).requiredHeight(maxWidth / ratio)
        } else {
            Modifier.requiredHeight(maxHeight).requiredWidth(maxHeight * ratio)
        }
        AndroidView(
            modifier = previewModifier,
            factory = { viewContext ->
                SurfaceView(viewContext).apply {
                    holder.addCallback(
                        object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) = Unit

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                // Read off the display now, not from the
                                // last configuration: a half turn (90 to
                                // 270) changes no configuration at all.
                                currentReady(holder.surface, viewContext.displayRotation(), currentAudio)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                currentLost()
                            }
                        },
                    )
                }
            },
            // Before the surface is first handed out, so the camera never sees
            // the view's own shape (see above). A resolution change resizes it
            // again; that restart configures a new session anyway.
            update = { view -> view.holder.setFixedSize(previewSize.width, previewSize.height) },
        )
    }
}

/** `Display.getRotation()`, read now rather than from whenever the screen opened. */
internal fun Context.displayRotation(): Int {
    val displays = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    return displays.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: 0
}

internal fun Context.granted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** "1:04", for a rolling timer. */
internal fun elapsed(millis: Long): String {
    val seconds = millis / 1000
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
