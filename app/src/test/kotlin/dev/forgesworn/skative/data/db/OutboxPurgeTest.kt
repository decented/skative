package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.social.OutboxState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The queue is also a log, and a log with no end is a leak.
 *
 * `purgeDone` existed and nothing called it, so every job the phone had ever
 * run stayed -- each with its payload -- on a device whose whole scrapbook may
 * be smaller than the table. But it cannot simply empty either: the clip
 * screen reads finished jobs to tell a rider their publish went out.
 */
class OutboxPurgeTest : RoomTest() {

    private fun job(id: String, state: OutboxState, updatedAt: Long) = OutboxEntity(
        id = id,
        type = "PUBLISH_CLAIM",
        claimId = "claim-$id",
        payload = "{}",
        state = state.name,
        attempts = 0,
        lastError = null,
        progress = if (state == OutboxState.DONE) 100 else 0,
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test
    fun `only the newest finished jobs stay, and nothing unfinished is touched`() = runTest {
        repeat(10) { db.outboxDao().upsert(job("done-$it", OutboxState.DONE, updatedAt = it.toLong())) }
        db.outboxDao().upsert(job("waiting", OutboxState.PENDING, updatedAt = 0))
        db.outboxDao().upsert(job("broken", OutboxState.FAILED, updatedAt = 0))

        db.outboxDao().purgeDone(keepNewest = 3)

        val kept = (0..9).filter { db.outboxDao().byId("done-$it") != null }
        assertEquals(listOf(7, 8, 9), kept, "the three the rider most recently watched go out")
        assertTrue(db.outboxDao().byId("waiting") != null, "a job still to run is not a finished one")
        assertTrue(db.outboxDao().byId("broken") != null, "nor is one the rider can still retry")
    }

    @Test
    fun `keeping more than there are finished jobs drops none of them`() = runTest {
        repeat(3) { db.outboxDao().upsert(job("done-$it", OutboxState.DONE, updatedAt = it.toLong())) }

        db.outboxDao().purgeDone(keepNewest = 200)

        repeat(3) { assertTrue(db.outboxDao().byId("done-$it") != null) }
    }
}
