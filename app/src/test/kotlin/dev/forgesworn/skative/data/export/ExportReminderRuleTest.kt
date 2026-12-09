package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The export reminder's when-to-show rule (decisions-v0.2 §35): back after a
 * claim outlives the 7-day threshold, and -- once dismissed -- only after
 * the later of a 30-day floor and a fresh qualifying claim.
 */
class ExportReminderRuleTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000_000L * day // an arbitrary but roomy "now"

    @Test
    fun `no claims, nothing to remind about`() {
        assertFalse(ExportReminderRule.shouldShow(emptyList(), lastExportAt = null, dismissedAt = null, now = now))
    }

    @Test
    fun `a claim younger than 7 days does not show it yet`() {
        val claims = listOf(now - 3 * day)

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = null, now = now))
    }

    @Test
    fun `a claim older than 7 days and never exported shows it`() {
        val claims = listOf(now - 10 * day)

        assertTrue(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = null, now = now))
    }

    @Test
    fun `a claim older than 7 days but before the last export does not count`() {
        val claims = listOf(now - 10 * day)

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = now - 9 * day, dismissedAt = null, now = now))
    }

    @Test
    fun `a claim older than 7 days and after the last export shows it`() {
        val claims = listOf(now - 10 * day)

        assertTrue(ExportReminderRule.shouldShow(claims, lastExportAt = now - 20 * day, dismissedAt = null, now = now))
    }

    @Test
    fun `dismissed less than 30 days ago stays hidden no matter what claims exist`() {
        val dismissedAt = now - 10 * day
        val claims = listOf(now - 1 * day) // postdates the dismissal and is (eventually) old

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = dismissedAt, now = now))
    }

    @Test
    fun `30 days passed but no qualifying claim since dismissal stays hidden`() {
        val dismissedAt = now - 40 * day

        assertFalse(ExportReminderRule.shouldShow(emptyList(), lastExportAt = null, dismissedAt = dismissedAt, now = now))
    }

    @Test
    fun `30 days passed and a claim predating the dismissal does not bring it back`() {
        val dismissedAt = now - 40 * day
        val claims = listOf(dismissedAt - 1 * day) // old enough, but before the dismissal

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = dismissedAt, now = now))
    }

    @Test
    fun `30 days passed and a fresh claim old enough to matter brings it back`() {
        val dismissedAt = now - 40 * day
        val claims = listOf(dismissedAt + 5 * day) // postdates dismissal, and is now well past 7 days old

        assertTrue(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = dismissedAt, now = now))
    }

    @Test
    fun `a fresh claim old enough but before the 30-day floor waits for the floor`() {
        val dismissedAt = now - 10 * day
        // Postdates dismissal and is already older than 7 days, but the
        // 30-day floor since dismissal has not been reached yet.
        val claims = listOf(dismissedAt + 1 * day)

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = dismissedAt, now = now))
    }

    @Test
    fun `a fresh claim must also postdate the last export, not just the dismissal`() {
        val dismissedAt = now - 40 * day
        val lastExportAt = dismissedAt + 3 * day
        val claims = listOf(dismissedAt + 1 * day) // after the dismissal, but before the export that followed it

        assertFalse(ExportReminderRule.shouldShow(claims, lastExportAt = lastExportAt, dismissedAt = dismissedAt, now = now))
    }

    // -- §35 session 4: automatic backup gates the banner entirely --

    @Test
    fun `automatic backup on and healthy hides the banner however overdue the claims are`() {
        val claims = listOf(now - 100 * day)

        assertFalse(
            ExportReminderRule.shouldShow(
                claims,
                lastExportAt = null,
                dismissedAt = null,
                now = now,
                autoBackupOn = true,
                autoBackupFailing = false,
            ),
        )
    }

    @Test
    fun `automatic backup on but failing falls back to the ordinary rule`() {
        val claims = listOf(now - 10 * day)

        assertTrue(
            ExportReminderRule.shouldShow(
                claims,
                lastExportAt = null,
                dismissedAt = null,
                now = now,
                autoBackupOn = true,
                autoBackupFailing = true,
            ),
        )
    }

    @Test
    fun `automatic backup off falls back to the ordinary rule, whatever autoBackupFailing says`() {
        val claims = listOf(now - 10 * day)

        assertTrue(
            ExportReminderRule.shouldShow(
                claims,
                lastExportAt = null,
                dismissedAt = null,
                now = now,
                autoBackupOn = false,
                autoBackupFailing = false,
            ),
        )
    }

    @Test
    fun `the defaults preserve the pre-session-4 rule`() {
        val claims = listOf(now - 10 * day)

        assertTrue(ExportReminderRule.shouldShow(claims, lastExportAt = null, dismissedAt = null, now = now))
    }
}
