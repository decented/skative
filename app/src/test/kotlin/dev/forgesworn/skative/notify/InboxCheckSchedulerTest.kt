package dev.forgesworn.skative.notify

import androidx.work.NetworkType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The settings as WorkManager's period and network constraint (§25d). */
class InboxCheckSchedulerTest {

    @Test
    fun `each interval chip is its hours in minutes`() {
        assertEquals(60L, InboxCheckScheduler.plan(1, false).intervalMinutes)
        assertEquals(180L, InboxCheckScheduler.plan(3, false).intervalMinutes)
        assertEquals(360L, InboxCheckScheduler.plan(6, false).intervalMinutes)
    }

    @Test
    fun `Wi-Fi only is unmetered, otherwise any connection`() {
        assertEquals(NetworkType.UNMETERED, InboxCheckScheduler.plan(3, wifiOnly = true).networkType)
        assertEquals(NetworkType.CONNECTED, InboxCheckScheduler.plan(3, wifiOnly = false).networkType)
    }

    @Test
    fun `anything that is not a chip reads as every 3 hours`() {
        assertEquals(180L, InboxCheckScheduler.plan(0, false).intervalMinutes)
        assertEquals(180L, InboxCheckScheduler.plan(12, false).intervalMinutes)
    }

    /**
     * WorkManager skips a periodic run that starts before its period is up
     * (WorkerWrapper: "being executed before schedule"), so forcing the
     * periodic job's JobScheduler job never reaches the worker after the first
     * run. A check on demand has to be one-time work, or it is a no-op.
     */
    @Test
    fun `a check on demand is one-time work that runs the inbox worker`() {
        val spec = InboxCheckScheduler.checkNowRequest(wifiOnly = false).workSpec
        assertFalse(spec.isPeriodic)
        assertEquals(InboxCheckWorker::class.java.name, spec.workerClassName)
        assertEquals(0L, spec.initialDelay)
    }

    @Test
    fun `a check on demand keeps the Wi-Fi only choice`() {
        assertEquals(NetworkType.UNMETERED, InboxCheckScheduler.checkNowRequest(wifiOnly = true).workSpec.constraints.requiredNetworkType)
        assertEquals(NetworkType.CONNECTED, InboxCheckScheduler.checkNowRequest(wifiOnly = false).workSpec.constraints.requiredNetworkType)
    }

    @Test
    fun `the periodic job is wanted only while logged in with notifications on`() {
        assertEquals(true, InboxCheckScheduler.wanted(loggedIn = true, enabled = true))
        assertEquals(false, InboxCheckScheduler.wanted(loggedIn = false, enabled = true), "logged out: nothing to check for")
        assertEquals(false, InboxCheckScheduler.wanted(loggedIn = true, enabled = false))
    }
}
