package dev.forgesworn.skative.data

import android.net.Uri
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.media.StickerCrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * What actually cuts one span out of a source video: [ClipTrimmer.trim]'s
 * signature, so a test can put a fake in its place (Transformer needs a real
 * device to export anything).
 */
typealias TrimSpan = suspend (
    sourceUri: Uri,
    startMs: Long,
    endMs: Long,
    output: File,
    sourceWidth: Int,
    sourceHeight: Int,
    rotationDegrees: Int,
    onProgress: (Float) -> Unit,
) -> File

/**
 * Writes the thumbnail and the sticker for a clip file: the sticker's centre
 * frame at [frameMs] and the crop, as [FrameExtractor.writeStickerAndThumbnail].
 * Also a seam for tests, which cannot decode a frame.
 */
typealias StickerWriter = suspend (
    video: File,
    frameMs: Long,
    crop: StickerCrop.Crop,
    thumbnail: File,
    sticker: File,
) -> Unit

/** The size the written clip file says it is, or null when it will not say. */
typealias ClipMeasure = suspend (video: File) -> Pair<Int, Int>?

/**
 * Cuts one span of a source video into a clip of its own, with its sticker and
 * thumbnail, and records the clip row.
 *
 * Shared by [TrainSaver] and [LineSaver]: both are several cuts out of one take,
 * and the way a cut is written (measured size, a centred sticker, nothing left
 * on disk if it fails part way) should be the same for both.
 *
 * The sticker is the frame at the midpoint with the default centred crop. Asking
 * the rider to pick and crop one per trick would make tagging several slower
 * than importing the same number of clips, which is what trains and lines exist
 * to avoid; every sticker is editable afterwards from the clip screen.
 */
internal class SegmentClipWriter(
    private val frames: FrameExtractor,
    private val media: MediaStorage,
    private val db: SkativeDatabase,
    private val now: () -> Long,
    private val trim: TrimSpan,
    writeStickers: StickerWriter? = null,
    measure: ClipMeasure? = null,
) {

    private val writeStickers: StickerWriter = writeStickers ?: { video, frameMs, crop, thumbnail, sticker ->
        frames.writeStickerAndThumbnail(
            video = video,
            frameMs = frameMs,
            cropX = crop.x,
            cropY = crop.y,
            cropSize = crop.size,
            thumbnail = thumbnail,
            sticker = sticker,
        )
    }
    private val measure: ClipMeasure = measure ?: { video -> frames.sizeOf(video) }

    suspend fun write(
        sourceUri: Uri,
        source: SourceVideo,
        startMs: Long,
        endMs: Long,
        rotationDegrees: Int = ClipRotation.NONE,
        onStage: (TrainSaveStage, Float) -> Unit,
        trainClip: Boolean = false,
    ): String {
        val clipId = UUID.randomUUID().toString()
        val file = media.clipFile(clipId)
        try {
            onStage(if (trainClip) TrainSaveStage.TRAIN_CLIP else TrainSaveStage.TRIMMING, 0f)
            // The filmer's own quarter turn (§25g), applied the way the
            // single-clip flow applies its own: baked into the exported
            // frames by the same trimmer, once, not re-encoded twice.
            trim(sourceUri, startMs, endMs, file, source.width, source.height, rotationDegrees) { fraction ->
                onStage(if (trainClip) TrainSaveStage.TRAIN_CLIP else TrainSaveStage.TRIMMING, fraction)
            }

            // Measured, not predicted (§7, §20b): the player seeds its
            // letterbox box from the clip row's own width and height, and the
            // encoder is allowed to disagree with the size it was asked for.
            // Null if the file will not say, which is the one honest answer.
            val written = measure(file)

            onStage(TrainSaveStage.STICKER, 0f)
            val durationMs = (endMs - startMs).coerceAtLeast(1)
            val stickerOffsetMs = durationMs / 2
            // Nobody picks a sticker for a train's segments, so the crop is
            // whatever the middle of the frame is -- which is not a fixed
            // fraction: on a 16:9 source a 0.2 origin is a third of the way in.
            // Centred on the *turned* frame: the sticker is decoded off the
            // clip [trim] just wrote, and that file's pixels are already
            // rotated, so a crop centred on the untouched source's shape would
            // be off-centre on a segment that swapped sides.
            val turned = MediaGeometry.orientedSize(source.width, source.height, rotationDegrees)
            val crop = StickerCrop.centred(turned.first, turned.second)
            // The trim comes back on Main (Transformer's listener runs there),
            // and everything after it is disk: two JPEGs, a SHA-256 of the
            // whole clip, and the rows.
            return withContext(Dispatchers.IO) {
                writeStickers(file, stickerOffsetMs, crop, media.thumbFile(clipId), media.stickerFile(clipId))

                // The source row has to exist before the clip's foreign key does.
                val existingSource = db.sourceVideoDao().findBySha256(source.sha256)
                val sourceId = existingSource?.id ?: source.id
                if (existingSource == null) db.sourceVideoDao().upsert(source.toEntity())

                db.clipDao().upsert(
                    trainSegmentClip(
                        clipId = clipId,
                        sourceId = sourceId,
                        startMs = startMs,
                        endMs = endMs,
                        file = file,
                        thumbnail = media.thumbFile(clipId),
                        stickerOffsetMs = stickerOffsetMs,
                        crop = crop,
                        measured = written,
                        sha256 = FileHash.sha256(file),
                        createdAt = now(),
                        rotation = ClipRotation.normalise(rotationDegrees),
                    ).toEntity(),
                )
                clipId
            }
        } catch (failure: Throwable) {
            // The three files are written before the row that names them, so a
            // save that stops here -- a cancelled cut, a full disk, a segment
            // whose source went away -- would otherwise leave a clip on disk
            // that nothing will ever mention again.
            runCatching { media.deletePartial(clipId) }
            throw failure
        }
    }
}
