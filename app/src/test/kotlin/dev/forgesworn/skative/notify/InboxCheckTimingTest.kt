package dev.forgesworn.skative.notify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How long the inbox check waits for My Signet and the wraps it opens (§25d). */
class InboxCheckTimingTest {

    @Test
    fun `a cold start waits up to 30 s for My Signet, a warm one 10 s`() {
        assertEquals(30_000L, InboxCheckTiming.signetWaitMillis(reachableAtStart = false))
        assertEquals(10_000L, InboxCheckTiming.signetWaitMillis(reachableAtStart = true))
    }

    @Test
    fun `the opened wraps get what is left of 90 s, at most 45 s`() {
        assertEquals(45_000L, InboxCheckTiming.openWaitMillis(1_000L))
        assertEquals(5_000L, InboxCheckTiming.openWaitMillis(85_000L))
        assertEquals(0L, InboxCheckTiming.openWaitMillis(95_000L))
    }

    @Test
    fun `the worst case stays inside the budget`() {
        // relays 10 s + first idle 45 s + My Signet 30 s, then whatever is left.
        val elapsed = 10_000L + 45_000L + InboxCheckTiming.signetWaitMillis(false)
        assertTrue(elapsed + InboxCheckTiming.openWaitMillis(elapsed) <= InboxCheckTiming.RUN_BUDGET_MS)
    }
}
