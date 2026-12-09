package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity

/**
 * The source row a line or a train will be cut from: the one already there for
 * the same video (found by sha256, as [ScrapbookRepository.saveNewClip] and
 * [SegmentClipWriter] find it), or [source] written now.
 *
 * Call it inside the transaction that writes the line or train, so the row it
 * names exists before the first cut and cannot be a fresh id that the clips
 * were never filed under. Never replaces an existing row: `clips` cascades on
 * `source_videos`.
 */
internal suspend fun SkativeDatabase.resolveSource(source: SourceVideo): SourceVideo {
    val existing = sourceVideoDao().findBySha256(source.sha256)
    if (existing != null) return existing.toDomain()
    sourceVideoDao().upsert(source.toEntity())
    return source
}
