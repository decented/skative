package dev.forgesworn.skative.data

import androidx.room.withTransaction
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toDomainOrNull
import dev.forgesworn.skative.data.db.toEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** What became of a delete that was asked to take the line's clips too. */
data class LineDeleteResult(val deletedClaims: Int, val keptClaims: List<String>)

/**
 * Lines, and nothing else (decisions-v0.2 §25o): the same rider's several
 * tricks cut from one take. Beside [TrainsRepository] rather than inside it, for
 * the same reason it is beside [ScrapbookRepository]: a line is the rider's
 * record of a take, and the claims are what they landed.
 */
class LinesRepository(
    private val db: SkativeDatabase,
    /** Removes a clip's files, as [ScrapbookRepository.deleteClaim] does for one it orphans. */
    private val deleteClipFiles: (Clip) -> Unit = {},
) {

    fun observeLines(): Flow<List<Line>> =
        db.lineDao().observeAll().map { rows -> rows.mapNotNull { it.toDomainOrNull() } }

    fun observeLine(lineId: String): Flow<Line?> =
        db.lineDao().observeById(lineId).map { it?.toDomainOrNull() }

    suspend fun line(lineId: String): Line? = db.lineDao().byId(lineId)?.toDomainOrNull()

    /**
     * Writes the line and every trick of it in one transaction, **before** any
     * trimming: a save that dies half way through the cuts must leave a line the
     * rider can come back to and finish, not several clips and no record of what
     * they were cut from.
     *
     * The source row goes in the same transaction, reusing the row of the same
     * video if there is one (the line then names *that* id, not [source]'s fresh
     * one), so a line always names a row that exists. Returns that source: cut
     * from it, not from [source].
     */
    suspend fun save(line: Line, source: SourceVideo): SourceVideo = db.withTransaction {
        val resolved = db.resolveSource(source)
        db.lineDao().insert(line.copy(sourceVideoId = resolved.id).toEntity())
        db.lineSegmentDao().upsertAll(line.segments.map { it.toEntity(line.id) })
        resolved
    }

    suspend fun updateSegment(lineId: String, segment: LineSegment) =
        db.lineSegmentDao().upsert(segment.toEntity(lineId))

    suspend fun segment(segmentId: String): LineSegment? = db.lineSegmentDao().byId(segmentId)?.toDomain()

    /** How many tricks the line has, for a clip sheet's "Part of a line (3 tricks)". */
    suspend fun trickCount(lineId: String): Int = db.lineDao().trickCount(lineId)

    /**
     * Forgets a line and nothing else. **The default**: its tricks are claims the
     * rider landed, and they stay in the Bag; they just stop saying they are
     * part of a line. The segments go with the row (the cascade).
     */
    suspend fun delete(lineId: String) {
        val orphans = db.withTransaction { deleteRows(lineId) }
        // After the transaction, as ScrapbookRepository.deleteClaim does: a
        // file is not rolled back with the rows.
        orphans.forEach(deleteClipFiles)
    }

    /**
     * The delete itself. Returns the clips it removed because nothing owned
     * them any more: a segment that has a clip and no claim is a cut whose
     * claim write failed (or whose process died), and with the segment gone
     * its clip row and files would be unreachable for good (review P3-1).
     * A clip some claim still points at is left to that claim's own delete.
     */
    private suspend fun deleteRows(lineId: String): List<Clip> {
        val sessionId = db.lineDao().byId(lineId)?.line?.sessionId
        val orphans = db.lineSegmentDao().forLine(lineId)
            .filter { it.claimId == null }
            .mapNotNull { it.clipId }
            .distinct()
            .filter { db.claimDao().forClip(it).isEmpty() }
            .mapNotNull { db.clipDao().byId(it)?.toDomain() }
        db.claimDao().clearLine(lineId)
        db.lineDao().delete(lineId)
        // The heading stays while anything is still filed under it, the test
        // ScrapbookRepository.deleteClaim applies; a line with no saved tricks
        // may have been the only thing under it.
        if (sessionId != null &&
            db.claimDao().countInSession(sessionId) == 0 &&
            db.trainDao().countInSession(sessionId) == 0 &&
            db.lineDao().countInSession(sessionId) == 0
        ) {
            db.sessionDao().delete(sessionId)
        }
        orphans.forEach { db.clipDao().delete(it.id) }
        return orphans
    }

    /**
     * "Delete the line and its N clips": the line first, then each trick's claim
     * through [deleteClaim].
     *
     * The line goes first, in its own transaction, so that the last claim to go
     * does not find the line still filed under its session and leave an empty
     * heading behind. [deleteClaim] is passed in because the real delete is
     * [dev.forgesworn.skative.social.Publisher.deleteClaim], which also asks the
     * relays to withdraw anything published and can refuse when the rider is not
     * logged in; a claim it cannot delete is kept and reported, never half
     * removed, and the line is gone either way.
     *
     * [afterDeletes] runs once after the last claim, refusals or not, when there
     * were any: the real caller kicks the outbox there so the withdrawals it has
     * just queued go out now rather than at the next poll.
     */
    suspend fun deleteWithClaims(
        lineId: String,
        afterDeletes: () -> Unit = {},
        deleteClaim: suspend (String) -> Unit,
    ): LineDeleteResult {
        val claimIds = db.lineSegmentDao().forLine(lineId).mapNotNull { it.claimId }.distinct()
        delete(lineId)
        val kept = mutableListOf<String>()
        for (claimId in claimIds) {
            runCatching { deleteClaim(claimId) }.onFailure { kept += claimId }
        }
        if (claimIds.isNotEmpty()) afterDeletes()
        return LineDeleteResult(deletedClaims = claimIds.size - kept.size, keptClaims = kept)
    }
}
