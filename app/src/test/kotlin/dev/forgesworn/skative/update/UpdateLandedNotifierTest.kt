package dev.forgesworn.skative.update

import android.app.NotificationManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Whether the rider is told Skative is back comes down to one flag,
 * [PendingInstall], read from whichever of two receivers hears it first --
 * [UpdateInstallResultReceiver] if the process that started the install is
 * still running to hear the session's own success broadcast, or
 * [UpdateLandedReceiver]'s `MY_PACKAGE_REPLACED` if it is not (the usual
 * case: the install that just landed is what killed that process).
 *
 * What matters is that the flag is consumed, not merely read: a rider must
 * be told once, not for every broadcast that happens to fire for the same
 * install, and an `adb install -r` that never set the flag must not be told
 * at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UpdateLandedNotifierTest {

    private class FakePendingInstallStore(var pending: PendingInstall? = null) : PendingInstallStore {
        override suspend fun takePending(): PendingInstall? = pending.also { pending = null }
        override suspend fun setPending(value: PendingInstall?) {
            pending = value
        }
    }

    @Test
    fun `two receivers can claim the persisted pending install only once`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val stores = List(2) { DataStorePendingInstallStore(context) }
        val install = PendingInstall(41, "0.3.0")
        stores.first().setPending(install)
        val taken = stores.map { async { it.takePending() } }.awaitAll()
        assertEquals(listOf(install), taken.filterNotNull())
    }

    private fun notificationCount(context: android.content.Context): Int =
        Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications.size

    @Test
    fun `an adb install -r that never set the flag gets nothing`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        val store = FakePendingInstallStore(pending = null)

        UpdateLandedNotifier.notifyIfPending(context, store)

        assertEquals(0, notificationCount(context))
    }

    @Test
    fun `a landed install gets exactly one notification and consumes the flag`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        val store = FakePendingInstallStore(pending = PendingInstall(appVersionCode = 41, targetVersionName = "0.3.0"))

        UpdateLandedNotifier.notifyIfPending(context, store)

        assertEquals(1, notificationCount(context))
        assertNull(store.pending, "consumed, so a second broadcast for the same install finds nothing to post")
    }

    @Test
    fun `a second broadcast for the same landed install does not post a second time`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        val store = FakePendingInstallStore(pending = PendingInstall(appVersionCode = 41, targetVersionName = null))

        UpdateLandedNotifier.notifyIfPending(context, store) // e.g. the session's own broadcast
        UpdateLandedNotifier.notifyIfPending(context, store) // e.g. MY_PACKAGE_REPLACED, moments later

        assertEquals(1, notificationCount(context))
    }

    @Test
    fun `a rider with notifications off is not posted to, but the flag is still consumed`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        val store = FakePendingInstallStore(pending = PendingInstall(appVersionCode = 41, targetVersionName = null))

        UpdateLandedNotifier.notifyIfPending(context, store)

        assertEquals(0, notificationCount(context))
        assertTrue(store.pending == null, "the wait is over either way -- nothing is left pending on it")
    }
}
