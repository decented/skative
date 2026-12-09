package dev.forgesworn.skative.data

import android.content.Context
import android.net.Uri
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.Lines
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.ClipTrimmer
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaStorage

/** What the rider sees while a line is saved: "2 of 3, trimming". */
data class LineSaveProgress(
    val stepIndex: Int,
    val stepCount: Int,
    val stage: TrainSaveStage,
    /** 0..1 within the current step. */
    val fraction: Float = 0f,
)

/** What became of one attempt: how many tricks are now claims, and the segments that failed. */
data class LineSaveResult(val saved: Int, val failed: List<String>)

/**
 * Cuts a line into its tricks and makes each one an ordinary claim (decisions-v0.2
 * §25o, §35 session 12).
 *
 * [TrainSaver]'s idiom, minus everything that is about other people: segments run
 * **one after another, in time order, never in parallel** (three Transformer
 * exports at once on a phone is slower than three in a row and makes the
 * progress line meaningless), a failure is **per trick** and written on to that
 * trick's `lastError` while the others still run, and a retry does only what is
 * still owed -- a trick that already has a claim is left exactly as it is.
 *
 * A trick's claim and the claim's id on its segment are written in the same
 * transaction ([NewClipRequest.lineSegmentId]), so a crash cannot leave a claim
 * nothing points at and a Retry that makes a second one. Everything else the line
 * knows lives on the line: sport, spot, session. The obstacle is the trick's own.
 */
class LineSaver(
    context: Context,
    private val lines: LinesRepository,
    private val scrapbook: ScrapbookRepository,
    private val catalogue: CatalogueRepository,
    private val media: MediaStorage,
    private val db: dev.forgesworn.skative.data.db.SkativeDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val clipTrimmer: ClipTrimmer = ClipTrimmer(context),
    /** [TrainSaver]'s seam, for the same reason: tests watch what every cut was asked for. */
    private val trim: TrimSpan = { sourceUri, startMs, endMs, output, sourceWidth, sourceHeight, rotationDegrees, onProgress ->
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
    /** Likewise for the sticker and the measured size, which need a decoder. */
    writeStickers: StickerWriter? = null,
    measure: ClipMeasure? = null,
) {

    private val writer = SegmentClipWriter(FrameExtractor(context), media, db, now, trim, writeStickers, measure)

    /**
     * Does everything [Lines.outstanding] says is still owed on [lineId].
     *
     * [sourceUri] is needed because every cut is made from it; a photo-picker
     * grant that no longer resolves is a failure the rider is told about per
     * trick, not a crash.
     */
    suspend fun save(
        lineId: String,
        sourceUri: Uri,
        source: SourceVideo,
        performedAt: Long,
        /**
         * The filmer's own quarter turn, from the add-line flow. A retry
         * ("Finish saving") has no one to ask and leaves it null: the turn is
         * then the one kept on the line row, or, for a line saved before that
         * was kept, read off a trick that was already cut, as "Share the whole
         * take" does, so a retried trick is not left upright beside its
         * rotated siblings. Null with nothing cut yet is no turn.
         */
        rotationDegrees: Int? = null,
        onProgress: (LineSaveProgress) -> Unit = {},
    ): LineSaveResult {
        val line = lines.line(lineId) ?: return LineSaveResult(saved = 0, failed = emptyList())
        val rotation = rotationDegrees
            ?: line.rotation
            ?: line.segments.firstNotNullOfOrNull { it.clipId?.let { id -> db.clipDao().byId(id)?.rotation } }
            ?: ClipRotation.NONE
        val steps = Lines.outstanding(line.segments)
        var saved = 0
        val failed = mutableListOf<String>()
        steps.forEachIndexed { index, segment ->
            val outcome = runCatching {
                saveTrick(line, segment, sourceUri, source, performedAt, rotation) { stage, fraction ->
                    onProgress(LineSaveProgress(index, steps.size, stage, fraction))
                }
            }
            if (outcome.isSuccess) {
                saved++
            } else {
                failed += segment.id
                val message = outcome.exceptionOrNull()?.let { it.message?.takeIf(String::isNotBlank) ?: it::class.java.simpleName }
                // A line deleted while this save ran has no segment to write the
                // error on; writing the old one back would fail its foreign key.
                lines.segment(segment.id)?.let { lines.updateSegment(line.id, it.copy(lastError = message)) }
            }
        }
        return LineSaveResult(saved = saved, failed = failed)
    }

    private suspend fun saveTrick(
        line: Line,
        segment: LineSegment,
        sourceUri: Uri,
        source: SourceVideo,
        performedAt: Long,
        rotationDegrees: Int,
        onStage: (TrainSaveStage, Float) -> Unit,
    ) {
        // A clip already cut for this trick (a save that died between the cut
        // and the claim) is reused rather than cut twice.
        val clipId = segment.clipId?.takeIf { db.clipDao().byId(it) != null }
            ?: writer.write(
                sourceUri = sourceUri,
                source = source,
                startMs = segment.startMs,
                endMs = segment.endMs,
                rotationDegrees = rotationDegrees,
                onStage = onStage,
            )
        // Read again, not trusted from the plan: the line may have been deleted
        // while the cut ran, and then there is nothing to link the clip to.
        val current = lines.segment(segment.id) ?: error("the line was deleted")
        lines.updateSegment(line.id, current.copy(clipId = clipId, lastError = null))

        onStage(TrainSaveStage.WRITING, 1f)
        val clip = db.clipDao().byId(clipId) ?: error("the trick's clip vanished")
        val book = catalogue.catalogue(line.sport)
        val modifierIds = segment.modifierIds.distinct().sorted()
        scrapbook.saveNewClip(
            NewClipRequest(
                source = source,
                clip = clip.toDomain(),
                sport = line.sport,
                trickId = segment.trickId,
                contextId = segment.contextId,
                modifierIds = modifierIds,
                label = ClaimLabel.build(book, segment.trickId, segment.contextId, modifierIds),
                outcome = segment.outcome,
                performedAt = performedAt,
                spotId = line.spotId,
                lineId = line.id,
                // The session the line was filed under, not one re-derived
                // from the same instant (see [TrainSaver] for the bug that was).
                sessionId = line.sessionId,
                // The claim id lands on the segment inside saveNewClip's own transaction.
                lineSegmentId = segment.id,
            ),
            now = now(),
        )
    }
}
