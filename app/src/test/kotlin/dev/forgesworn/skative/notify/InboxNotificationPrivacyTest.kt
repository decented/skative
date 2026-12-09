package dev.forgesworn.skative.notify

import android.app.Notification
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** On the lock screen an inbox notification says only that something is new: no names, no tricks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class InboxNotificationPrivacyTest {

    @Test
    fun `private on the lock screen, with a public version that names nothing`() {
        val poster = AndroidInboxPoster(RuntimeEnvironment.getApplication())
        val note = InboxNote(id = 1, title = "Sam vouched your Switch Kickflip on Ledge", target = InboxTarget.Friends)

        val notification = poster.build(note)

        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("Sam vouched your Switch Kickflip on Ledge", notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        val public = notification.publicVersion
        assertEquals("Something new in Skative", public.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(null, public.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(AndroidInboxPoster.CHANNEL_ID, public.channelId)
    }

    @Test
    fun `cancelling clears the inbox notifications and leaves other channels alone`() {
        val context = RuntimeEnvironment.getApplication()
        val poster = AndroidInboxPoster(context)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(
            android.app.NotificationChannel(AndroidInboxPoster.CHANNEL_ID, "From friends", android.app.NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.notify(7, poster.build(InboxNote(id = 7, title = "Sam sent you a clip", target = InboxTarget.Friends)))
        manager.notify(
            4200,
            androidx.core.app.NotificationCompat.Builder(context, "updates").setSmallIcon(dev.forgesworn.skative.R.drawable.ic_skative_mark).build(),
        )

        poster.cancelAll()

        assertEquals(listOf(4200), manager.activeNotifications.map { it.id })
    }

    @Test
    fun `a tap carries the rider it was posted for`() {
        val poster = AndroidInboxPoster(RuntimeEnvironment.getApplication())
        val note = InboxNote(id = 1, title = "Your move", target = InboxTarget.Game("g1"), owner = "abc123")

        val tap = org.robolectric.Shadows.shadowOf(poster.openIntent(note)).savedIntent

        assertEquals("abc123", tap.getStringExtra(InboxTarget.OWNER_EXTRA))
        assertEquals("game:g1", tap.getStringExtra(InboxTarget.EXTRA))
    }

    @Test
    fun `the status bar icon is the one-colour mark`() {
        val poster = AndroidInboxPoster(RuntimeEnvironment.getApplication())
        val notification = poster.build(InboxNote(id = 1, title = "Sam sent you a clip", target = InboxTarget.Friends))

        assertEquals(dev.forgesworn.skative.R.drawable.ic_stat_skative, notification.smallIcon.resId)
        assertEquals(dev.forgesworn.skative.R.drawable.ic_stat_skative, notification.publicVersion.smallIcon.resId)
    }
}
