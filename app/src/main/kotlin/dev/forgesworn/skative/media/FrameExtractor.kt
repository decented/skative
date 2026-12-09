package dev.forgesworn.skative.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import dev.forgesworn.skative.core.Clip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The facts the add-clip pick step needs about a video it has deliberately
 * not imported yet: a frame to show, how long it runs, and the shape it will
 * play at -- [width] and [height] already carry the file's own rotation
 * metadata ([MediaGeometry.orientedSize]), the same way [VideoImporter]
 * records a source's, so the candidate preview can shape its box to the video
 * instead of assuming landscape. Zero when the retriever could not say, which
 * the preview reads as "shape not known yet" rather than a 0x0 video.
 */
data class VideoPoster(val frame: Bitmap?, val durationMs: Long, val width: Int = 0, val height: Int = 0)

/**
 * Pulls still frames out of a video with MediaMetadataRetriever: the filmstrip
 * behind the trim slider, the clip's thumbnail, and the square sticker crop.
 * Every call that reads a frame is suspending and moves itself to the IO
 * dispatcher. The two that are not -- [openSession], which touches nothing,
 * and [FrameSession.close], which may hand a retriever back -- run where the
 * caller stands, and [FrameSession.close] says what that means for it.
 *
 * [context] is only ever needed to resolve a content URI -- the picker's. A
 * file on the app's own disk is opened by path, so a caller that only ever
 * measures or re-cuts clips this app wrote can use [forFiles] and needs no
 * Context of its own.
 */
class FrameExtractor internal constructor(
    private val context: Context?,
    /**
     * Where an open retriever comes from. Production always makes a real one;
     * a test substitutes its own so that "how many times was this file
     * opened" is a question the test can answer, which is the whole point of
     * [openSession].
     */
    private val retrievers: () -> MediaMetadataRetriever,
) {

    constructor(context: Context?) : this(context, ::MediaMetadataRetriever)

    /**
     * One open of one video, for a screen that then asks it for frame after
     * frame: the sticker step's scrub and the trim filmstrip.
     *
     * The one-shot calls below open and release the file per frame, which is
     * right for a caller that wants one frame and wrong for a finger on a
     * slider -- on a `content://` URI each open is a resolver round trip and a
     * fresh parse of the container, which is what makes the sticker preview
     * arrive after the finger has stopped. A session pays that once.
     *
     * The caller owns it and must [FrameSession.close] it; nothing else will.
     */
    fun openSession(source: Uri): FrameSession = FrameSession(source, ::openRetriever)

    /** Evenly spaced small frames across a range, for the trim filmstrip. */
    suspend fun filmstrip(
        source: Uri,
        startMs: Long,
        endMs: Long,
        frames: Int = DEFAULT_FILMSTRIP_FRAMES,
        maxSize: Int = FILMSTRIP_SIZE,
        /** The rider's own quarter turn, so the strip shows what the clip will be. */
        rotationDegrees: Int = ClipRotation.NONE,
    ): List<Bitmap> = withContext(Dispatchers.IO) {
        val times = MediaGeometry.filmstripTimesMs(startMs, endMs, frames)
        withRetriever(source) { retriever ->
            times.mapNotNull { timeMs ->
                coroutineContext.ensureActive()
                retriever.scaledFrame(timeMs, maxSize)?.turned(rotationDegrees)
            }
        }
    }

    /**
     * One frame, scaled to fit [maxSize], for the sticker picker preview.
     * [precise] false takes the nearest keyframe, which is fast enough to keep
     * up with a finger on the scrub slider; true decodes the exact frame.
     */
    suspend fun frameAt(
        source: Uri,
        timeMs: Long,
        maxSize: Int = PREVIEW_SIZE,
        precise: Boolean = true,
        /** The rider's own quarter turn, so the crop is dragged over the frame they will get. */
        rotationDegrees: Int = ClipRotation.NONE,
    ): Bitmap? = withContext(Dispatchers.IO) {
        withRetriever(source) { it.scaledFrame(timeMs, maxSize, precise)?.turned(rotationDegrees) }
    }

    /**
     * A candidate's poster frame and how long it runs, from one open of the file.
     *
     * The pick step shows several videos it has not imported -- under §7 the
     * hash and the metadata record *are* the import, and none of that runs
     * until the rider confirms -- so all it may cost is one retriever per
     * video, answering both questions at once. Asking separately would open
     * each file twice for a strip the rider scrolls past in a second.
     *
     * [atMs] is a wish, not a demand: a two-second attempt has no frame one
     * second in that says anything, so a short video is sampled at its middle.
     */
    suspend fun poster(source: Uri, atMs: Long = POSTER_MS): VideoPoster = withContext(Dispatchers.IO) {
        withRetriever(source) { retriever ->
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val at = if (durationMs > 0) minOf(atMs, durationMs / 2) else atMs
            // A poster has to size a box either way, so an unknown shape
            // reads as 0x0 rather than null -- see VideoPoster's doc comment.
            val (width, height) = retriever.orientedVideoSize() ?: (0 to 0)
            VideoPoster(retriever.scaledFrame(at, POSTER_SIZE, precise = false), durationMs, width, height)
        }
    }

    /**
     * Writes the clip's full thumbnail frame and its square sticker crop.
     * Returns the two files, thumbnail first.
     */
    suspend fun writeStickerAndThumbnail(
        video: File,
        frameMs: Long,
        cropX: Float,
        cropY: Float,
        cropSize: Float,
        thumbnail: File,
        sticker: File,
    ): Pair<File, File> = withContext(Dispatchers.IO) {
        val uri = Uri.fromFile(video)
        // The rider is shown this sentence verbatim on the save-failed card,
        // so it is about their clip rather than about a millisecond offset
        // into a file whose name they have never seen.
        val frame = withRetriever(uri) { it.scaledFrame(frameMs, THUMBNAIL_SIZE) }
            ?: error("Skative could not read a frame from this clip.")

        thumbnail.parentFile?.mkdirs()
        sticker.parentFile?.mkdirs()
        frame.writeJpeg(thumbnail, quality = THUMBNAIL_QUALITY)

        val rect = StickerCrop.rectFor(frame.width, frame.height, cropX, cropY, cropSize)
        val cropped = Bitmap.createBitmap(frame, rect.left, rect.top, rect.width, rect.height)
        val square = cropped.scaleTo(STICKER_SIZE, STICKER_SIZE)
        square.writeJpeg(sticker, quality = STICKER_QUALITY)

        if (square !== cropped) cropped.recycle()
        square.recycle()
        frame.recycle()
        thumbnail to sticker
    }

    /**
     * The written clip's own size, as a player will show it.
     *
     * Read back off the file rather than predicted from the source, because
     * the encoder is allowed to disagree: Media3 always encodes landscape and
     * says "portrait" with a rotation hint, and a device whose encoder cannot
     * do the requested size falls back to one it can. A `dim` that named the
     * size we asked for rather than the one we got is exactly what makes
     * another client letterbox the clip, so the number that gets published is
     * the number that is in the file (decisions-v0.2 §14).
     *
     * Null when the file cannot be read, which is survivable everywhere: a
     * clip with no dimensions recorded publishes no `dim` at all, which is
     * honest, and the row can be measured again later.
     */
    suspend fun sizeOf(video: File): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        runCatching {
            withRetriever(Uri.fromFile(video)) { retriever -> retriever.orientedVideoSize() }
        }.getOrNull()
    }

    /**
     * The video's length in milliseconds, or null when the file cannot be
     * read -- the caller has an estimate to fall back on.
     */
    suspend fun durationOf(video: File): Long? = withContext(Dispatchers.IO) {
        runCatching {
            withRetriever(Uri.fromFile(video)) { retriever ->
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            }
        }.getOrNull()?.takeIf { it > 0 }
    }

    private fun MediaMetadataRetriever.intMetadata(key: Int): Int? = extractMetadata(key)?.toIntOrNull()

    /**
     * The video's own width and height, oriented by its rotation metadata
     * ([MediaGeometry.orientedSize]) -- null when the retriever could not say
     * either dimension. [poster] and [sizeOf] each read this the same way and
     * apply their own convention for "unknown" (0x0 for a poster that has to
     * size a box regardless; null for a size that gets published in a claim's
     * `dim` or left out).
     */
    private fun MediaMetadataRetriever.orientedVideoSize(): Pair<Int, Int>? {
        val width = intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: 0
        val height = intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: 0
        val rotation = intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0
        return if (width > 0 && height > 0) MediaGeometry.orientedSize(width, height, rotation) else null
    }

    /** Re-cuts the sticker for a clip whose frame or crop the rider changed. */
    suspend fun rewriteSticker(clip: Clip, storage: MediaStorage): Pair<File, File> =
        writeStickerAndThumbnail(
            video = File(clip.filePath),
            frameMs = clip.stickerFrameMs,
            cropX = clip.stickerCropX,
            cropY = clip.stickerCropY,
            cropSize = clip.stickerCropSize,
            thumbnail = storage.thumbFile(clip.id),
            sticker = storage.stickerFile(clip.id),
        )

    private inline fun <T> withRetriever(source: Uri, block: (MediaMetadataRetriever) -> T): T {
        val retriever = openRetriever(source)
        return try {
            block(retriever)
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * A retriever with [source] already set as its data source, for one frame
     * ([withRetriever]) or for a whole session ([openSession]). Releases its
     * own retriever if opening the source is what failed, so a bad URI costs
     * no handle either way.
     */
    private fun openRetriever(source: Uri): MediaMetadataRetriever {
        val retriever = retrievers()
        try {
            // A file is opened by path: that is what a scrapbook clip is, and
            // it is the whole reason a repository can read one without holding
            // a Context. Everything else goes through the resolver.
            val path = source.path.takeIf { source.scheme == null || source.scheme == "file" }
            val resolver = context
            when {
                path != null -> retriever.setDataSource(path)
                resolver != null -> retriever.setDataSource(resolver, source)
                else -> error("this FrameExtractor can only read files, and $source is not one")
            }
        } catch (failure: Throwable) {
            runCatching { retriever.release() }
            throw failure
        }
        return retriever
    }

    private fun Bitmap.writeJpeg(file: File, quality: Int) {
        FileOutputStream(file).use { out -> compress(Bitmap.CompressFormat.JPEG, quality, out) }
    }

    companion object {
        /**
         * A reader for clips this app wrote, with no Context to hand.
         *
         * A scrapbook clip is a plain file on the app's own disk, and
         * MediaMetadataRetriever opens one by path -- no ContentResolver, so
         * no Context. The repositories that measure or re-cut a clip they have
         * just written -- an accepted offer (§15), a train's segment -- have
         * none of their own, and a content URI never reaches them.
         */
        fun forFiles(): FrameExtractor = FrameExtractor(context = null)

        const val DEFAULT_FILMSTRIP_FRAMES = 12

        /** Far enough in to be past the run-up, near enough to be in every clip. */
        const val POSTER_MS = 1_000L
        const val STICKER_SIZE = 600
        const val FILMSTRIP_SIZE = 200

        /** A strip thumbnail, at the density of a phone that has to tell two tries apart. */
        private const val POSTER_SIZE = 480

        /** The sticker preview the rider settles on, and drags the crop over. */
        const val PREVIEW_SIZE = 720

        /**
         * The sticker preview while the scrub slider is still moving.
         *
         * Half the settled size is a quarter of the pixels to decode, scale
         * and hand to Compose, and at the size that box is drawn on a phone
         * the difference is not visible until the finger stops -- which is
         * exactly when the precise pass replaces it. This is the "decode at a
         * smaller size while dragging" half of the 2026-09-10 field report;
         * the crop is stored as fractions of the frame (§2 item 6), so the
         * square does not move when the two sizes swap.
         */
        const val DRAG_PREVIEW_SIZE = 360
        private const val THUMBNAIL_SIZE = 1080
        private const val THUMBNAIL_QUALITY = 85
        private const val STICKER_QUALITY = 90
    }
}

/**
 * One frame, no bigger than [maxSize] on its longest side.
 *
 * Scaled by the decoder rather than after the fact: a filmstrip cell is
 * 200 px and a 4K frame decoded whole is 33 MB of bitmap, so twelve cells
 * used to mean four hundred megabytes allocated and thrown away for a row
 * of thumbnails. `getScaledFrameAtTime` is allowed to fail where the
 * unscaled call succeeds, so the slow path is still there behind it.
 */
private fun MediaMetadataRetriever.scaledFrame(
    timeMs: Long,
    maxSize: Int,
    precise: Boolean = true,
): Bitmap? {
    val timeUs = timeMs * 1_000L
    val option = if (precise) {
        MediaMetadataRetriever.OPTION_CLOSEST
    } else {
        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
    }
    val scaled = scaledOrNull(timeUs, option, maxSize)
        ?: scaledOrNull(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxSize)
    if (scaled != null) return scaled.shrunkTo(maxSize)

    val full = getFrameAtTime(timeUs, option)
        ?: getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        ?: return null
    return full.shrunkTo(maxSize)
}

private fun MediaMetadataRetriever.scaledOrNull(timeUs: Long, option: Int, maxSize: Int): Bitmap? =
    runCatching { getScaledFrameAtTime(timeUs, option, maxSize, maxSize) }.getOrNull()

/** A no-op when the frame is already inside the cap, which the scaled path usually leaves it. */
private fun Bitmap.shrunkTo(maxSize: Int): Bitmap {
    val longest = max(width, height)
    if (longest <= maxSize) return this
    val scale = maxSize.toFloat() / longest
    val smaller = scaleTo((width * scale).roundToInt(), (height * scale).roundToInt())
    if (smaller !== this) recycle()
    return smaller
}

/**
 * The frame as the rider has turned it.
 *
 * The trim step's rotation is a fact about the clip that will be written,
 * not a fact about the source, so every still the add-clip flow shows --
 * the filmstrip cells and the frame the sticker square is dragged over --
 * has to be turned to match, or the rider is choosing a crop on a picture
 * that is not the one they are cutting. A no-op at upright, which is the
 * usual case and must cost nothing.
 */
private fun Bitmap.turned(degrees: Int): Bitmap {
    val turn = ClipRotation.normalise(degrees)
    if (turn == ClipRotation.NONE) return this
    val matrix = Matrix().apply { postRotate(turn.toFloat()) }
    val rotated = Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
    if (rotated !== this) recycle()
    return rotated
}

private fun Bitmap.scaleTo(width: Int, height: Int): Bitmap =
    if (this.width == width && this.height == height) {
        this
    } else {
        Bitmap.createScaledBitmap(this, max(1, width), max(1, height), true)
    }

/**
 * One open of one video, held while a screen works its way along it.
 *
 * MediaMetadataRetriever is expensive to open on a `content://` URI and cheap
 * to ask again, so the sticker scrub and the trim filmstrip -- both of which
 * ask for frame after frame out of the same file -- hold one of these instead
 * of opening the file per frame. Made by [FrameExtractor.openSession].
 *
 * The file is not opened until the first frame is asked for, so opening a
 * session for a step the rider never reaches costs nothing. One retriever
 * cannot serve two decodes at once, so calls are serialised; [close] never
 * waits for one, it only makes sure the handle goes when the decode in flight
 * lets go of it. After [close] every call answers "nothing", which is what a
 * decode that lands after its screen has gone should say.
 */
class FrameSession internal constructor(
    private val source: Uri,
    private val open: (Uri) -> MediaMetadataRetriever,
) {

    private val lock = Mutex()
    private var retriever: MediaMetadataRetriever? = null

    @Volatile
    private var closed = false

    /** As [FrameExtractor.frameAt], on the file this session already has open. */
    suspend fun frameAt(
        timeMs: Long,
        maxSize: Int = FrameExtractor.PREVIEW_SIZE,
        precise: Boolean = true,
        rotationDegrees: Int = ClipRotation.NONE,
    ): Bitmap? = use { it.scaledFrame(timeMs, maxSize, precise)?.turned(rotationDegrees) }

    /** As [FrameExtractor.filmstrip], on the file this session already has open. */
    suspend fun filmstrip(
        startMs: Long,
        endMs: Long,
        frames: Int = FrameExtractor.DEFAULT_FILMSTRIP_FRAMES,
        maxSize: Int = FrameExtractor.FILMSTRIP_SIZE,
        rotationDegrees: Int = ClipRotation.NONE,
    ): List<Bitmap> {
        val times = MediaGeometry.filmstripTimesMs(startMs, endMs, frames)
        // A cell at a time, rather than the whole strip inside one [use]:
        // holding the retriever for all twelve would make a scrub wait for a
        // strip it does not care about, and would keep [close] from taking the
        // handle back until the last cell. A strip cut short by a close comes
        // back as the cells that were decoded before it, which is what the
        // caller can honestly draw.
        return times.mapNotNull { timeMs ->
            coroutineContext.ensureActive()
            use { it.scaledFrame(timeMs, maxSize)?.turned(rotationDegrees) }
        }
    }

    /**
     * Gives the file back. Idempotent, safe from any thread, and it never
     * waits for a decode: one already running owns the retriever and releases
     * it on its way out.
     *
     * **Call it off the main thread.** When no decode is running this is the
     * call that releases the retriever, and releasing one is a round trip to
     * the media extractor process. It is not suspending, because it has to be
     * callable from `onCleared`; the caller is the one that knows which scope
     * outlives the screen, so the caller picks the thread.
     */
    fun close() {
        closed = true
        if (lock.tryLock()) {
            try {
                releaseHeld()
            } finally {
                lock.unlock()
            }
        }
    }

    private suspend fun <T> use(block: suspend (MediaMetadataRetriever) -> T): T? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (closed) return@withLock null
            val held = retriever ?: open(source).also { retriever = it }
            try {
                block(held)
            } finally {
                // [close] could not take the handle while this decode held it.
                if (closed) releaseHeld()
            }
        }
    }

    private fun releaseHeld() {
        retriever?.let { runCatching { it.release() } }
        retriever = null
    }
}
