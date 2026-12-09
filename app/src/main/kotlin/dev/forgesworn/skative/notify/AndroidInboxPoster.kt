package dev.forgesworn.skative.notify

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dev.forgesworn.skative.MainActivity
import dev.forgesworn.skative.R

/**
 * Posts [InboxNote]s on the "From friends" channel (§25d).
 *
 * Silent when the rider has notifications off or never granted the permission
 * on API 33+: the check itself still ran and its ledger moved on, so the
 * rider is not told twice later.
 */
class AndroidInboxPoster(context: Context) : InboxPoster {

    private val context = context.applicationContext

    override fun post(notes: List<InboxNote>) {
        if (notes.isEmpty()) return
        ensureChannel()
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        // The runtime permission, read where the post is: that is the pattern
        // lint accepts as guarding a notify call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        for (note in notes) {
            manager.notify(note.id, build(note))
        }
    }

    /**
     * Takes down every inbox notification still in the shade, leaving the other
     * channels' (the update one) alone. A rider who logs out, or hands the
     * phone to another, should not keep the last rider's friends' names there.
     */
    override fun cancelAll() {
        val manager = context.getSystemService<NotificationManager>() ?: return
        manager.activeNotifications
            .filter { it.notification.channelId == CHANNEL_ID }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /**
     * Private on the lock screen: the full line (a friend's name, a trick) is
     * only shown once the phone is unlocked; until then the public version
     * says just that something is new.
     */
    internal fun build(note: InboxNote) = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_skative)
        .setContentTitle(note.title)
        .setContentIntent(openIntent(note))
        .setAutoCancel(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_skative)
                .setContentTitle(InboxCopy.LOCK_SCREEN)
                .build(),
        )
        .build()

    /**
     * Each note's own request code: an Intent's extras are not part of what
     * makes two PendingIntents the same, so with one code every notification
     * would open whichever was posted last.
     */
    internal fun openIntent(note: InboxNote): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            note.target?.let { putExtra(InboxTarget.EXTRA, it.encode()) }
            note.owner?.let { putExtra(InboxTarget.OWNER_EXTRA, it) }
        }
        return PendingIntent.getActivity(
            context,
            note.id,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService<NotificationManager>() ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, InboxCopy.CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    companion object {
        const val CHANNEL_ID = "inbox"
    }
}
