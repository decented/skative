package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.SignetNotConnected
import dev.forgesworn.skative.protocol.Nip46Timeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OutboxProcessorTest {

    private fun job(id: String = "job-1", pubkey: String = TEST_PUBKEY) = OutboxJob(
        id = id,
        type = OutboxJobType.PUBLISH_CLAIM,
        claimId = "claim-1",
        payload = "{}",
        state = OutboxState.PENDING,
        attempts = 0,
        lastError = null,
        progress = 0,
        createdAt = 1,
        updatedAt = 1,
        pubkey = pubkey,
    )

    /** Logged in as [TEST_PUBKEY] with My Signet answering, unless a test says otherwise. */
    private fun processor(
        store: OutboxStore,
        maxAttempts: Int = OutboxProcessor.DEFAULT_MAX_ATTEMPTS,
        now: () -> Long = System::currentTimeMillis,
        activePubkey: () -> String? = { TEST_PUBKEY },
        signerReachable: () -> Boolean = { true },
        run: suspend (OutboxJob, suspend (Int) -> Unit) -> Unit,
    ) = OutboxProcessor(store, maxAttempts, now, activePubkey, signerReachable, run)

    @Test
    fun `a job that succeeds is marked done`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store) { _, _ -> }

        assertEquals(1, processor.runPending())

        assertEquals(OutboxState.DONE, store.jobs.getValue("job-1").state)
        assertEquals(100, store.jobs.getValue("job-1").progress)
    }

    @Test
    fun `a job settled by an earlier job in the same pass is not run again`() = runBlocking {
        val store = FakeOutboxStore().apply {
            save(job("move"))
            save(job("bag").copy(createdAt = 2))
        }
        val ran = mutableListOf<String>()
        val processor = processor(store) { job, _ ->
            ran += job.id
            // One job settling another, mid-pass.
            if (job.id == "move") store.save(store.jobs.getValue("bag").copy(state = OutboxState.DONE))
        }

        processor.runPending()

        assertEquals(listOf("move"), ran)
        assertEquals(OutboxState.DONE, store.jobs.getValue("bag").state)
    }

    @Test
    fun `a job type this build does not know is never run and never rewritten`() = runBlocking {
        assertEquals(OutboxJobType.UNKNOWN, OutboxJobType.fromStored("PUBLISH_SOMETHING_NEW"))
        assertEquals(OutboxJobType.UNKNOWN, OutboxJobType.fromStored("UNKNOWN"))
        val store = FakeOutboxStore().apply { save(job().copy(type = OutboxJobType.UNKNOWN)) }
        var ran = false
        val processor = processor(store) { _, _ -> ran = true }

        assertEquals(0, processor.runPending())

        assertFalse(ran, "an unknown job's payload is not read as a claim's")
        assertEquals(OutboxState.PENDING, store.jobs.getValue("job-1").state)
    }

    @Test
    fun `progress from a job deleted mid-run does not bring it back`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store) { job, progress ->
            store.delete(job.id)
            progress(50)
        }

        processor.runPending()

        assertFalse(store.jobs.containsKey("job-1"))
    }

    @Test
    fun `a job that throws goes back to pending with the attempt counted`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, maxAttempts = 3) { _, _ -> error("no network") }

        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.PENDING, saved.state)
        assertEquals(1, saved.attempts)
        assertTrue(saved.lastError.orEmpty().contains("no network"))
    }

    @Test
    fun `a job that has run out of attempts fails and stops being runnable`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, maxAttempts = 2) { _, _ -> error("still no network") }

        processor.runPending()
        processor.runPending()

        assertEquals(OutboxState.FAILED, store.jobs.getValue("job-1").state)
        assertEquals(emptyList(), store.runnable())
    }

    @Test
    fun `progress reported by the runner is persisted as it happens`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var clock = 0L
        val seen = mutableListOf<Int>()
        val processor = processor(store, now = { clock }) { _, progress ->
            progress(25)
            seen.add(store.jobs.getValue("job-1").progress)
            clock += 600
            progress(80)
            seen.add(store.jobs.getValue("job-1").progress)
        }

        processor.runPending()

        assertEquals(listOf(25, 80), seen)
    }

    @Test
    fun `progress writes are throttled so an upload does not thrash the database`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var clock = 0L
        val processor = processor(store, now = { clock }) { _, progress ->
            // A 40 MB upload reports on every buffer. Only the first of a
            // burst inside the throttle window reaches the store.
            progress(10)
            progress(11)
            progress(12)
            clock += 600
            progress(60)
            progress(61)
        }

        processor.runPending()

        assertEquals(listOf(10, 60, 100), store.progressWrites)
    }

    @Test
    fun `a big step is never dropped by the throttle`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, now = { 0L }) { _, progress ->
            // The milestones of a job that then spends minutes in one call.
            progress(5)
            progress(20)
        }

        processor.runPending()

        assertEquals(listOf(5, 20, 100), store.progressWrites)
    }

    @Test
    fun `a small step inside the window is still dropped`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, now = { 0L }) { _, progress ->
            progress(21)
            progress(22)
        }

        processor.runPending()

        assertEquals(listOf(21, 100), store.progressWrites)
    }

    @Test
    fun `a hundred percent is never dropped by the throttle`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, now = { 0L }) { _, progress ->
            progress(10)
            progress(100)
        }

        processor.runPending()

        assertTrue(store.progressWrites.contains(100))
    }

    @Test
    fun `retrying a failed job puts it back in the queue with its attempts reset`() = runBlocking {
        val store = FakeOutboxStore()
        store.save(job().copy(state = OutboxState.FAILED, attempts = 5, lastError = "gave up"))
        val processor = processor(store) { _, _ -> }

        processor.retry("job-1")

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.PENDING, saved.state)
        assertEquals(0, saved.attempts)
        assertEquals(1, processor.runPending())
    }

    /**
     * A network that was never there is not an attempt.
     *
     * The poll runs every sixty seconds whatever the network is doing, and the
     * runner waits ten seconds for a relay before giving up -- so five polls
     * in a rider's pocket at a car park with no signal FAILED the job without
     * a byte having left the phone, and a FAILED job never retries on its own.
     */
    @Test
    fun `a pass with no network leaves the job pending and its attempts alone`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job().copy(attempts = 2, lastError = "relay said no")) }
        val processor = processor(store, maxAttempts = 3) { _, _ ->
            throw NoNetworkYet("no relay is up yet")
        }

        processor.runPending()
        processor.runPending()
        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.PENDING, saved.state, "it is still going out when there is signal")
        assertEquals(2, saved.attempts, "nothing was attempted, so nothing is counted")
        assertEquals("relay said no", saved.lastError, "the last real failure is not overwritten by 'no signal'")
        assertEquals(1, store.runnable().size)
    }

    /**
     * A rider who deleted the claim while its publish was running cleared the
     * queue for it. Writing the row back re-inserted a job for a claim that no
     * longer exists, which the next pass would then try to run.
     */
    @Test
    fun `a job deleted while it ran is not written back`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store) { _, _ -> store.delete("job-1") }

        processor.runPending()

        assertTrue(store.jobs.isEmpty(), "the row stayed gone")
    }

    @Test
    fun `only one processor pass runs at a time`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()); save(job("job-2")) }
        var concurrent = 0
        var peak = 0
        val processor = processor(store) { _, _ ->
            concurrent++
            peak = maxOf(peak, concurrent)
            concurrent--
        }

        processor.runPending()

        assertEquals(1, peak)
    }

    // ---- waiting for My Signet (decisions v0.2 §45) -----------------------

    @Test
    fun `a job queued by one pubkey does not run while another is logged in`() = runBlocking {
        val other = "cd".repeat(32)
        val store = FakeOutboxStore().apply { save(job("mine")); save(job("theirs", pubkey = other)) }
        val ran = mutableListOf<String>()
        val processor = processor(store) { job, _ -> ran.add(job.id) }

        processor.runPending()

        assertEquals(listOf("mine"), ran)
        val theirs = store.jobs.getValue("theirs")
        assertEquals(OutboxState.PENDING, theirs.state, "somebody else's job waits for them, it does not fail")
        assertEquals(0, theirs.attempts)
    }

    @Test
    fun `nothing runs and nothing is spent while logged out`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var ran = false
        val processor = processor(store, activePubkey = { null }) { _, _ -> ran = true }

        assertEquals(0, processor.runPending())

        assertFalse(ran)
        assertEquals(0, store.jobs.getValue("job-1").attempts)
    }

    @Test
    fun `nothing runs and nothing is spent while My Signet is not answering`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()); save(job("job-2")) }
        var ran = false
        val processor = processor(store, signerReachable = { false }) { _, _ -> ran = true }

        repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS + 1) { processor.runPending() }

        assertFalse(ran)
        store.jobs.values.forEach {
            assertEquals(OutboxState.PENDING, it.state)
            assertEquals(0, it.attempts)
        }
    }

    @Test
    fun `a job that finds nobody logged in when it signs spends no attempt`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var pubkey: String? = TEST_PUBKEY
        val processor = processor(store, activePubkey = { pubkey }) { _, _ ->
            pubkey = null
            throw NotLoggedIn()
        }

        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.PENDING, saved.state)
        assertEquals(0, saved.attempts)
    }

    @Test
    fun `a signer that is unavailable spends no attempt, however it says so`() = runBlocking {
        val failures = listOf(
            SignerUnavailable("My Signet isn't answering right now."),
            SignetNotConnected(),
            IOException("upload auth failed", Nip46Timeout("the signer did not answer 'sign_event' within 30000ms")),
        )
        failures.forEach { failure ->
            val store = FakeOutboxStore().apply { save(job()) }
            val processor = processor(store, maxAttempts = 1) { _, _ -> throw failure }

            processor.runPending()

            val saved = store.jobs.getValue("job-1")
            assertEquals(OutboxState.PENDING, saved.state, "after ${failure.javaClass.simpleName}")
            assertEquals(0, saved.attempts, "after ${failure.javaClass.simpleName}")
        }
    }

    @Test
    fun `a final failure fails the job at once, keeping its message`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, maxAttempts = 5) { _, _ -> throw FinalFailure("413 too big") }

        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.FAILED, saved.state)
        assertEquals(1, saved.attempts)
        assertEquals("413 too big", saved.lastError)
    }

    @Test
    fun `a final failure stays final when My Signet went quiet meanwhile`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var reachable = true
        // The NIP-46 session drops during a long upload, and then the server says 413.
        val processor = processor(store, maxAttempts = 5, signerReachable = { reachable }) { _, _ ->
            reachable = false
            throw FinalFailure("413 too big")
        }

        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.FAILED, saved.state)
        assertEquals("413 too big", saved.lastError)
    }

    @Test
    fun `a real failure still counts while My Signet is answering`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        val processor = processor(store, maxAttempts = 1) { _, _ -> throw IOException("no relay took it") }

        processor.runPending()

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.FAILED, saved.state)
        assertEquals(1, saved.attempts)
    }

    @Test
    fun `a timeout makes My Signet unreachable and ends the run there`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job("job-1")); save(job("job-2")); save(job("job-3")) }
        var reachable = true
        val ran = mutableListOf<String>()
        val processor = processor(store, signerReachable = { reachable }) { job, _ ->
            ran.add(job.id)
            // What SignerProvider's session does on silence.
            reachable = false
            throw Nip46Timeout("the signer did not answer 'sign_event' within 30000ms")
        }

        processor.runPending()

        assertEquals(listOf("job-1"), ran, "the jobs behind it must not each wait out the same timeout")
        store.jobs.values.forEach { assertEquals(0, it.attempts, "${it.id} spent an attempt on a quiet Signet") }
    }

    @Test
    fun `My Signet answering again runs everything waiting as one batch`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job("job-1")); save(job("job-2")); save(job("job-3")) }
        val reachable = MutableStateFlow(false)
        val passes = AtomicInteger()
        val ran = java.util.concurrent.CopyOnWriteArrayList<String>()
        val counting = OutboxProcessor(
            object : OutboxStore by store {
                override suspend fun runnable(pubkey: String): List<OutboxJob> =
                    store.runnable(pubkey).also { if (it.isNotEmpty()) passes.incrementAndGet() }
            },
            activePubkey = { TEST_PUBKEY },
            signerReachable = { reachable.value },
        ) { job, _ -> ran.add(job.id) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = OutboxService(
            scope = scope,
            processor = counting,
            online = MutableStateFlow(false),
            activePubkey = MutableStateFlow(TEST_PUBKEY),
            signerReachable = reachable,
            waitingCount = { flowOf(store.runnable().size) },
            pollIntervalMillis = 60_000,
        )
        service.start()
        delay(100)
        assertEquals(emptyList(), ran, "nothing goes while My Signet is quiet")

        reachable.value = true
        withTimeout(5_000) { while (ran.size < 3) delay(10) }

        assertEquals(listOf("job-1", "job-2", "job-3"), ran.toList())
        assertEquals(1, passes.get(), "one run took the whole batch")
        assertTrue(store.jobs.values.all { it.state == OutboxState.DONE })
        scope.cancel()
    }

    @Test
    fun `the waiting line counts only what My Signet is holding up`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job("job-1")); save(job("job-2")) }
        val reachable = MutableStateFlow(false)
        val pubkey = MutableStateFlow<String?>(TEST_PUBKEY)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = OutboxService(
            scope = scope,
            processor = processor(store, signerReachable = { reachable.value }) { _, _ -> },
            online = MutableStateFlow(false),
            activePubkey = pubkey,
            signerReachable = reachable,
            waitingCount = { flowOf(2) },
        )

        assertEquals(2, service.pendingSendCount.first())
        reachable.value = true
        assertEquals(0, service.pendingSendCount.first(), "nothing is waiting on My Signet while it answers")
        reachable.value = false
        pubkey.value = null
        assertEquals(0, service.pendingSendCount.first(), "logged out, nothing is waiting to be signed")
        scope.cancel()
    }

    @Test
    fun `a job My Signet never answers for spends an attempt every third timeout and goes to the back`() =
        runBlocking {
            val store = FakeOutboxStore().apply {
                save(job("stuck").copy(createdAt = 1))
                save(job("behind").copy(claimId = "claim-2", createdAt = 2))
            }
            var reachable = true
            val ran = mutableListOf<String>()
            val processor = processor(store, now = { 1_000 }, signerReachable = { reachable }) { job, _ ->
                ran.add(job.id)
                if (job.id == "stuck") {
                    reachable = false
                    throw Nip46Timeout("the signer did not answer 'sign_event' within 30000ms")
                }
            }

            repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT) {
                reachable = true
                processor.runPending()
            }
            val stuck = store.jobs.getValue("stuck")
            assertEquals(1, stuck.attempts, "three silences in a row cost one attempt")
            assertEquals(0, stuck.signerTimeouts)
            assertEquals(OutboxState.PENDING, stuck.state)

            reachable = true
            processor.runPending()

            assertEquals(List(OutboxProcessor.TIMEOUTS_PER_ATTEMPT) { "stuck" } + "behind", ran.take(4))
            assertEquals(OutboxState.DONE, store.jobs.getValue("behind").state, "the job behind it gets its turn")
        }

    @Test
    fun `a job My Signet never answers for fails in the end`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var reachable = true
        val processor = processor(store, signerReachable = { reachable }) { _, _ ->
            reachable = false
            throw IOException("upload auth failed", Nip46Timeout("the signer did not answer within 30000ms"))
        }

        repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT * OutboxProcessor.DEFAULT_MAX_ATTEMPTS) {
            reachable = true
            processor.runPending()
        }

        val saved = store.jobs.getValue("job-1")
        assertEquals(OutboxState.FAILED, saved.state)
        assertEquals(OutboxProcessor.DEFAULT_MAX_ATTEMPTS, saved.attempts)
    }

    @Test
    fun `waiting on a Signet already known to be quiet counts for nothing`() = runBlocking {
        val store = FakeOutboxStore().apply { save(job()) }
        var reachable = true
        var pubkey: String? = TEST_PUBKEY
        var pass = 0
        val turnedBack = listOf<() -> Unit>(
            // The runner's own check after the wait for a relay.
            { reachable = false; throw SignerUnavailable("My Signet isn't answering right now.") },
            { throw SignetNotConnected() },
            { pubkey = null; throw NotLoggedIn() },
        )
        val processor = processor(store, activePubkey = { pubkey }, signerReachable = { reachable }) { _, _ ->
            turnedBack[pass % turnedBack.size]()
        }

        repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT * 3) {
            reachable = true
            pubkey = TEST_PUBKEY
            processor.runPending()
            pass++
        }

        val saved = store.jobs.getValue("job-1")
        assertEquals(0, saved.attempts, "none of these ever asked My Signet anything")
        assertEquals(0, saved.signerTimeouts)
    }

    @Test
    fun `a withdrawal sent to the back takes its claim's publish with it, still behind it`() = runBlocking {
        val store = FakeOutboxStore().apply {
            save(job("withdraw").copy(type = OutboxJobType.UNPUBLISH_CLAIM, claimId = "claim-1", createdAt = 1))
            save(job("other").copy(claimId = "claim-2", createdAt = 2))
            save(job("publish").copy(claimId = "claim-1", createdAt = 3))
        }
        var reachable = true
        val processor = processor(store, now = { 1_000 }, signerReachable = { reachable }) { job, _ ->
            if (job.id == "withdraw") {
                reachable = false
                throw Nip46Timeout("the signer did not answer 'sign_event' within 30000ms")
            }
        }

        repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT) {
            reachable = true
            processor.runPending()
        }

        assertEquals(
            listOf("other", "withdraw", "publish"),
            store.runnable(TEST_PUBKEY).map { it.id },
            "a claim's withdrawal must never run after its republish",
        )
    }

    /** Review A P2-1: a failure holds the jobs behind it on the same target, for the rest of the pass. */
    @Test
    fun `a withdrawal that fails holds its claim's republish in the same pass`() = runBlocking {
        val store = FakeOutboxStore().apply {
            save(job("withdraw").copy(type = OutboxJobType.UNPUBLISH_CLAIM, claimId = "claim-1", createdAt = 1))
            save(job("other").copy(claimId = "claim-2", createdAt = 2))
            save(job("publish").copy(claimId = "claim-1", createdAt = 3))
        }
        val ran = mutableListOf<String>()
        var failing = true
        val processor = processor(store) { job, _ ->
            ran += job.id
            if (job.id == "withdraw" && failing) throw IOException("1 of 4 people did not get it.")
        }

        processor.runPending()

        assertEquals(listOf("withdraw", "other"), ran, "the republish waits behind its withdrawal")
        assertEquals(0, store.jobs.getValue("publish").attempts)
        assertEquals(OutboxState.PENDING, store.jobs.getValue("publish").state)

        failing = false
        processor.runPending()
        assertEquals(listOf("withdraw", "other", "withdraw", "publish"), ran)
    }

    @Test
    fun `a job waiting for the network also holds the jobs behind it on its target`() = runBlocking {
        val store = FakeOutboxStore().apply {
            save(job("withdraw").copy(type = OutboxJobType.UNPUBLISH_TRAIN, claimId = null, payload = """{"trainId":"t-1"}""", createdAt = 1))
            save(job("publish").copy(type = OutboxJobType.PUBLISH_TRAIN, claimId = null, payload = """{"trainId":"t-1"}""", createdAt = 2))
        }
        val ran = mutableListOf<String>()
        val processor = processor(store) { job, _ ->
            ran += job.id
            if (job.id == "withdraw") throw NoNetworkYet("no relay is up yet")
        }

        processor.runPending()

        assertEquals(listOf("withdraw"), ran)
    }
}
