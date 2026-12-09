package dev.forgesworn.skative.protocol

/**
 * NIP-01's rule for which copy of a replaceable or addressable slot stands:
 * the newest `created_at`, and on a tie the lowest event id.
 *
 * Two questions, because a held row and a held tombstone answer a tie
 * differently:
 *
 * - [mayReplace]: may an incoming copy overwrite the row this device holds?
 *   A tie with the same id is the same event again, and a tie with a row
 *   whose id is not known yet is the relay echoing back the rider's own
 *   optimistic write; both are let through, as every ingest here always did.
 * - [outlives]: does an incoming copy stand after a revocation or withdrawal
 *   this device remembers? Only if it is strictly newer, or ties and wins on
 *   id. A tie against a tombstone with no id (the rider's own withdrawal)
 *   goes to the tombstone.
 */
object Replaceable {

    fun mayReplace(incomingAt: Long, incomingId: String?, heldAt: Long, heldId: String?): Boolean = when {
        incomingAt != heldAt -> incomingAt > heldAt
        heldId == null || incomingId == null -> true
        else -> incomingId.lowercase() <= heldId.lowercase()
    }

    fun outlives(incomingAt: Long, incomingId: String?, tombstoneAt: Long, tombstoneId: String?): Boolean = when {
        incomingAt != tombstoneAt -> incomingAt > tombstoneAt
        tombstoneId == null || incomingId == null -> false
        else -> incomingId.lowercase() < tombstoneId.lowercase()
    }
}
