package dev.forgesworn.skative.media

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import dev.forgesworn.skative.core.SourceVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Turns a Uri from the system photo picker into a [SourceVideo] record: the
 * file's sha256, when it was filmed, how long it is and how big. The file
 * itself is never copied (decisions-v0.2 §7) — only this record survives.
 */
class VideoImporter(private val context: Context) {

    suspend fun import(uri: Uri, now: Long = System.currentTimeMillis()): SourceVideo =
        withContext(Dispatchers.IO) {
            takePersistablePermission(uri)

            val sha256 = sha256Of(uri)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durationMs = retriever.longMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: 0L
                val rawWidth = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) ?: 0
                val rawHeight = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) ?: 0
                val rotation = retriever.intMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) ?: 0
                val (width, height) = MediaGeometry.orientedSize(rawWidth, rawHeight, rotation)

                val capturedAt = CaptureDateParser.firstUsable(
                    listOf(
                        CaptureDateParser.parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)),
                        mediaStoreTime(uri, MediaStore.Video.Media.DATE_TAKEN, millis = true),
                        mediaStoreTime(uri, MediaStore.Video.Media.DATE_MODIFIED, millis = false),
                    ),
                )

                SourceVideo(
                    id = UUID.randomUUID().toString(),
                    sha256 = sha256,
                    capturedAt = capturedAt,
                    durationMs = durationMs,
                    width = width,
                    height = height,
                    // MediaMetadataRetriever exposes no make/model keys; the
                    // fields stay for imports that can supply them later.
                    deviceMake = null,
                    deviceModel = null,
                    contentUri = uri.toString(),
                )
            } finally {
                runCatching { retriever.release() }
            }
        }

    /** Streams the file so a long clip never lands in memory. */
    private fun sha256Of(uri: Uri): String =
        context.contentResolver.openInputStream(uri)?.use(FileHash::sha256)
            ?: error("cannot open $uri")

    /**
     * Photo picker grants are one-shot, so this usually fails; when the rider
     * picked through a document provider it succeeds and the clip stays
     * readable across restarts.
     */
    private fun takePersistablePermission(uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { Log.d(TAG, "No persistable permission (${it.javaClass.simpleName})") }
    }

    private fun mediaStoreTime(uri: Uri, column: String, millis: Boolean): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val index = cursor.getColumnIndex(column)
            if (index < 0) return@use null
            val raw = cursor.getLong(index)
            if (raw <= 0L) null else if (millis) raw else raw * 1000L
        }
    }.getOrNull()

    private fun MediaMetadataRetriever.longMetadata(key: Int): Long? =
        extractMetadata(key)?.toLongOrNull()

    private fun MediaMetadataRetriever.intMetadata(key: Int): Int? =
        extractMetadata(key)?.toIntOrNull()

    private companion object {
        const val TAG = "VideoImporter"
    }
}
