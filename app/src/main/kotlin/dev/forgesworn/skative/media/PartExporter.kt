package dev.forgesworn.skative.media

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import android.graphics.Bitmap
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.GainProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.SpeedChangeEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import dev.forgesworn.skative.share.BagImageRenderer
import dev.forgesworn.skative.share.PartTextRenderer
import dev.forgesworn.skative.share.SharedOut
import dev.forgesworn.skative.share.TitleCardRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Turns a [PartPlan] into a video file (§37a.1).
 *
 * An interface so the part editor's view model can be tested against a fake: Transformer needs
 * a real device to export anything (the same seam as `TrainSaver`'s trim).
 */
interface PartExporter {

    /**
     * Writes [plan] to a new file called [fileName] (with `-2`, `-3`, ... before the extension if that name is taken) and returns it. [onProgress] is 0 to 1.
     * Cancelling the caller cancels the export and deletes whatever was written. A look whose
     * shader will not compile here throws [LookUnavailableException], having written nothing.
     */
    suspend fun export(plan: PartPlan, fileName: String, onProgress: (Float) -> Unit): File
}

/**
 * [PartExporter] on Media3 Transformer, run the way [ClipTrimmer] runs it: built and started on
 * the main thread, progress polled every 200 ms, cancelled with `transformer.cancel()`.
 *
 * The composition:
 * - **Video sequence**: for each plan item in order, a title card (a PNG drawn by
 *   [TitleCardRenderer] at the output size, as an image item held for [PartPlan.CARD_MS] at
 *   [PartPlan.CARD_FRAME_RATE]) or a cut of a clip (a `ClippingConfiguration` on its file). It
 *   forces an audio track, so the silent cards (and clips with their sound removed) become
 *   silence rather than a hole in the audio.
 * - Each item's video effects, in order: slow motion (`SpeedChangeEffect`, first, so everything
 *   after it sees the item's played time); a `Presentation` at the output size (fitted whole and
 *   letterboxed, or for ANALOG filled and cropped to 4:3); the look ([LookEffect], clips only:
 *   cards and text stay sharp); the overlays (the date stamp, then text, time-gated by
 *   [TimedBitmapOverlay]); and last the dip ([DipFade]), so a dip takes the text down with it.
 * - Sound: Off and slowed clips lose their audio; the rest run through a [GainProcessor] with
 *   [FadeGain] when they are quieter (Under the track) or fade through a transition.
 * - **Crossfades**: a plan with one puts its items on two sequences ([ItemTiming.sequence]),
 *   each padded with gaps to the part's length (the compositor waits for every input), blended
 *   by [PartCompositorSettings].
 * - **Track**: a further, looping, audio-only sequence. A looping sequence runs as long as the
 *   non-looping ones and no longer.
 * - Output H.264 and AAC into `shared-out/`, which the share sheet can read.
 */
@OptIn(UnstableApi::class)
class Media3PartExporter(private val context: Context) : PartExporter {

    override suspend fun export(plan: PartPlan, fileName: String, onProgress: (Float) -> Unit): File {
        val output = withContext(Dispatchers.IO) {
            // A free name: an earlier part may still be with the share sheet's target app.
            SharedOut.fileFor(context, fileName)
        }
        val cardsDir = withContext(Dispatchers.IO) {
            File(SharedOut.directory(context.cacheDir), CARDS_DIRECTORY)
        }
        try {
            val cards = withContext(Dispatchers.Default) { writeCards(plan, cardsDir) }
            val overlays = withContext(Dispatchers.Default) { drawOverlays(plan) }
            return withContext(Dispatchers.Main) { run(plan, Prepared(cards, overlays), output, onProgress) }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { output.delete() }
            // A look that will not compile here is the caller's to fall back from, not a failed part.
            failure.lookShaderCause()?.let { throw LookUnavailableException(it.look, failure) }
            throw failure
        } finally {
            // Transformer has finished reading them, one way or the other.
            withContext(NonCancellable + Dispatchers.IO) { cardsDir.deleteRecursively() }
        }
    }

    /** One PNG per card, by its index in [PartPlan.items]. A fresh folder each time, so a card from an earlier export at another size is never picked up. */
    private suspend fun writeCards(plan: PartPlan, dir: File): Map<Int, File> {
        dir.deleteRecursively()
        dir.mkdirs()
        return plan.items.withIndex()
            .filter { it.value is PartItem.Card }
            .associate { (index, item) ->
                // Up to 60 PNGs: Cancel has to be able to land between them.
                currentCoroutineContext().ensureActive()
                val card = item as PartItem.Card
                val file = File(dir, "card-$index.png")
                val bitmap = TitleCardRenderer.render(plan.outputWidth, plan.outputHeight, card.title, null)
                try {
                    BagImageRenderer.writePng(bitmap, file)
                } finally {
                    bitmap.recycle()
                }
                index to file
            }
    }

    /** What the export draws before Transformer starts: the cards' PNGs and the overlays' bitmaps. */
    private class Prepared(val cards: Map<Int, File>, val overlays: Overlays)

    private class Overlays(val texts: Map<Int, Bitmap>, val stamps: Map<String, Bitmap>)

    /** One bitmap per text that shows anywhere, and one per date stamp, at the output's scale. */
    private suspend fun drawOverlays(plan: PartPlan): Overlays {
        val used = plan.timings.flatMap { timing -> timing.texts.map { it.textIndex } }.toSortedSet()
        val texts = used.associateWith { index ->
            currentCoroutineContext().ensureActive()
            val text = plan.texts[index]
            PartTextRenderer.text(text.text, text.style, plan.outputWidth, plan.outputHeight)
        }
        val stamps = plan.items.filterIsInstance<PartItem.Video>().mapNotNull { it.dateStamp }.distinct().associateWith { stamp ->
            currentCoroutineContext().ensureActive()
            PartTextRenderer.dateStamp(stamp, plan.outputWidth, plan.outputHeight)
        }
        return Overlays(texts, stamps)
    }

    private fun editedItem(plan: PartPlan, index: Int, prepared: Prepared): EditedMediaItem {
        val item = plan.items[index]
        val timing = plan.timings[index]
        fun clock(what: String) = ItemClock(timing.startMs * 1_000L, "item $index $what")
        fun present(fill: Boolean): Presentation = Presentation.createForWidthAndHeight(
            plan.outputWidth,
            plan.outputHeight,
            if (fill) Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP else Presentation.LAYOUT_SCALE_TO_FIT,
        )

        val video = mutableListOf<Effect>()
        val overlays = mutableListOf<TextureOverlay>()
        val builder = when (item) {
            is PartItem.Card -> {
                val image = MediaItem.Builder()
                    .setUri(Uri.fromFile(prepared.cards.getValue(index)))
                    // Named outright rather than left to the file extension.
                    .setMimeType(MimeTypes.IMAGE_PNG)
                    .setImageDurationMs(item.durationMs)
                    .build()
                video += present(fill = false)
                EditedMediaItem.Builder(image).setFrameRate(PartPlan.CARD_FRAME_RATE)
            }
            is PartItem.Video -> {
                val clip = MediaItem.Builder()
                    .setUri(Uri.fromFile(File(item.filePath)))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(item.startMs)
                            .setEndPositionMs(item.endMs)
                            .build(),
                    )
                    .build()
                if (item.slowdown > 1) video += SpeedChangeEffect(1f / item.slowdown)
                video += present(item.fillFrame)
                if (plan.look != PartLook.NONE) video += LookEffect(plan.look, clock("look"))
                item.dateStamp?.let { stamp ->
                    overlays += BitmapOverlay.createStaticBitmapOverlay(
                        prepared.overlays.stamps.getValue(stamp),
                        OverlayAnchors.settings(OverlayAnchors.dateStamp),
                    )
                }
                EditedMediaItem.Builder(clip).setRemoveAudio(item.removeAudio)
            }
        }
        timing.texts.groupBy { it.textIndex }.forEach { (textIndex, parts) ->
            overlays += TimedBitmapOverlay(
                bitmap = prepared.overlays.texts.getValue(textIndex),
                windowsMs = parts.map { it.fromMs to it.toMs },
                anchor = OverlayAnchors.forText(plan.texts[textIndex].position, clearOfStamp = plan.look == PartLook.ANALOG),
                clock = clock("text $textIndex"),
            )
        }
        if (overlays.isNotEmpty()) video += OverlayEffect(overlays)
        if (timing.dipInMs > 0 || timing.dipOutMs > 0) {
            video += DipFade(timing.durationMs, timing.dipInMs, timing.dipOutMs, clock("dip"))
        }

        val audio: List<AudioProcessor> = if (item is PartItem.Video && !item.removeAudio &&
            (item.gain != 1f || timing.soundInMs > 0 || timing.soundOutMs > 0)
        ) {
            // A processor holds state, so each item gets its own.
            listOf(GainProcessor(FadeGain(item.gain, timing.durationMs, timing.soundInMs, timing.soundOutMs)))
        } else {
            emptyList()
        }
        return builder.setEffects(Effects(audio, video)).build()
    }

    private fun composition(plan: PartPlan, prepared: Prepared): Composition {
        val videoSequences = if (plan.sequenceCount == 1) {
            listOf(
                EditedMediaItemSequence.Builder(plan.items.indices.map { editedItem(plan, it, prepared) })
                    .experimentalSetForceAudioTrack(true)
                    .build(),
            )
        } else {
            (0 until plan.sequenceCount).map { sequence ->
                // Each sequence spans the whole part, its items where the plan puts them and gaps
                // between: the compositor only draws a frame once every input has one.
                val builder = EditedMediaItemSequence.Builder(emptyList())
                var cursorMs = 0L
                plan.timings.forEachIndexed { index, timing ->
                    if (timing.sequence != sequence) return@forEachIndexed
                    if (timing.startMs > cursorMs) builder.addGap((timing.startMs - cursorMs) * 1_000L)
                    builder.addItem(editedItem(plan, index, prepared))
                    cursorMs = timing.endMs
                }
                if (plan.totalDurationMs > cursorMs) builder.addGap((plan.totalDurationMs - cursorMs) * 1_000L)
                builder.experimentalSetForceAudioTrack(true).experimentalSetForceVideoTrack(true).build()
            }
        }
        val sequences = buildList {
            addAll(videoSequences)
            plan.trackUri?.let { uri ->
                val track = EditedMediaItem.Builder(MediaItem.fromUri(uri.toUri()))
                    .setRemoveVideo(true)
                    .build()
                add(EditedMediaItemSequence.Builder(track).setIsLooping(true).build())
            }
        }
        // No transmuxing: audio is forced above, and Transformer refuses the two together.
        val builder = Composition.Builder(sequences)
        if (plan.sequenceCount > 1) builder.setVideoCompositorSettings(PartCompositorSettings(plan))
        return builder.build()
    }

    private suspend fun run(plan: PartPlan, prepared: Prepared, output: File, onProgress: (Float) -> Unit): File {
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .build()

        val progressJob = CoroutineScope(currentCoroutineContext()).launch {
            val holder = ProgressHolder()
            while (isActive) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress / 100f)
                }
                delay(PROGRESS_INTERVAL_MS)
            }
        }

        try {
            return suspendCancellableCoroutine { continuation ->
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
                            Log.w(TAG, "export failed: ${exportException.errorCodeName}", exportException)
                            if (continuation.isActive) continuation.resumeWithException(exportException)
                        }
                    },
                )
                continuation.invokeOnCancellation {
                    // Transformer must be touched on the thread it was built on.
                    val main = Looper.getMainLooper()
                    if (Looper.myLooper() == main) {
                        runCatching { transformer.cancel() }
                    } else {
                        Handler(main).post { runCatching { transformer.cancel() } }
                    }
                }
                // Cancelled before it could start: do not start an export nobody is waiting for.
                if (!continuation.isActive) return@suspendCancellableCoroutine
                transformer.start(composition(plan, prepared), output.absolutePath)
            }
        } finally {
            progressJob.cancel()
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 200L
        const val CARDS_DIRECTORY = "part-cards"
        const val TAG = "PartExport"
    }
}
