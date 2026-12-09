package dev.forgesworn.skative.data

import android.content.Context
import android.net.Uri
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.ClipTrimmer
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.media.StickerCrop
import dev.forgesworn.skative.social.TrainSavePlan
import java.util.UUID

/**
 * What the rider sees while a train is being saved.
 *
 * A train is several trims in a row, and a trim is the slowest thing this app
 * does, so "3 of 5, trimming" is the least a progress screen can honestly say.
 */
data class TrainSaveProgress(
    val stepIndex: Int,
    val stepCount: Int,
    val stage: TrainSaveStage,
    /** 0..1 within the current step. */
    val fraction: Float = 0f,
    /** The rider whose segment is being cut, for the line under the bar. */
    val riderName: String? = null,
)

enum class TrainSaveStage {
    /** Cutting the whole-train clip, so the train view has something to play. */
    TRAIN_CLIP,
    TRIMMING,
    STICKER,
    WRITING,
    /** Handing a friend's segment to the outbox. */
    OFFERING,
}

/** What became of one attempt at one segment. */
data class TrainSaveResult(val saved: Int, val failed: List<String>)

/**
 * Runs a [TrainSavePlan]: the trims, the stickers, the claims and the offers
 * (decisions-v0.2 §15).
 *
 * Sequentially, one segment at a time, under one progress screen -- three
 * Media3 Transformer exports at once on a phone is slower than three in a row
 * and makes the progress line meaningless, which is the same reason the outbox
 * runs its jobs serially.
 *
 * **A failure is per segment.** Each step is caught on its own and written on
 * to that segment's `lastError`; the ones after it still run. That is the whole
 * promise of §15's retry: a rider who lost one trim to a codec should not lose
 * the other four, and should not have to tag the train again.
 *
 * The sticker for a segment is the frame at its midpoint, with the default
 * centred crop. A train is several riders in one run, and asking the filmer to
 * pick and crop a sticker five times over would make tagging one slower than
 * importing five clips -- which is exactly the thing a train exists to avoid.
 * Every sticker is editable afterwards from the clip screen, as any other is.
 */
class TrainSaver(
    context: Context,
    private val trains: TrainsRepository,
    private val scrapbook: ScrapbookRepository,
    private val catalogue: CatalogueRepository,
    private val media: MediaStorage,
    private val db: dev.forgesworn.skative.data.db.SkativeDatabase,
    private val publisher: dev.forgesworn.skative.social.Publisher,
    private val outbox: dev.forgesworn.skative.social.OutboxService,
    private val now: () -> Long = System::currentTimeMillis,
    /** Held once, like [frames] below, rather than one per trim. */
    private val clipTrimmer: ClipTrimmer = ClipTrimmer(context),
    /**
     * What actually cuts one span out of the source: [clipTrimmer]'s own
     * [ClipTrimmer.trim] by default.
     *
     * The seam exists for tests. Transformer needs a real device to export
     * anything, so nothing that calls it can run under a plain unit test --
     * a test substitutes a fake here and watches what every segment's trim
     * was asked for instead, the same way [FrameExtractor]'s retriever
     * factory is a seam for the same reason.
     */
    private val trim: suspend (
        sourceUri: Uri,
        startMs: Long,
        endMs: Long,
        output: java.io.File,
        sourceWidth: Int,
        sourceHeight: Int,
        rotationDegrees: Int,
        onProgress: (Float) -> Unit,
    ) -> java.io.File = { sourceUri, startMs, endMs, output, sourceWidth, sourceHeight, rotationDegrees, onProgress ->
        clipTrimmer.trim(
            sourceUri = sourceUri,
            startMs = startMs,
            endMs = endMs,
            output = output,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            rotationDegrees = rotationDegrees,
            onProgress = onProgress,
        )
    },
    /** [LineSaver]'s seams for the sticker and the measured size, which need a decoder. */
    writeStickers: StickerWriter? = null,
    measure: ClipMeasure? = null,
) {

    private val frames = FrameExtractor(context)
    private val writer = SegmentClipWriter(frames, media, db, now, trim, writeStickers, measure)

    /**
     * Does everything [TrainSavePlan] says is still owed on [trainId].
     *
     * [me] is the rider's active pubkey, which is only used to tell their own
     * segments from their friends'. [sourceUri] is the original video: it is
     * needed because every cut is made from it, and a photo-picker grant can
     * stop resolving once the picker session ends -- which is a failure the
     * rider is told about per segment rather than a crash.
     */
    suspend fun save(
        trainId: String,
        sourceUri: Uri,
        source: SourceVideo,
        me: String,
        performedAt: Long,
        riderNames: Map<String, String> = emptyMap(),
        /**
         * The filmer's own quarter turn, clockwise, from the add-train flow's
         * rotate control (§25g). One value for the whole train -- every
         * segment is cut from the same source, so there is one answer to
         * "which way is up", applied to every trim the same way the
         * single-clip flow applies its own.
         */
        rotationDegrees: Int? = null,
        onProgress: (TrainSaveProgress) -> Unit = {},
    ): TrainSaveResult {
        val detail = trains.train(trainId) ?: return TrainSaveResult(saved = 0, failed = emptyList())
        // A retry has no one to ask and passes null: the turn is then read off a
        // clip already cut for this train (the whole-run clip, or any segment's),
        // so a retried segment is not left upright beside its rotated siblings.
        // The train row keeps the turn from the first save, which is what a
        // retry with nothing yet cut has; the clips are the fallback for a train
        // saved before that was kept, and null with neither is no turn.
        val rotation = rotationDegrees
            ?: detail.train.rotation
            ?: (listOfNotNull(detail.train.clipId) + detail.segments.mapNotNull { it.clipId })
                .firstNotNullOfOrNull { id -> db.clipDao().byId(id)?.rotation }
            ?: ClipRotation.NONE
        val plan = TrainSavePlan.build(detail.segments, me)
        val steps = plan.steps
        val stepCount = steps.size + if (detail.train.clipId == null && plan.trainSpan != null) 1 else 0
        var index = 0

        // The whole-train clip first, and its failure is not fatal: a train
        // whose segments all saved but whose overview clip did not is still a
        // train, and the view falls back to the source video.
        if (detail.train.clipId == null && plan.trainSpan != null) {
            runCatching {
                val clipId = writeClip(
                    sourceUri = sourceUri,
                    source = source,
                    startMs = plan.trainSpan.startMs,
                    endMs = plan.trainSpan.endMs,
                    rotationDegrees = rotation,
                    onStage = { stage, fraction ->
                        onProgress(TrainSaveProgress(index, stepCount, stage, fraction))
                    },
                    trainClip = true,
                )
                trains.setTrainClip(detail.train.id, clipId)
            }
            index++
        }

        var saved = 0
        val failed = mutableListOf<String>()
        for (step in steps) {
            val segment = step.segment
            val riderName = segment.riderPubkey?.let { riderNames[it.lowercase()] }
            val at = index
            val outcome = runCatching {
                when (step) {
                    is TrainSavePlan.Step.Own -> saveOwnSegment(
                        train = detail.train,
                        segment = segment,
                        sourceUri = sourceUri,
                        source = source,
                        performedAt = performedAt,
                        rotationDegrees = rotation,
                    ) { stage, fraction ->
                        onProgress(TrainSaveProgress(at, stepCount, stage, fraction, riderName))
                    }

                    is TrainSavePlan.Step.Offer -> offerSegment(
                        train = detail.train,
                        segment = segment,
                        riderPubkey = step.riderPubkey,
                        sourceUri = sourceUri,
                        source = source,
                        performedAt = performedAt,
                        rotationDegrees = rotation,
                    ) { stage, fraction ->
                        onProgress(TrainSaveProgress(at, stepCount, stage, fraction, riderName))
                    }
                }
            }
            if (outcome.isSuccess) {
                saved++
            } else {
                failed += segment.id
                val message = outcome.exceptionOrNull()?.readable()
                trains.updateSegment(trains.segment(segment.id)?.copy(lastError = message) ?: segment.copy(lastError = message))
            }
            index++
        }
        // Whatever happened, anything that reached the queue should go now.
        outbox.kick()
        return TrainSaveResult(saved = saved, failed = failed)
    }

    // ---- one segment -------------------------------------------------------

    private suspend fun saveOwnSegment(
        train: Train,
        segment: TrainSegment,
        sourceUri: Uri,
        source: SourceVideo,
        performedAt: Long,
        rotationDegrees: Int,
        onStage: (TrainSaveStage, Float) -> Unit,
    ) {
        val clipId = segment.clipId?.takeIf { db.clipDao().byId(it) != null }
            ?: writeClip(
                sourceUri = sourceUri,
                source = source,
                startMs = segment.startMs,
                endMs = segment.endMs,
                rotationDegrees = rotationDegrees,
                onStage = onStage,
            )
        trains.updateSegment(segment.copy(clipId = clipId, lastError = null))

        onStage(TrainSaveStage.WRITING, 1f)
        val clip = db.clipDao().byId(clipId) ?: error("the segment's clip vanished")
        val book = catalogue.catalogue(train.sport)
        val modifierIds = segment.modifierIds.distinct().sorted()
        val claimId = scrapbook.saveNewClip(
            NewClipRequest(
                source = source,
                clip = clip.toDomain(),
                sport = train.sport,
                trickId = segment.trickId,
                contextId = segment.contextId,
                modifierIds = modifierIds,
                label = ClaimLabel.build(book, segment.trickId, segment.contextId, modifierIds),
                outcome = segment.outcome,
                performedAt = performedAt,
                spotId = train.spotId,
                trainId = train.id,
                // The session the train was filed under, rather than one
                // re-derived from the same instant: the train's own session
                // has no claims in it yet, so re-deriving made a second one
                // for the same afternoon and left the train's clips in it.
                sessionId = train.sessionId,
                // The claim id lands on the segment inside saveNewClip's own
                // transaction. Writing it here afterwards left a window in
                // which a crash produced a claim nothing pointed at and a
                // segment still marked outstanding, so Retry made a second
                // claim of the same trick.
                trainSegmentId = segment.id,
            ),
            now = now(),
        )
        trains.updateSegment(
            segment.copy(
                clipId = clipId,
                claimId = claimId,
                state = TrainSegmentState.OWN,
                lastError = null,
            ),
        )
    }

    private suspend fun offerSegment(
        train: Train,
        segment: TrainSegment,
        riderPubkey: String,
        sourceUri: Uri,
        source: SourceVideo,
        performedAt: Long,
        rotationDegrees: Int,
        onStage: (TrainSaveStage, Float) -> Unit,
    ) {
        // Before the cut and the OFFERED mark: a segment that says it was
        // offered with no offer queued is never offered again.
        publisher.requireLoggedIn()
        val clipId = segment.clipId?.takeIf { db.clipDao().byId(it) != null }
            ?: writeClip(
                sourceUri = sourceUri,
                source = source,
                startMs = segment.startMs,
                endMs = segment.endMs,
                rotationDegrees = rotationDegrees,
                onStage = onStage,
            )

        onStage(TrainSaveStage.OFFERING, 0.5f)
        // The offer id is minted here and written on the segment in the same
        // breath as the queue entry, so a Retry a second later sees a segment
        // that already has an offer on its way rather than cutting it twice.
        val offerId = segment.offerId ?: UUID.randomUUID().toString()
        val book = catalogue.catalogue(train.sport)
        val modifierIds = segment.modifierIds.distinct().sorted()
        trains.updateSegment(
            segment.copy(
                clipId = clipId,
                offerId = offerId,
                state = TrainSegmentState.OFFERED,
                lastError = null,
            ),
        )
        publisher.offerClip(
            segmentId = segment.id,
            offerId = offerId,
            riderPubkey = riderPubkey,
            label = ClaimLabel.build(book, segment.trickId, segment.contextId, modifierIds),
            // The date, never the time (decisions-v0.2 §4).
            performed = SessionGrouper.localDate(performedAt),
        )
        onStage(TrainSaveStage.OFFERING, 1f)
    }

    /**
     * Cuts one span out of the source, writes its sticker and thumbnail, and
     * records the clip row. Returns the new clip's id. See [SegmentClipWriter],
     * which a line's save shares.
     */
    private suspend fun writeClip(
        sourceUri: Uri,
        source: SourceVideo,
        startMs: Long,
        endMs: Long,
        rotationDegrees: Int = ClipRotation.NONE,
        onStage: (TrainSaveStage, Float) -> Unit,
        trainClip: Boolean = false,
    ): String = writer.write(sourceUri, source, startMs, endMs, rotationDegrees, onStage, trainClip)

    private fun Throwable.readable(): String =
        message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName
}

/**
 * The clip row one cut of a train becomes.
 *
 * Pulled out of [TrainSaver.writeClip] so the one thing about it that is not
 * plumbing can be tested without a Transformer: **the size is the file's own**.
 * A train's segments used to be written with no width and no height at all,
 * and the player seeds its letterbox from exactly those two columns (§20b), so
 * every segment of a run filmed in landscape drew stretched down a portrait
 * screen until the decoder caught up -- and a segment that was later shared
 * published a NIP-71 `imeta` with no `dim`, which letterboxes it in every
 * other client.
 *
 * [measured] is what the written file said, or null when it would not say. The
 * source's size is deliberately not a fallback: the trimmer is allowed to write
 * something else, and a guess here is what puts the wrong `dim` on the wire.
 *
 * [rotation] is the filmer's own quarter turn from the add-train flow's rotate
 * control (§25g), the same one value for every segment of the train -- already
 * baked into [file]'s frames by [TrainSaver.writeClip]'s call to
 * [dev.forgesworn.skative.media.ClipTrimmer.trim], and kept here for the same
 * reason [dev.forgesworn.skative.core.Clip.rotation] is kept on a single-clip
 * row: so a re-cut or a re-extracted sticker agrees with the file that was
 * written.
 */
internal fun trainSegmentClip(
    clipId: String,
    sourceId: String,
    startMs: Long,
    endMs: Long,
    file: java.io.File,
    thumbnail: java.io.File,
    stickerOffsetMs: Long,
    crop: StickerCrop.Crop,
    measured: Pair<Int, Int>?,
    sha256: String,
    createdAt: Long,
    rotation: Int? = null,
): Clip = Clip(
    id = clipId,
    sourceVideoId = sourceId,
    trimStartMs = startMs,
    trimEndMs = endMs,
    filePath = file.absolutePath,
    thumbnailPath = thumbnail.absolutePath,
    stickerFrameMs = stickerOffsetMs,
    stickerCropX = crop.x,
    stickerCropY = crop.y,
    stickerCropSize = crop.size,
    sha256 = sha256,
    createdAt = createdAt,
    width = measured?.first,
    height = measured?.second,
    rotation = rotation,
)
