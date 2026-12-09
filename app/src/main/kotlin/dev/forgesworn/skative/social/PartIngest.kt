package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.data.RemoteStickerCache
import dev.forgesworn.skative.data.db.RemotePartEntity
import dev.forgesworn.skative.data.db.RemoteWithdrawalEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.protocol.SkativePart
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Visibility
import java.io.File

/** Called only after the signed event or gift-wrap seal establishes the author. */
class PartIngest(private val db: SkativeDatabase, private val cacheDir: File?, private val now: () -> Long = System::currentTimeMillis) {
    suspend fun receive(rumor: UnsignedEvent, author: String, eventId: String? = null, eventJson: String = ""): Boolean = db.withTransaction {
        val owner = author.lowercase()
        val part = SkativePart.parse(rumor, owner) ?: return@withTransaction false
        if ((eventId != null) != (part.visibility == Visibility.PUBLIC)) return@withTransaction false
        if (rumor.createdAt > now() / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS) return@withTransaction false
        val address = SkativePart.address(owner, part.id)
        val tombstone = db.remoteWithdrawalDao().byAddress(owner, address)
        if (tombstone != null && rumor.createdAt <= tombstone.withdrawnAt) return@withTransaction false
        val old = db.remotePartDao().byAddress(address)
        if (old != null && (old.createdAt > rumor.createdAt || (old.createdAt == rumor.createdAt &&
            !(eventId != null && !old.arrivedPublic && old.eventId == eventId)))) return@withTransaction false
        if (old != null && old.clipHash != part.video.sha256) evict(old)
        db.remotePartDao().upsert(RemotePartEntity(
            address, owner, part.id, PublicFeedMapping.clean(part.title), part.sport, part.video.sha256!!,
            part.video.url, part.video.image, part.key?.keyHex, part.key?.chunkSize,
            SkativePart.encodeChapters(part.chapters), (part.video.durationSeconds!! * 1000).toLong(), part.notForU18,
            eventId != null && part.visibility == Visibility.PUBLIC, rumor.createdAt, now(), eventId, eventJson,
        ))
        if (tombstone != null) db.remoteWithdrawalDao().delete(owner, address)
        val overflow = db.remotePartDao().all().filter { it.authorPubkey == owner }
            .sortedByDescending { it.createdAt }.drop(MAX_PARTS_PER_AUTHOR)
        overflow.forEach { evict(it); db.remotePartDao().delete(it.address) }
        true
    }

    suspend fun withdraw(address: String, author: String, at: Long): Boolean = db.withTransaction {
        val owner = author.lowercase()
        val parsed = SkativePart.parseAddress(address) ?: return@withTransaction false
        if (parsed.first != owner) return@withTransaction false
        val canonical = SkativePart.address(owner, parsed.second)
        val capped = minOf(at, now() / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS)
        val row = db.remotePartDao().byAddress(canonical)
        if (row != null && row.authorPubkey == owner && row.createdAt < capped) {
            evict(row); db.remotePartDao().delete(canonical)
        }
        db.publicFeedDao().deletePartBefore(canonical, owner, capped)
        val held = db.remoteWithdrawalDao().byAddress(owner, canonical)
        if (held == null || capped > held.withdrawnAt) db.remoteWithdrawalDao().upsert(RemoteWithdrawalEntity(owner, canonical, capped, now() / 1000))
        db.remoteWithdrawalDao().prune(now() / 1000 - TutorialsRepository.TOMBSTONE_KEEP_SECONDS)
        db.remoteWithdrawalDao().trim(owner, TutorialsRepository.MAX_TOMBSTONES_PER_FRIEND)
        true
    }

    private fun evict(row: RemotePartEntity) {
        val item = row.toFeedItem()
        cacheDir?.let { dir ->
            RemoteClipCache.deleteCached(dir, item.cacheKey)
            RemoteStickerCache.keyFor(item.imageUrl, item.contentKeyHex)?.let { RemoteStickerCache.deleteCached(dir, it) }
        }
    }
    companion object { const val MAX_PARTS_PER_AUTHOR = 100 }
}

fun RemotePartEntity.toFeedItem(): RemoteClaim = RemoteClaim(
    address = address, authorPubkey = authorPubkey, claimId = partId, label = title, trickId = "", sport = sport,
    performed = null, caption = "Part", visibility = if (contentKeyHex == null) Visibility.PUBLIC else Visibility.FRIENDS,
    clipHash = clipHash, clipUrl = clipUrl, imageUrl = imageUrl, contentHash = clipHash, contentKeyHex = contentKeyHex,
    contentWarningU18 = notForU18, createdAt = createdAt, isPart = true,
    partChapters = SkativePart.decodeChapters(chapters, authorPubkey),
)
