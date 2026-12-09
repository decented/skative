package dev.forgesworn.skative.notify

import android.app.Activity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ForegroundTrackerTest {

    @Test
    fun `in front while any activity is started, and the callback fires when the last one stops`() {
        val tracker = ForegroundTracker()
        var left = 0
        tracker.onLeftForeground = { left++ }
        val a = Robolectric.buildActivity(Activity::class.java).get()
        val b = Robolectric.buildActivity(Activity::class.java).get()

        assertFalse(tracker.isForeground)
        tracker.onActivityStarted(a)
        assertTrue(tracker.isForeground)
        tracker.onActivityStarted(b)
        tracker.onActivityStopped(a)
        assertTrue(tracker.isForeground, "the second activity started before the first stopped")
        assertEquals(0, left)

        tracker.onActivityStopped(b)
        assertFalse(tracker.isForeground)
        assertEquals(1, left)
    }
}
