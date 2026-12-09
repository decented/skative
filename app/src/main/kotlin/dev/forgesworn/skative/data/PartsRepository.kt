package dev.forgesworn.skative.data

import android.net.Uri
import dev.forgesworn.skative.data.db.PartEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.media.FrameExtractor
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.media.PartItem
import dev.forgesworn.skative.media.PartPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** The source relation stays local; a publisher chooses which addresses this audience can see. */
@Serializable
data class PartSourceChapter(val claimId: String, val startMs: Long, val endMs: Long, val label: String, val sport: String, val trickId: String)

/** [notForU18] is the source clip's own flag: a part made from it inherits it and the rider cannot clear it. */
data class PartSourceInfo(val label: String, val trickId: String, val notForU18: Boolean = false)
data class PartSaveRequest(val owner: String, val title: String, val sport: String, val plan: PartPlan, val sources: Map<String, PartSourceInfo>)

fun interface PartSaver { suspend fun save(file: File, request: PartSaveRequest): String }

class PartsRepository(
    private val db: SkativeDatabase,
    private val media: MediaStorage,
    private val frames: FrameExtractor,
    private val now: () -> Long = System::currentTimeMillis,
) : PartSaver {
    override suspend fun save(file: File, request: PartSaveRequest): String = withContext(Dispatchers.IO) {
        require(request.title.trim().isNotEmpty() && request.title.length <= 200)
        require(Regex("^[0-9a-fA-F]{64}$").matches(request.owner))
        require(file.isFile && file.length() > 0)
        val id = UUID.randomUUID().toString()
        val destination = media.partFile(id)
        val poster = media.partPosterFile(id)
        try {
            // The exporter writes cache/shared-out; saved parts must survive a cache sweep.
            file.copyTo(destination, overwrite = false)
            val actual = frames.poster(Uri.fromFile(destination))
            actual.frame?.let { bitmap ->
                try { poster.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) } }
                finally { bitmap.recycle() }
            }
            val chapters = request.plan.items.mapIndexedNotNull { index, item ->
                val video = item as? PartItem.Video ?: return@mapIndexedNotNull null
                val timing = request.plan.timings[index]
                val source = request.sources.getValue(video.claimId)
                PartSourceChapter(video.claimId, timing.startMs, timing.endMs, source.label,
                    request.sport, source.trickId)
            }
            require(chapters.isNotEmpty())
            // A part is not safer than the clips in it: any flagged source flags the part.
            val inheritsU18 = chapters.any { request.sources.getValue(it.claimId).notForU18 }
            db.partDao().upsert(PartEntity(
                id = id, ownerPubkey = request.owner.lowercase(), title = request.title.trim(), sport = request.sport,
                filePath = destination.absolutePath, posterPath = poster.takeIf(File::isFile)?.absolutePath,
                durationMs = actual.durationMs.takeIf { it > 0 } ?: request.plan.totalDurationMs,
                width = actual.width.takeIf { it > 0 } ?: request.plan.outputWidth,
                height = actual.height.takeIf { it > 0 } ?: request.plan.outputHeight,
                chapters = Json.encodeToString(chapters), hasMusic = request.plan.hasTrack, notForU18 = inheritsU18,
                renderSha256 = destination.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) },
                visibility = "PRIVATE", createdAt = now(),
            ))
            // The exporter's copy in cache/shared-out is a full second copy of the footage; the saved
            // part owns its own, so the cache copy goes as soon as the save has landed (never on failure).
            if (file.absoluteFile != destination.absoluteFile) file.delete()
            id
        } catch (failure: Throwable) {
            withContext(NonCancellable) { db.partDao().delete(id); destination.delete(); poster.delete() }
            throw failure
        }
    }
}
