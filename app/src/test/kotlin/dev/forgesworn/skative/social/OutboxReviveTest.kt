package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RoomTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The tutorial blob deletes revived at the app's start: a delete of an old
 * copy that ran out of attempts while its server was down, which nothing shows
 * the rider and nothing else runs again.
 */
class OutboxReviveTest : RoomTest() {

    private val now = 100L * DAY_MS

    private fun job(
        id: String,
        state: OutboxState = OutboxState.FAILED,
        type: OutboxJobType = OutboxJobType.PUBLISH_TUTORIAL_VIDEO,
        payload: String = DELETE,
        ageMs: Long = DAY_MS,
    ) = OutboxJob(
        id = id, type = type, claimId = "row", payload = payload, state = state, attempts = 5,
        lastError = "Unable to resolve host old.example", progress = 0, createdAt = now - ageMs, updatedAt = now - ageMs,
        pubkey = TEST_PUBKEY,
    )

    @Test
    fun `only a failed tutorial blob delete, thirty days old or less, goes back in the queue`() = runBlocking {
        val store = RoomOutboxStore(db)
        listOf(
            job("failed"),
            job("edge", ageMs = REVIVE_WINDOW_MS),
            job("old", ageMs = REVIVE_WINDOW_MS + DAY_MS),
            job("share", payload = """{"rowId":"row","withdraw":"false"}"""),
            job("withdrawal", payload = """{"rowId":"row","withdraw":"true","blobHash":"aa","server":"https://old.example"}"""),
            job("claim", type = OutboxJobType.PUBLISH_CLAIM),
            job("pending", state = OutboxState.PENDING),
            job("done", state = OutboxState.DONE),
        ).forEach { store.save(it) }

        assertEquals(2, store.reviveBlobDeletes(now))

        val states = db.outboxDao().observeAll(100).first().associate { it.id to it.state }
        assertEquals("PENDING", states["failed"])
        assertEquals("PENDING", states["edge"])
        assertEquals("FAILED", states["old"], "past thirty days it stays")
        assertEquals("FAILED", states["share"])
        assertEquals("FAILED", states["withdrawal"])
        assertEquals("FAILED", states["claim"])
        assertEquals("PENDING", states["pending"])
        assertEquals("DONE", states["done"])
        val revived = store.byId("failed")!!
        assertEquals(0, revived.attempts, "as a Retry leaves it")
        assertEquals(null, revived.lastError)
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val DELETE = """{"rowId":"row","deleteOnly":"true","blobHash":"aa","server":"https://old.example"}"""
    }
}
