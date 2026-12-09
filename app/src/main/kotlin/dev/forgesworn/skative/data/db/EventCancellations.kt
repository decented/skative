package dev.forgesworn.skative.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * One venue's word that an event is off (decisions-v0.2 §18i.2).
 *
 * A table of its own rather than a column on `events`, because a cancellation
 * is a *different record signed by a different key* -- §18i's "ranking above
 * the crawler's copy without touching its signature". Writing it into the
 * event's row would mean editing what the calendar key signed, and would lose
 * the one thing that makes the cancellation worth anything: who said it.
 *
 * Keyed on the pair, because that is the addressable `d` tag on the wire: one
 * live statement per attester per event, so a venue that cancels, un-cancels
 * and cancels again replaces its own last word rather than accumulating three.
 * Two owners of one park each get a row, as they each get one in `spot_owners`.
 *
 * **Nothing in this row makes the cancellation count.** Whether the attester
 * is a verified owner of the spot the event is at is derived at read time by
 * `EventCancellations` in core, against `spot_owners`, exactly as `official`
 * is -- so a park that verifies tomorrow has last week's cancellation believed,
 * and a rider's forgery sits here inert for ever.
 */
@Entity(
    tableName = "event_cancellations",
    primaryKeys = ["eventAddress", "attesterPubkey"],
    indices = [Index("eventAddress")],
)
data class EventCancellationEntity(
    /** The coordinate of the event being called off. */
    val eventAddress: String,
    /** Who signed the kind 31000. Lower-case hex. */
    val attesterPubkey: String,
    /** "The coach is off sick." Optional, per §18i. */
    val reason: String? = null,
    /** Seconds since the epoch, as the attestation was published. */
    val createdAt: Long,
)

@Dao
interface EventCancellationDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(cancellation: EventCancellationEntity)

    /**
     * Every cancellation this device holds.
     *
     * The whole table, like `spot_owners`: the list needs "is this event off"
     * for a screenful at once, and the answer also needs the owners table, so
     * one small query for each beats two per row.
     */
    @Query("SELECT * FROM event_cancellations")
    fun observeAll(): Flow<List<EventCancellationEntity>>

    @Query("SELECT * FROM event_cancellations WHERE eventAddress = :address")
    fun observeForEvent(address: String): Flow<List<EventCancellationEntity>>

    @Query("SELECT * FROM event_cancellations WHERE eventAddress = :address")
    suspend fun forEvent(address: String): List<EventCancellationEntity>

    @Query("SELECT * FROM event_cancellations WHERE eventAddress = :address AND attesterPubkey = :pubkey")
    suspend fun byAttester(address: String, pubkey: String): EventCancellationEntity?

    /**
     * Takes one back: NIP-VA's `status` = `revoked` arriving for a slot this
     * device already holds. A revocation is a replacement on the wire, so the
     * row goes rather than growing a flag nothing else would ever read.
     */
    @Query("DELETE FROM event_cancellations WHERE eventAddress = :address AND attesterPubkey = :pubkey")
    suspend fun delete(address: String, pubkey: String)

    @Query("DELETE FROM event_cancellations WHERE eventAddress = :address")
    suspend fun deleteForEvent(address: String)
}
