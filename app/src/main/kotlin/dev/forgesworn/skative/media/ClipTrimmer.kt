package dev.forgesworn.skative.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Writes the trimmed clip with Media3 Transformer (decisions-v0.2 §7),
 * re-encoding to H.264 at 1080p or below and keeping the audio track.
 */
class ClipTrimmer(private val context: Context) {

    @OptIn(UnstableApi::class)
    suspend fun trim(
        sourceUri: Uri,
        startMs: Long,
        endMs: Long,
        output: File,
        sourceWidth: Int = 0,
        sourceHeight: Int = 0,
        /** The rider's own quarter turn, clockwise, from the trim step. */
        rotationDegrees: Int = ClipRotation.NONE,
        onProgress: (Float) -> Unit = {},
        /**
         * Height (and width) cap applied to the shorter side of the exported
         * video: 1080 for a clip, 720 for a tutorial (§29a).
         */
        maxShortSide: Int = MediaGeometry.MAX_SHORT_SIDE,
    ): File {
        require(endMs > startMs) { "a clip needs a positive length" }
        // Two filesystem calls, and both of them can block on external
        // storage; the caller is often the main thread on its way into a save.
        withContext(Dispatchers.IO) {
            output.parentFile?.mkdirs()
            if (output.exists()) output.delete()
        }

        // Transformer must be built and started on a thread with a Looper, and
        // it calls back on that same thread.
        return withContext(Dispatchers.Main) {
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .build()

            val progressJob = CoroutineScope(currentCoroutineContext()).launch {
                val holder = ProgressHolder()
                while (isActive) {
                    val state = transformer.getProgress(holder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress / 100f)
                    }
                    delay(PROGRESS_INTERVAL_MS)
                }
            }

            try {
                suspendCancellableCoroutine { continuation ->
                    transformer.addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (continuation.isActive) continuation.resume(output)
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                if (continuation.isActive) continuation.resumeWithException(exportException)
                            }
                        },
                    )

                    val mediaItem = MediaItem.Builder()
                        .setUri(sourceUri)
                        .setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(startMs)
                                .setEndPositionMs(endMs)
                                .build(),
                        )
                        .build()

                    // Turn first, then fit. The cap has to be measured against
                    // the frame the encoder will be handed, not the one the
                    // camera shot: a Presentation sized from an unturned 4K
                    // landscape source and a quarter turn applied after it
                    // would letterbox the clip and then turn the letterbox
                    // with it. And only rescale when the turned source is
                    // bigger than the cap; scaling a 1080p clip down and up
                    // again just loses quality.
                    val plan = MediaGeometry.exportPlan(sourceWidth, sourceHeight, rotationDegrees, maxShortSide)
                    val videoEffects = buildList {
                        if (plan.rotationDegrees != ClipRotation.NONE) {
                            // Media3 counts counter-clockwise; the rider's
                            // button turns the picture the other way.
                            add(
                                ScaleAndRotateTransformation.Builder()
                                    .setRotationDegrees((360 - plan.rotationDegrees).toFloat() % 360f)
                                    .build(),
                            )
                        }
                        plan.presentationSize?.let { (width, height) ->
                            add(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT))
                        }
                    }

                    val edited = EditedMediaItem.Builder(mediaItem)
                        .setEffects(Effects(emptyList(), videoEffects))
                        .build()

                    continuation.invokeOnCancellation { runCatching { transformer.cancel() } }
                    transformer.start(edited, output.absolutePath)
                }
            } finally {
                progressJob.cancel()
            }
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 200L
    }
}
