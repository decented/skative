package dev.forgesworn.skative.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.IOException
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Where Skative hears that Android has finished replacing it -- the other
 * half of [UpdateInstallResultReceiver]'s job, for the case that receiver was
 * built to cover but cannot: the [android.content.pm.PackageInstaller]
 * session's own success broadcast reached no process at all, because the one
 * that started the install is the one the replacement just killed, and
 * nothing new was launched to hear it.
 *
 * `MY_PACKAGE_REPLACED` is delivered to every manifest receiver the *new*
 * package declares for it, and only to this app's own -- there is nothing to
 * export here, in the same way there is nothing to export on
 * [UpdateInstallResultReceiver]. The only question this asks is "did this
 * device ask for that", which [UpdateLandedNotifier]'s pending flag answers:
 * an `adb install -r` during development fires this exact same broadcast,
 * and without that flag it would get a notification meant for a rider who
 * tapped Install, not a developer at a terminal.
 */
class UpdateLandedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val appContext = context.applicationContext
        handleUpdateBroadcast {
            UpdateLandedNotifier.notifyIfPending(appContext, DataStorePendingInstallStore(appContext))
        }
    }
}

internal fun BroadcastReceiver.handleUpdateBroadcast(work: suspend () -> Unit) {
    val pending = goAsync()
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        try {
            work()
        } catch (error: IOException) {
            android.util.Log.w("SkativeUpdate", "Could not persist the install result", error)
        } finally {
            pending.finish()
        }
    }
}
