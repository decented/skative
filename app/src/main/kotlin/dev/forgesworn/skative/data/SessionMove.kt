package dev.forgesworn.skative.data

/**
 * What moving one clip between sessions actually comes to
 * (decisions-v0.2 §3: sessions are editable).
 *
 * Pure, and separate from [ScrapbookRepository], because the interesting part
 * is not the writing: it is deciding whether the session the clip is leaving
 * should still exist afterwards. A session with no clips left in it is not a
 * session -- it would draw an empty card on the timeline forever -- but a
 * train groups by session too, so one that still has a train in it is not
 * empty however few claims it has.
 */
object SessionMove {

    sealed interface Plan {
        /** The claim is already where it was asked to go. */
        data object AlreadyThere : Plan

        /** The named session is not there: a stale sheet, or a deleted session. */
        data object NoSuchSession : Plan

        /**
         * [targetSessionId] null means a new session has to be made from the
         * claim itself first. [emptiedSessionId] is the session the claim left,
         * when nothing else is holding it up.
         */
        data class Move(val targetSessionId: String?, val emptiedSessionId: String?) : Plan
    }

    /**
     * [targetSessionId] null asks for a session of the claim's own.
     * [claimsInCurrentSession] and [trainsInCurrentSession] are counted before
     * the move, this claim included.
     */
    fun plan(
        currentSessionId: String,
        targetSessionId: String?,
        targetExists: Boolean,
        claimsInCurrentSession: Int,
        trainsInCurrentSession: Int,
    ): Plan {
        if (targetSessionId == currentSessionId) return Plan.AlreadyThere
        if (targetSessionId != null && !targetExists) return Plan.NoSuchSession
        // A clip that is the only thing in its session and is asked for "a
        // session of its own" already has one; making a second and deleting the
        // first would churn ids for nothing.
        if (targetSessionId == null && claimsInCurrentSession <= 1 && trainsInCurrentSession == 0) {
            return Plan.AlreadyThere
        }
        val emptied = currentSessionId.takeIf {
            claimsInCurrentSession - 1 <= 0 && trainsInCurrentSession == 0
        }
        return Plan.Move(targetSessionId = targetSessionId, emptiedSessionId = emptied)
    }
}
