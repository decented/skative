package dev.forgesworn.skative.notify

/**
 * What the inbox check does the moment the rider leaves the app (§25d): what
 * they saw while it was open is not news, so the ledger is brought up to date
 * without posting.
 *
 * It reads what is there *now* and does not wait for the feed to settle.
 * Waiting would mark whatever landed in that gap as seen although it was
 * never shown or notified; left unmarked, it is told about by the next
 * background check.
 */
class LeavingCheck(
    private val enabled: suspend () -> Boolean,
    private val notifier: InboxNotifier,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** The check's outcome, or null when notifications are switched off. */
    suspend fun run(): InboxNotifier.Outcome? =
        if (enabled()) notifier.check(now(), post = false) else null
}
