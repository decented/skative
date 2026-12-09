package dev.forgesworn.skative.data

import dev.forgesworn.skative.data.db.ReplaceableTombstoneEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.protocol.Replaceable

/**
 * What this device remembers about addressable slots that were taken back
 * ([ReplaceableTombstoneEntity]).
 *
 * A revocation used to be applied by deleting the row, which left nothing to
 * weigh the next copy against: a relay that missed the revocation re-delivered
 * the older event and the row came back -- "DBS checked" on a coach whose
 * check had been withdrawn, a venue's cancellation the venue had taken back,
 * a rider's own called-off event. Every slot that can be taken back now
 * leaves one of these, and every write into it asks [stands] first.
 */
internal class Tombstones(
    private val db: SkativeDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** Whether a copy dated [createdAt] with id [eventId] may be written into [slot]. */
    suspend fun stands(slot: String, createdAt: Long, eventId: String?): Boolean {
        val tombstone = db.replaceableTombstoneDao().bySlot(slot) ?: return true
        return Replaceable.outlives(createdAt, eventId, tombstone.createdAt, tombstone.eventId)
    }

    /** Remembers [slot] as taken back at [createdAt], unless a newer taking-back is already held. */
    suspend fun record(slot: String, createdAt: Long, eventId: String?) {
        val dao = db.replaceableTombstoneDao()
        val held = dao.bySlot(slot)
        if (held != null && !Replaceable.mayReplace(createdAt, eventId, held.createdAt, held.eventId)) return
        dao.upsert(ReplaceableTombstoneEntity(slot = slot, createdAt = createdAt, eventId = eventId, recordedAt = now()))
        dao.trim(MAX_ROWS)
    }

    companion object {
        /**
         * Enough for every revocation a device could plausibly care about;
         * the cap only matters to somebody trying to flood it.
         */
        const val MAX_ROWS: Int = 5_000

        fun coach(slot: String): String = "coach|$slot"
        fun spotOwner(spotId: String, owner: String): String = "spot-owner|$spotId|${owner.lowercase()}"
        fun event(address: String): String = "event|$address"
        fun rsvp(address: String, author: String): String = "rsvp|$address|${author.lowercase()}"
        fun cancellation(address: String, attester: String): String = "cancel|$address|${attester.lowercase()}"
        fun vouch(voucher: String, claimAddress: String): String = "vouch|${voucher.lowercase()}|$claimAddress"
    }
}
