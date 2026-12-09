package dev.forgesworn.skative.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import dev.forgesworn.skative.data.SkativeContainer

/**
 * Where a [PackageInstaller] session's answer arrives.
 *
 * Declared in the manifest rather than registered with `registerReceiver`,
 * because the interesting answers come in after Skative has stopped existing.
 * The rider says yes, the app closes its own task so the package manager does
 * not tear it out mid-frame, and roughly a minute later Play Protect decides:
 *
 *     Finsky VerifyApps: Returning package verification result id=74,
 *                        result=REJECT
 *     PackageInstallerSession: Failed to verify session
 *
 * A dynamically registered receiver lives and dies with the process that
 * registered it, so that rejection was delivered to nobody at all, and the
 * next time the rider opened Settings the section offered them the same
 * "Download and install" button with nothing said about why the last one had
 * not worked. Android starts a process for a manifest receiver; it will not
 * start one for a registered one.
 *
 * Not exported: the only sender is [ApkInstaller]'s own `PendingIntent`, and
 * the session id it names is the one thing standing between "the install
 * failed" and anyone on the phone being able to say so.
 */
class UpdateInstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        val appContext = context.applicationContext

        // Whether this process was already drawing Settings or was started by
        // this very broadcast, `SkativeApplication.onCreate` has run and the
        // container exists -- so there is exactly one installer to tell, and
        // it is the one the Updates section is collecting from.
        val installer = SkativeContainer.get(appContext).updates
        val pendingInstall = DataStorePendingInstallStore(appContext)

        // The outcome goes to DataStore on the app scope, and a broadcast
        // receiver's process is fair game the instant `onReceive` returns.
        // goAsync is what keeps it alive long enough for the writes that are
        // the entire point of this class -- the outcome itself, and now
        // whatever a landed or failed install means for the pending-notify
        // flag [ApkInstaller] set before it committed.
        handleUpdateBroadcast {
            installer.onSessionStatus(status, message, confirm).join()

            when (ApkInstaller.outcomeFor(status, message)) {
                // The install this device started is the one that just
                // landed: tell the rider, if [UpdateLandedNotifier] finds the
                // flag [ApkInstaller] set still set. `MY_PACKAGE_REPLACED`
                // (UpdateLandedReceiver) can fire for the same install too --
                // notifyIfPending clears the flag on its way out, so whichever
                // of the two arrives first is the one that posts.
                is InstallOutcome.Installed -> UpdateLandedNotifier.notifyIfPending(appContext, pendingInstall)
                // A rider still looking at this same process does not need a
                // notification for an install that did not happen -- and
                // leaving the flag set would tell them it landed if a later,
                // unrelated `MY_PACKAGE_REPLACED` ever arrived (an `adb
                // install -r`, say).
                is InstallOutcome.Failed -> pendingInstall.setPending(null)
                InstallOutcome.NeedsConfirmation -> Unit
            }
        }
    }
}
