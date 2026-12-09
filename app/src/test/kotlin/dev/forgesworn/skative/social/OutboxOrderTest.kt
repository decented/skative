package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RoomTest
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The queue's order as Room keeps it, which [FakeOutboxStore] cannot show:
 * two jobs one tap queued share a millisecond, and only `rowid` keeps them in
 * the order they were queued.
 */
class OutboxOrderTest : RoomTest() {

    private fun job(id: String, type: OutboxJobType) = OutboxJob(
        id = id,
        type = type,
        claimId = "claim-1",
        payload = "{}",
        state = OutboxState.PENDING,
        attempts = 0,
        lastError = null,
        progress = 0,
        createdAt = 1_000,
        updatedAt = 1_000,
        pubkey = TEST_PUBKEY,
    )

    @Test
    fun `a withdrawal My Signet held up still runs before its claim's republish`() = runBlocking {
        val store = RoomOutboxStore(db)
        // Publisher.share at Public -> Friends: the withdrawal, then the
        // narrower publish, in the same millisecond.
        store.save(job("withdraw", OutboxJobType.UNPUBLISH_CLAIM))
        store.save(job("publish", OutboxJobType.PUBLISH_CLAIM))
        var reachable = true
        val processor = OutboxProcessor(
            store,
            now = { 2_000 },
            activePubkey = { TEST_PUBKEY },
            signerReachable = { reachable },
        ) { job, _ ->
            if (job.id == "withdraw") {
                reachable = false
                throw SignerUnavailable("My Signet isn't answering right now.")
            }
        }

        processor.runPending()

        assertEquals(
            listOf("withdraw", "publish"),
            store.runnable(TEST_PUBKEY).map { it.id },
            "a claim's withdrawal must never run after its republish: kind 30580 is addressable",
        )
    }

    @Test
    fun `a progress write does not move a job behind one queued in the same millisecond`() = runBlocking {
        val store = RoomOutboxStore(db)
        store.save(job("first", OutboxJobType.UNPUBLISH_CLAIM))
        store.save(job("second", OutboxJobType.PUBLISH_CLAIM))

        store.save(store.byId("first")!!.copy(progress = 40, updatedAt = 1_500))

        assertEquals(listOf("first", "second"), store.runnable(TEST_PUBKEY).map { it.id })
    }

    @Test
    fun `a profile edit sent to the back by My Signet's silence takes the newer edits with it`() = runBlocking {
        val store = RoomOutboxStore(db)
        store.save(job("older", OutboxJobType.PUBLISH_PROFILE).copy(claimId = null, payload = """{"changes":{"name":"BlakeX"}}"""))
        store.save(job("newer", OutboxJobType.PUBLISH_PROFILE).copy(claimId = null, payload = """{"changes":{"name":"Blake"}}"""))
        val processor = OutboxProcessor(
            store,
            now = { 2_000 },
            activePubkey = { TEST_PUBKEY },
            signerReachable = { true },
        ) { job, _ ->
            if (job.id == "older") throw dev.forgesworn.skative.protocol.Nip46Timeout("no answer")
        }

        repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT) { processor.runPending() }

        assertEquals(
            listOf("older", "newer"),
            store.runnable(TEST_PUBKEY).map { it.id },
            "kind 0 is replaceable: an older profile edit must never run after a newer one",
        )
    }

    /** A store that deletes the job the moment the processor has read it, as a Cancel committing in between would. */
    private class DeletesAfterFirstRead(private val real: RoomOutboxStore) : OutboxStore by real {
        private var fired = false

        override suspend fun byId(id: String): OutboxJob? = real.byId(id).also {
            if (!fired) {
                fired = true
                real.delete(id)
            }
        }
    }

    @Test
    fun `a job cancelled between the processor reading it and starting it is not brought back`() = runBlocking {
        val real = RoomOutboxStore(db)
        real.save(job("cancelled", OutboxJobType.PUBLISH_CLAIM))
        var ran = false
        val processor = OutboxProcessor(
            DeletesAfterFirstRead(real),
            now = { 2_000 },
            activePubkey = { TEST_PUBKEY },
            signerReachable = { true },
        ) { _, _ -> ran = true }

        processor.runPending()

        assertEquals(false, ran, "nothing is sent for a job the rider cancelled")
        assertEquals(null, real.byId("cancelled"), "and the upsert does not re-insert it as RUNNING")
    }
}
