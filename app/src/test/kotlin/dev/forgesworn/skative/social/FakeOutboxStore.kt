package dev.forgesworn.skative.social

/** The pubkey [FakeOutboxStore]'s tests queue jobs as. */
const val TEST_PUBKEY: String = "abababababababababababababababababababababababababababababababab"

/** The outbox in a map, for tests that need one without Room. */
class FakeOutboxStore : OutboxStore {
    val jobs = linkedMapOf<String, OutboxJob>()

    /** Every distinct progress value that actually reached the store, in order. */
    val progressWrites = mutableListOf<Int>()

    override suspend fun runnable(pubkey: String): List<OutboxJob> =
        runnable().filter { it.pubkey.equals(pubkey, ignoreCase = true) }

    /** Everything waiting, whoever queued it, oldest first as Room has it. */
    fun runnable(): List<OutboxJob> =
        jobs.values.filter { it.state == OutboxState.PENDING || it.state == OutboxState.RUNNING }
            .sortedBy { it.createdAt }

    override suspend fun save(job: OutboxJob) {
        if (jobs.containsKey(job.id) && jobs.getValue(job.id).progress != job.progress) {
            progressWrites.add(job.progress)
        }
        jobs[job.id] = job
    }

    override suspend fun byId(id: String): OutboxJob? = jobs[id]

    override suspend fun delete(id: String) {
        jobs.remove(id)
    }

    override suspend fun purgeDone(keepNewest: Int) {
        val doomed = jobs.values.filter { it.state == OutboxState.DONE }
            .sortedByDescending { it.updatedAt }
            .drop(keepNewest)
        doomed.forEach { jobs.remove(it.id) }
    }
}
