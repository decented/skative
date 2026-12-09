package dev.forgesworn.skative.notify

/**
 * What the inbox check has already told this rider about, per rider.
 *
 * [keys] runs oldest first, so trimming to the newest is dropping from the
 * front. [heldCount] is how many held gift wraps there were at the last
 * check, which is what "the count went up" is measured against.
 */
data class LedgerState(val keys: List<String>, val heldCount: Int) {

    /**
     * This state after a check that found [current], keeping the newest [cap] keys.
     *
     * Every key still current moves to the newest end first, so what is trimmed
     * is only what is no longer there to be told about again; and the cap never
     * cuts into the current keys themselves.
     */
    fun after(current: List<InboxItem>, heldCount: Int, cap: Int = MAX_KEYS): LedgerState {
        val currentKeys = current.map { it.key }.distinct()
        val kept = keys.filter { it !in currentKeys.toHashSet() } + currentKeys
        return LedgerState(kept.takeLast(maxOf(cap, currentKeys.size)), heldCount)
    }

    companion object {
        const val MAX_KEYS = 500
    }
}

/**
 * Where [LedgerState] is kept between checks.
 *
 * An interface so [InboxNotifier]'s decisions are tested against a map and not
 * a DataStore.
 */
interface InboxLedger {
    /** Null until the first check for [owner] has seeded it. */
    suspend fun load(owner: String): LedgerState?
    suspend fun save(owner: String, state: LedgerState)

    /** Forgets every rider's state, so the next check seeds again. */
    suspend fun clearAll()
}
