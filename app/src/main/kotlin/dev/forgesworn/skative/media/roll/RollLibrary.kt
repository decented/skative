package dev.forgesworn.skative.media.roll

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.media.MediaStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * What a kept roll becomes once it is a file: a [SourceVideo] the add-clip
 * flow can trim from, and a thumbnail for the "Your rolls" shelf
 * (decisions-v0.2 §16).
 *
 * The hash and the dimensions are read back out of the written file rather
 * than assumed from the encoder's settings -- the file is the thing a claim
 * will reference, and a `dim` that disagrees with it makes every other client
 * letterbox the clip.
 */
class RollLibrary(private val context: Context, private val storage: MediaStorage) {

    /**
     * [deviceMake] and [deviceModel] are handed in rather than read from
     * `Build` here: a roll's device is this phone and there is no reason for
     * the row to say "unknown", but a class that reads static Android state
     * cannot be exercised anywhere but on a device.
     */
    suspend fun register(
        written: RollWriter.Written,
        keptAtMillis: Long,
        deviceMake: String?,
        deviceModel: String?,
        /**
         * What kind of take this was: [SourceOrigin.ROLL] off the ring, or
         * [SourceOrigin.LIVE] for a game of SKATE's one-take move (§19).
         *
         * A parameter rather than two classes, because the file, the hash and
         * the gallery row are identical either way -- only the reason it
         * exists differs, and that is exactly what the column records.
         */
        origin: String = SourceOrigin.ROLL,
        /**
         * The id the row will carry, when the caller has already used it for
         * something (§25m names a take's file after its source video, so the
         * sweep can tell which take is which). Minted here otherwise.
         */
        id: String = UUID.randomUUID().toString(),
    ): SourceVideo =
        withContext(Dispatchers.IO) {
            val sha256 = context.contentResolver.openInputStream(written.uri)?.use(FileHash::sha256)
                ?: error("cannot read back ${written.uri}")

            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, written.uri)
                val durationMs = retriever.long(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?: written.durationMs
                val rawWidth = retriever.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: written.width
                val rawHeight = retriever.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: written.height
                val rotation = retriever.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0
                val (width, height) = MediaGeometry.orientedSize(rawWidth, rawHeight, rotation)

                writeThumbnail(retriever, storage.rollThumbFile(id))

                SourceVideo(
                    id = id,
                    sha256 = sha256,
                    // The tap ends the roll; the footage is the seconds before it.
                    capturedAt = RollNaming.capturedAt(keptAtMillis, durationMs),
                    durationMs = durationMs,
                    width = width,
                    height = height,
                    deviceMake = deviceMake,
                    deviceModel = deviceModel,
                    contentUri = written.uri.toString(),
                    origin = origin,
                )
            } finally {
                runCatching { retriever.release() }
            }
        }

    /** The shelf's picture. Missing is survivable: the shelf falls back to a placeholder. */
    private fun writeThumbnail(retriever: MediaMetadataRetriever, target: File) {
        runCatching {
            val frame = retriever.getScaledFrameAtTime(
                0L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_SIZE,
                THUMB_SIZE,
            ) ?: return
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { out -> frame.compress(Bitmap.CompressFormat.JPEG, THUMB_QUALITY, out) }
        }
    }

    /** Where a roll's shelf thumbnail lives, if one was written. */
    fun thumbnailFor(sourceVideoId: String): File = storage.rollThumbFile(sourceVideoId)

    /** Whether the file behind a roll is still there (the rider can delete it from their gallery). */
    fun stillThere(contentUri: String?): Boolean {
        val uri = contentUri?.let(Uri::parse) ?: return false
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    /**
     * Whether [file] opens as a video with a length (§38c): what decides
     * whether a take that keeps failing to register is footage or the
     * remains of a mux the process died inside.
     */
    fun decodes(file: File): Boolean = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            (retriever.long(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: 0L) > 0L
        } finally {
            retriever.release()
        }
    }.getOrDefault(false)

    private fun MediaMetadataRetriever.long(key: Int): Long? = extractMetadata(key)?.toLongOrNull()

    private fun MediaMetadataRetriever.int(key: Int): Int? = extractMetadata(key)?.toIntOrNull()

    private companion object {
        const val THUMB_SIZE = 320
        const val THUMB_QUALITY = 85
    }
}
