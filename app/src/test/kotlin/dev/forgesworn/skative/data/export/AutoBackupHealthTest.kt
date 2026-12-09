package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When the automatic backup counts as "failing" (decisions-v0.2 §35 session 4, decision 6; review round 1, P2-7). */
class AutoBackupHealthTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000_000L * day

    @Test
    fun `off is never failing, whatever its history`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = false,
                lastFailureAt = now,
                lastRunAt = null,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `on, just switched on and never run yet, is not failing`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = null,
                enabledAt = now - 1 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `a recorded failure is failing, even with a recent successful run before it`() {
        assertTrue(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = now - 1 * day,
                lastRunAt = now - 2 * day,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `a run within two intervals and no failure is healthy`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 10 * day,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `no run within two intervals is failing, even with no recorded failure`() {
        assertTrue(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 15 * day,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `exactly two intervals since the last run counts as failing`() {
        assertTrue(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 14 * day,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `a daily interval's two-interval floor is two days, not two weeks`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 1 * day,
                enabledAt = now - 100 * day,
                intervalMs = 1 * day,
                now = now,
            ),
        )
        assertTrue(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 3 * day,
                enabledAt = now - 100 * day,
                intervalMs = 1 * day,
                now = now,
            ),
        )
    }

    /**
     * The bug review round 1 flagged (P2-7): with no `enabledAt` floor, a
     * schedule that is switched on and never once completes a run -- every
     * attempt fails a constraint, or WorkManager silently drops the job --
     * read as merely "hasn't had the chance yet" forever, because
     * `lastRunAt` alone never becomes non-null to start the clock.
     */
    @Test
    fun `never run, switched on two intervals ago, is failing`() {
        assertTrue(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = null,
                enabledAt = now - 15 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `never run, switched on within two intervals, is not yet failing`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = null,
                enabledAt = now - 10 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }

    @Test
    fun `a stale enabledAt does not matter once a run has happened more recently`() {
        assertFalse(
            AutoBackupHealth.isFailing(
                enabled = true,
                lastFailureAt = null,
                lastRunAt = now - 1 * day,
                enabledAt = now - 100 * day,
                intervalMs = 7 * day,
                now = now,
            ),
        )
    }
}
