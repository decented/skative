package dev.forgesworn.skative.media.roll

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Writes one kept roll (decisions-v0.2 §16, §25m).
 *
 * Two destinations, and which one a Keep uses is §25m's decision. A **take**
 * goes to the app's own `takes` directory ([writeTake]): the rider has not yet
 * said whether this window is worth a place in their gallery, and until they
 * do, writing it there is the second copy §25m objects to. The **gallery**
 * ([write]) is still where §19's live move goes the moment it stops, and where
 * [copyToGallery] puts a take the rider did ask to keep --
 * `Movies/Skative/roll-<when>.mp4` through MediaStore, so it survives an
 * uninstall and the rider can find it in their own gallery, and `IS_PENDING`
 * until the write has finished so nothing ever sees half a file.
 *
 * All of it on IO while the ring keeps filling, which is what makes a second
 * Keep ten seconds later possible.
 */
class RollWriter(private val context: Context) {

    data class Written(
        val uri: Uri,
        val displayName: String,
        val durationMs: Long,
        val width: Int,
        val height: Int,
    )

    suspend fun write(kept: RollRecorder.Kept, keptAtMillis: Long): Written = withContext(Dispatchers.IO) {
        val durationMs = kept.plan.durationUs / 1_000L
        val displayName = RollNaming.fileName(keptAtMillis)
        val uri = intoGallery(displayName, RollNaming.capturedAt(keptAtMillis, durationMs)) { descriptor ->
            mux(kept) { MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
        }

        Written(
            uri = uri,
            displayName = displayName,
            durationMs = durationMs,
            width = kept.width,
            height = kept.height,
        )
    }

    /**
     * The same roll, into the app's own file (§25m) instead of the gallery.
     *
     * No MediaStore row and no `IS_PENDING` dance: the file is ours, and the
     * only thing that will ever look at it is the trim step the rider is on
     * their way to. A failed mux takes the half-written file with it, for the
     * same reason [write] takes its pending row back out.
     */
    suspend fun writeTake(kept: RollRecorder.Kept, target: File): Written = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()
        try {
            mux(kept) { MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
        } catch (failure: Throwable) {
            runCatching { target.delete() }
            throw failure
        }

        Written(
            uri = Uri.fromFile(target),
            displayName = target.name,
            durationMs = kept.plan.durationUs / 1_000L,
            width = kept.width,
            height = kept.height,
        )
    }

    /**
     * A take the rider chose to keep, copied into their gallery (§25m's second
     * option, which is what §16 did to every roll).
     *
     * Bytes rather than a re-mux: the file is already the mp4 the ring wrote,
     * and re-muxing it would be a re-encode's worth of work to produce the
     * same thing. Returns where it landed, which is what the source video's
     * row is then pointed at.
     */
    suspend fun copyToGallery(file: File, keptAtMillis: Long, capturedAtMillis: Long): Uri =
        withContext(Dispatchers.IO) {
            intoGallery(RollNaming.fileName(keptAtMillis), capturedAtMillis) { descriptor ->
                // The stream is deliberately not closed: it wraps the
                // descriptor's own file descriptor, which [intoGallery]'s
                // `use` closes, and closing it here would close that twice.
                // `flush` is what a FileOutputStream owes the file instead --
                // it holds no buffer of its own, so this is belt and braces
                // before the descriptor goes.
                val out = FileOutputStream(descriptor.fileDescriptor)
                file.inputStream().use { it.copyTo(out) }
                out.flush()
            }
        }

    /**
     * One pending MediaStore row, filled in by [fill], and taken back out
     * again if that throws.
     *
     * A half-written pending row is invisible in the rider's gallery but still
     * occupies the name and the space, and a row that will not come out of
     * IS_PENDING is worse than no row at all: the file is complete on disk,
     * invisible, and nothing can open it again. So the unpend is inside the
     * guard with the write.
     */
    private fun intoGallery(
        displayName: String,
        capturedAtMillis: Long,
        fill: (ParcelFileDescriptor) -> Unit,
    ): Uri {
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, RollNaming.RELATIVE_PATH)
            put(MediaStore.Video.Media.DATE_TAKEN, capturedAtMillis)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values) ?: error("the gallery would not take a new roll")

        try {
            resolver.openFileDescriptor(uri, "rw")?.use(fill) ?: error("cannot open $uri")
            unpendOrFail {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null,
                    null,
                )
            }
        } catch (failure: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
        return uri
    }

    private fun mux(kept: RollRecorder.Kept, open: () -> MediaMuxer) {
        val muxer = open()
        try {
            muxer.setOrientationHint(kept.orientationHint)
            // The slots the plan uses are the order tracks are added in; the
            // muxer hands back its own indices, and this is where the two meet.
            val trackIndices = HashMap<Int, Int>()
            kept.plan.videoSlot?.let { slot -> trackIndices[slot] = muxer.addTrack(kept.videoFormat) }
            val audioFormat = kept.audioFormat
            if (kept.plan.audioSlot != null && audioFormat != null) {
                trackIndices[kept.plan.audioSlot] = muxer.addTrack(audioFormat)
            }
            muxer.start()

            val info = MediaCodec.BufferInfo()
            kept.plan.writes.forEach { write ->
                val track = trackIndices[write.trackSlot] ?: return@forEach
                val sample = write.sample
                info.set(0, sample.bytes.size, sample.ptsUs, muxerFlags(sample.flags))
                muxer.writeSampleData(track, ByteBuffer.wrap(sample.bytes), info)
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
        }
    }

    /**
     * The muxer only understands the keyframe flag; the codec's own
     * end-of-stream and partial-frame bits mean nothing to a file and confuse
     * some devices' muxers when they arrive.
     */
    private fun muxerFlags(codecFlags: Int): Int =
        if (codecFlags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
}

/**
 * Takes a finished roll out of `IS_PENDING`, and throws if the gallery will
 * not have it.
 *
 * [unpend] returns the number of rows it updated, as `ContentResolver.update`
 * does. Nought is the case that used to pass silently: the mux finished, the
 * file is whole on disk, and the row it lives in is still pending -- which
 * means invisible in the rider's gallery, unopenable, and still holding the
 * name and the space. [RollLibrary] would register it and nothing could ever
 * play it. Throwing puts the Keep on the failure path that already takes the
 * row back out (§16).
 */
internal inline fun unpendOrFail(unpend: () -> Int) {
    val rows = unpend()
    if (rows <= 0) error("the gallery would not finish the new roll")
}
