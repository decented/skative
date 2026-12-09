package dev.forgesworn.skative.data

import androidx.room.withTransaction
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.TrainWithSegments
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A train and its segments, in timeline order. */
data class TrainDetail(val train: Train, val segments: List<TrainSegment>) {

    /** The whole train's span of the source video, or null for a train with no segments. */
    val startMs: Long get() = segments.minOfOrNull { it.startMs } ?: 0
    val endMs: Long get() = segments.maxOfOrNull { it.endMs } ?: 0

    val riderCount: Int get() = segments.map { it.riderPubkey?.lowercase() }.distinct().size
}

/**
 * Trains, and nothing else (decisions-v0.2 §15).
 *
 * Deliberately separate from [ScrapbookRepository] rather than more methods on
 * it: a train is the filmer's *record of an afternoon*, and the scrapbook is
 * what the rider has landed. Deleting a train must not take anybody's claims
 * with it, and keeping the two apart is what makes that obvious rather than
 * something to remember.
 */
class TrainsRepository(private val db: SkativeDatabase) {

    fun observeTrains(sport: Sport): Flow<List<TrainDetail>> =
        db.trainDao().observeBySport(sport.id).map { rows -> rows.map { it.toDetail() } }

    fun observeAllTrains(): Flow<List<TrainDetail>> =
        db.trainDao().observeAll().map { rows -> rows.map { it.toDetail() } }

    fun observeTrain(trainId: String): Flow<TrainDetail?> =
        db.trainDao().observeById(trainId).map { it?.toDetail() }

    suspend fun train(trainId: String): TrainDetail? = db.trainDao().byId(trainId)?.toDetail()

    /**
     * Writes the train and every segment of it in one transaction, before any
     * trimming has happened.
     *
     * All of it lands or none of it does, and it lands *first*: a save that
     * dies half way through the trims must leave a train the rider can come
     * back to and retry, not five files and no record of what they were for.
     *
     * The source row goes in the same transaction, reusing the row of the same
     * video if there is one (the train then names *that* id, not [source]'s
     * fresh one), so a train always names a row that exists. Returns that
     * source: cut from it, not from [source].
     */
    suspend fun save(train: Train, segments: List<TrainSegment>, source: SourceVideo): SourceVideo =
        db.withTransaction {
            val resolved = db.resolveSource(source)
            db.trainDao().insert(train.copy(sourceVideoId = resolved.id).toEntity())
            db.trainSegmentDao().upsertAll(segments.map { it.toEntity() })
            resolved
        }

    suspend fun updateSegment(segment: TrainSegment) = db.trainSegmentDao().upsert(segment.toEntity())

    suspend fun segment(segmentId: String): TrainSegment? = db.trainSegmentDao().byId(segmentId)?.toDomain()

    /**
     * Changes a train that already exists, and only the columns it holds.
     *
     * Never a REPLACE. `train_segments` cascades on `trains`, so rewriting the
     * row would delete every segment of the run -- which is what used to
     * happen the moment a save wrote back the whole-run clip id, leaving the
     * rider a train with nobody in it and a Retry that had nothing to retry.
     */
    suspend fun updateTrain(train: Train) {
        val row = train.toEntity()
        db.trainDao().updateDetails(
            id = row.id,
            sport = row.sport,
            spotId = row.spotId,
            contextId = row.contextId,
            sessionId = row.sessionId,
            clipId = row.clipId,
            visibility = row.visibility,
            publishedAt = row.publishedAt,
            videoEventId = row.videoEventId,
            videoKind = row.videoKind,
            brandIds = row.brandIds,
        )
    }

    /** The whole-run clip, the moment the trim has been written (§15's save). */
    suspend fun setTrainClip(trainId: String, clipId: String) = db.trainDao().setClipId(trainId, clipId)

    /**
     * Forgets a train, and only the train.
     *
     * The segments go with it (the row's cascade), and the claims they became
     * do not: those are the rider's, and they were landed whether or not
     * anybody keeps the filmer's notes about the run. The queued offers do go,
     * because an offer for a segment that no longer exists can only fail.
     */
    suspend fun delete(trainId: String) = db.withTransaction {
        db.trainSegmentDao().forTrain(trainId).forEach { db.outboxDao().deleteForClaim(it.id) }
        db.trainDao().delete(trainId)
    }

    private fun TrainWithSegments.toDetail(): TrainDetail = TrainDetail(
        train = train.toDomain(),
        segments = segments.map { it.toDomain() }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.id })),
    )
}
