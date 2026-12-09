package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.EventCancellation
import dev.forgesworn.skative.core.EventCancellations
import dev.forgesworn.skative.core.SpotEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * §18i's cancellations on a real database: the table, its slot, and the rule
 * that reads it.
 *
 * The table is a *cache of statements*, not of conclusions. Anybody's kind
 * 31000 is stored, including a rider's, and whether it is shown is worked out
 * afterwards against `spot_owners` -- which is the whole point of deriving it
 * at read time, and is the thing a test has to be able to demonstrate on rows
 * rather than on hand-built objects.
 */
class EventCancellationStoreTest : RoomTest() {

    private val calendarKey = "a".repeat(64)
    private val venue = "b".repeat(64)
    private val rider = "c".repeat(64)
    private val spotId = "osm:way:123456"
    private val address = "31922:$calendarKey:unit23:womens:2026-09-13"

    private fun event(status: String? = null, reason: String? = null) = EventEntity(
        address = address,
        eventId = null,
        eventJson = "{}",
        authorPubkey = calendarKey,
        identifier = "unit23:womens:2026-09-13",
        kind = 31922,
        title = "Women & girls session",
        startText = "2026-09-13",
        startsAt = 1_789_000_000,
        spotId = spotId,
        status = status,
        cancelReason = reason,
        createdAt = 1_788_000_000,
        receivedAt = 1_788_000_000,
    )

    private fun cancellation(by: String, at: Long = 1_788_500_000, reason: String? = null) =
        EventCancellationEntity(address, by, reason, at)

    private suspend fun ownersBySpot(): Map<String, List<String>> =
        db.spotOwnerDao().allOwners().groupBy({ it.spotId }, { it.pubkey.lowercase() })

    private suspend fun stored(): List<EventCancellation> =
        db.eventCancellationDao().forEvent(address).map {
            EventCancellation(it.eventAddress, it.attesterPubkey, it.reason, it.createdAt)
        }

    private fun owner(pubkey: String) = SpotOwnerEntity(
        spotId = spotId,
        pubkey = pubkey,
        method = "domain",
        domain = "unit23.co.uk",
        verifiedAt = 1,
    )

    @Test
    fun `a verified owner's row strikes the listing out, a rider's does not`() = runTest {
        db.eventDao().upsert(event())
        db.eventCancellationDao().upsert(cancellation(rider, reason = "heard it was off"))
        db.eventCancellationDao().upsert(cancellation(venue, reason = "The coach is off sick"))

        val row = assertNotNull(db.eventDao().byAddress(address))
        val listing = assertNotNull(row.toDomain())

        // Nobody is a verified owner yet, so neither counts -- not even the venue's.
        assertNull(EventCancellations.verifiedCancellation(listing, stored(), ownersBySpot()))

        db.spotOwnerDao().upsert(owner(venue))

        val found = EventCancellations.verifiedCancellation(listing, stored(), ownersBySpot())
        assertEquals(venue, found?.attesterPubkey)
        assertEquals("The coach is off sick", found?.reason)
        // The rider's is still on disk and still shown to nobody (§18i.3).
        assertEquals(2, db.eventCancellationDao().forEvent(address).size)
    }

    @Test
    fun `one slot per attester per event, as the addressable d tag has it`() = runTest {
        db.eventCancellationDao().upsert(cancellation(venue, at = 1, reason = "flooded"))
        db.eventCancellationDao().upsert(cancellation(venue, at = 2, reason = "no, the coach is ill"))

        val rows = db.eventCancellationDao().forEvent(address)
        assertEquals(1, rows.size, "a venue's second word replaced its first rather than sitting beside it")
        assertEquals("no, the coach is ill", rows.single().reason)
    }

    @Test
    fun `a revocation takes the row away rather than flagging it`() = runTest {
        db.eventCancellationDao().upsert(cancellation(venue))
        db.eventCancellationDao().delete(address, venue)
        assertTrue(db.eventCancellationDao().forEvent(address).isEmpty())
    }

    @Test
    fun `the venue's own event carries its cancellation on the row itself`() = runTest {
        // §18i's other path, and the reason it is a column rather than a row
        // in the other table: only the author can replace their own event.
        db.eventDao().upsert(event(status = SpotEvent.STATUS_CANCELLED, reason = "The park has flooded"))

        val listing = assertNotNull(assertNotNull(db.eventDao().byAddress(address)).toDomain())
        assertTrue(listing.cancelled)
        assertEquals("The park has flooded", listing.cancelReason)
    }

    @Test
    fun `an event with no status survives the upgrade uncancelled`() = runTest {
        db.eventDao().upsert(event())
        val listing = assertNotNull(assertNotNull(db.eventDao().byAddress(address)).toDomain())
        assertFalse(listing.cancelled)
        assertNull(listing.cancelReason)
    }
}
