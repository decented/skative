package dev.forgesworn.skative.data.export

/**
 * Whether the automatic backup is in a state worth telling the rider about
 * (decisions-v0.2 §35 session 4, decision 6): "failing" is the last attempt
 * having failed outright, or the schedule having gone quiet -- no run has
 * completed, success or a harmless skip, within two intervals of whichever
 * is later: the last run, or the moment the rider switched it on.
 *
 * Pure so [ExportReminderRule] and Settings can both ask it the same
 * question without a ViewModel or a clock of their own to disagree about.
 */
object AutoBackupHealth {

    /**
     * @param enabled whether automatic backup is switched on at all. Off is
     *   never "failing" -- there is nothing running to fail.
     * @param lastFailureAt when the most recent attempt failed, or null if
     *   the most recent attempt did not (a success clears this).
     * @param lastRunAt when the schedule last completed without throwing,
     *   whether it wrote a fresh zip or skipped because nothing had changed
     *   -- both are the schedule doing its job. Null if it has never
     *   completed a run at all.
     * @param enabledAt when the switch was last turned on. Without this, a
     *   schedule that is switched on and then never actually runs -- every
     *   scheduled attempt fails a constraint, or WorkManager silently drops
     *   the job -- reads as "hasn't had the chance yet" forever, because
     *   [lastRunAt] alone never becomes non-null to start the clock (review
     *   round 1, P2-7). Measuring from `max(lastRunAt, enabledAt)` means a
     *   schedule that has been on for two intervals with nothing to show for
     *   it is failing, whether or not it has ever completed a single run.
     * @param intervalMs the rider's chosen interval, in milliseconds.
     */
    fun isFailing(
        enabled: Boolean,
        lastFailureAt: Long?,
        lastRunAt: Long?,
        enabledAt: Long?,
        intervalMs: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!enabled) return false
        if (lastFailureAt != null) return true
        val reference = maxOf(lastRunAt ?: 0L, enabledAt ?: 0L)
        if (reference == 0L) return false
        return now - reference >= 2 * intervalMs
    }
}
