package dev.forgesworn.skative.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import dev.forgesworn.skative.MainActivity
import dev.forgesworn.skative.R

/**
 * An install this device started and has not yet told the rider about the
 * end of.
 *
 * [appVersionCode] is the version Skative was on *before* the install --
 * kept for the same self-expiring reason [InstallFailure.appVersionCode] is:
 * it is what tells a stray flag apart from a real one, if that is ever
 * needed. [targetVersionName] is the release it was reaching for, carried
 * along only because [ApkInstaller] already has it to hand at the point this
 * is written, and it is what lets the notification say which version landed
 * instead of just that one did.
 */
data class PendingInstall(val appVersionCode: Int, val targetVersionName: String?)

/**
 * Where "an install is waiting to be told about" is kept between the process
 * that started it and the one -- often a different one -- that is running
 * when Android finishes replacing the package.
 *
 * An interface for [InstallOutcomeStore]'s reason: a test that wants to check
 * "does a landed update get exactly one notification" should be checking
 * that logic, not DataStore.
 */
interface PendingInstallStore {
    suspend fun takePending(): PendingInstall?
    suspend fun setPending(value: PendingInstall?)
}

/** [PendingInstallStore] backed by [UpdatePreferences] (Preferences DataStore) for real app use. */
class DataStorePendingInstallStore(context: Context) : PendingInstallStore {
    private val preferences = UpdatePreferences(context.applicationContext)
    override suspend fun takePending(): PendingInstall? = preferences.takePendingInstall()
    override suspend fun setPending(value: PendingInstall?) = preferences.setPendingInstall(value)
}

/**
 * Tells the rider Skative is back, from whichever of two receivers hears it
 * first: [UpdateInstallResultReceiver], if the [android.content.pm.PackageInstaller]
 * session's own success broadcast reaches a process that is still running, or
 * [UpdateLandedReceiver]'s `MY_PACKAGE_REPLACED`, if it does not. Both call
 * [notifyIfPending] rather than posting directly, so there is exactly one
 * place that decides whether to -- and exactly one place a rider could ever
 * be told twice, if that were to happen.
 */
object UpdateLandedNotifier {
    private const val CHANNEL_ID = "updates"
    private const val CHANNEL_NAME = "Updates"
    private const val NOTIFICATION_ID = 4200

    /**
     * Posts the notification if, and only if, [store] says an install is
     * still waiting to be told about -- and clears the flag the moment it
     * finds one set, before posting, so a second broadcast for the same
     * update (both receivers can plausibly fire for one install) finds
     * nothing left to notify about. An `adb install -r` during development
     * fires the same `MY_PACKAGE_REPLACED` broadcast this app hears, but
     * never wrote the flag in the first place, so it is silently ignored.
     */
    suspend fun notifyIfPending(context: Context, store: PendingInstallStore) {
        val pending = store.takePending() ?: return
        post(context, pending.targetVersionName)
    }

    private fun post(context: Context, targetVersionName: String?) {
        ensureChannel(context)

        // A rider who has turned notifications off for Skative, or never
        // granted POST_NOTIFICATIONS on API 33+, gets nothing here -- not a
        // SecurityException from the platform. The permission is asked for
        // once, at the tap that starts the install (SettingsScreen), and a
        // refusal is not this function's business to work around.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val text = if (targetVersionName != null) "Tap to open. Now on $targetVersionName." else "Tap to open."

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            // The v2 mark in one colour at 24dp, a status-bar icon of its own
            // (ic_stat_skative), the same one the inbox notifications use.
            .setSmallIcon(R.drawable.ic_stat_skative)
            .setContentTitle("Skative is updated")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        // areNotificationsEnabled() above is the polite check; the permission
        // can still be revoked between it and here, so a SecurityException is
        // handled too rather than allowed to crash a broadcast receiver.
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Permission revoked in the gap: nothing to tell the rider.
        }
    }

    /**
     * Channels are required from Android 8 on and are cheap to recreate --
     * the platform no-ops if one by this id already exists with the same
     * settings, so this runs on every post rather than once at app start.
     * Default importance, not high: this is "the app you were already
     * waiting on came back", not an alert that needs to interrupt.
     */
    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService<NotificationManager>() ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT),
        )
    }
}
