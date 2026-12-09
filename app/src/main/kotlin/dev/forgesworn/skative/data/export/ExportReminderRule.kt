package dev.forgesworn.skative.data.export

/**
 * When the Bag's export reminder banner is allowed to show (decisions-v0.2
 * §35). Pure and table-driven so the rule can be tested without a device or
 * a ViewModel -- [ScrapbookBackupViewModel.showReminder] is a thin wrapper
 * over [shouldShow].
 */
object ExportReminderRule {

    const val REMINDER_AGE_MS: Long = 7L * 24 * 60 * 60 * 1000
    const val DISMISS_FLOOR_MS: Long = 30L * 24 * 60 * 60 * 1000

    /**
     * @param claimTimestamps every claim's `claimedAt`, unsorted.
     * @param lastExportAt when the scrapbook was last exported, or `null` if never.
     * @param dismissedAt when the rider last closed the banner, or `null` if it has
     *   never been dismissed (or a fresh export has since cleared that dismissal).
     * @param now defaulted for callers, overridden by tests.
     * @param autoBackupOn whether the automatic backup (§35 session 4) is switched
     *   on. When it is on and not [autoBackupFailing], the reminder never shows --
     *   there is a quiet line in Settings doing this banner's job instead.
     * @param autoBackupFailing [AutoBackupHealth.isFailing]'s answer. Ignored
     *   while [autoBackupOn] is false.
     *
     * Undismissed, the rule is the original one: any claim older than the
     * 7-day threshold that was made after the last export. Once dismissed,
     * the banner stays down until *both* are true -- 30 days have passed
     * since the dismissal, and a claim made after the dismissal (and still
     * after the last export) has itself gone past the 7-day threshold. That
     * is "whichever is later": neither floor alone brings it back.
     */
    fun shouldShow(
        claimTimestamps: List<Long>,
        lastExportAt: Long?,
        dismissedAt: Long?,
        now: Long = System.currentTimeMillis(),
        autoBackupOn: Boolean = false,
        autoBackupFailing: Boolean = false,
    ): Boolean {
        if (autoBackupOn && !autoBackupFailing) return false
        val cutoff = now - REMINDER_AGE_MS
        val exportFloor = lastExportAt ?: 0L
        return if (dismissedAt == null) {
            claimTimestamps.any { claimedAt -> claimedAt < cutoff && claimedAt > exportFloor }
        } else {
            val thirtyDaysPassed = now - dismissedAt >= DISMISS_FLOOR_MS
            thirtyDaysPassed && claimTimestamps.any { claimedAt ->
                claimedAt > dismissedAt && claimedAt < cutoff && claimedAt > exportFloor
            }
        }
    }
}
