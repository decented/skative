package dev.forgesworn.skative.update

import android.content.pm.PackageInstaller
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What happens between "yes, install it" and the app coming back.
 *
 * The old code stopped listening to the session the moment Android said it
 * wanted the rider's confirmation, so an abort, a Play Protect block and a
 * success were all indistinguishable from each other and from nothing
 * happening at all -- the section sat on "Waiting for the install
 * confirmation..." until the rider left Settings. Worse, the app stayed in the
 * foreground while Android replaced it underneath, so the package manager
 * force-stopped the process and force-removed the task mid-frame:
 *
 *     ActivityManager: Force stopping dev.forgesworn.skative: installPackageLI
 *     ActivityManager: Killing 27924:dev.forgesworn.skative (adj 0)
 *     ActivityTaskManager: Force removing ActivityRecord{... t49 f}}: app died,
 *                          no saved state
 *
 * These are the two decisions that were never written down anywhere testable:
 * what a session status means, and what the rider's answer to Android's dialog
 * does to the state the section is drawing.
 */
class InstallHandoffTest {

    @Test
    fun `the status that asks for the rider's confirmation is not an outcome yet`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_PENDING_USER_ACTION, null)

        assertEquals(InstallOutcome.NeedsConfirmation, outcome)
    }

    @Test
    fun `a finished session is a finished session`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_SUCCESS, null)

        assertEquals(InstallOutcome.Installed, outcome)
    }

    @Test
    fun `cancelling Android's dialog says so, rather than leaving a spinner running`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_FAILURE_ABORTED, null)

        val reason = (outcome as InstallOutcome.Failed).reason
        assertTrue(reason.contains("cancel", ignoreCase = true), reason)
    }

    /**
     * Play Protect refuses a build it has not seen before, which every Skative
     * release is. The rider can get past it -- the block's own dialog has an
     * "Install anyway" behind "More details" -- but only if they are told that
     * is what happened rather than "installer status 2".
     */
    @Test
    fun `a Play Protect block names Play Protect and the way past it`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_FAILURE_BLOCKED, null)

        val reason = (outcome as InstallOutcome.Failed).reason
        assertTrue(reason.contains("Play Protect"), reason)
        assertTrue(reason.contains("anyway", ignoreCase = true), reason)
    }

    @Test
    fun `not enough space says it is space, because that is the one the rider can fix`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_FAILURE_STORAGE, null)

        val reason = (outcome as InstallOutcome.Failed).reason
        assertTrue(reason.contains("space", ignoreCase = true), reason)
    }

    @Test
    fun `a status with no words of its own still carries the installer's message`() {
        val outcome = ApkInstaller.outcomeFor(PackageInstaller.STATUS_FAILURE, "INSTALL_FAILED_OLDER_SDK")

        val reason = (outcome as InstallOutcome.Failed).reason
        assertTrue(reason.contains("INSTALL_FAILED_OLDER_SDK"), reason)
    }

    @Test
    fun `an unknown status is reported rather than swallowed`() {
        val outcome = ApkInstaller.outcomeFor(9999, null)

        val reason = (outcome as InstallOutcome.Failed).reason
        assertTrue(reason.contains("9999"), reason)
    }

    /**
     * Saying yes is the last thing this process will be told. Android kills it
     * within a second of the commit, so the state it moves to has to be one
     * the section can draw once and be done with -- not a spinner that a dead
     * process is expected to come back and update.
     */
    @Test
    fun `saying yes to Android's dialog moves to a state the app can close on`() {
        val next = ApkInstaller.stateAfterConfirmDialog(InstallState.AwaitingUserConfirmation, confirmed = true)

        assertEquals(InstallState.Replacing, next)
    }

    @Test
    fun `saying no puts the button back instead of leaving the update half-started`() {
        val next = ApkInstaller.stateAfterConfirmDialog(InstallState.AwaitingUserConfirmation, confirmed = false)

        assertTrue(next is InstallState.Failed)
    }

    /**
     * The session's own broadcast and the dialog's result race each other. The
     * broadcast is the one that knows what actually happened, so whatever it
     * has already said stands.
     */
    @Test
    fun `a dialog result that arrives after the session already spoke does not overwrite it`() {
        val failed = InstallState.Failed("Android blocked the install.")

        assertEquals(failed, ApkInstaller.stateAfterConfirmDialog(failed, confirmed = true))
        assertEquals(
            InstallState.Installed,
            ApkInstaller.stateAfterConfirmDialog(InstallState.Installed, confirmed = false),
        )
    }

    @Test
    fun `a stray dialog result with no install in flight changes nothing`() {
        assertEquals(InstallState.Idle, ApkInstaller.stateAfterConfirmDialog(InstallState.Idle, confirmed = true))
    }

    /**
     * The Pixel 4a 5G's report: the app closed after the upgrade and then the
     * icon would not open it again until the phone was rebooted.
     *
     * Saying yes and leaving used to be two things with 1.2 s between them, so
     * that the "Skative is closing" sentence could be read. That gap is the
     * bug: `installPackageLI` force-stops a resumed foreground activity inside
     * it, the task is force-removed "app died, no saved state", and the empty
     * task is what the launcher icon then resumes into. Whether 1.2 s was
     * enough came down to whether Play Protect happened to stop and ask that
     * rider a question first.
     *
     * So there is nothing between them: the answer that moves the state to
     * [InstallState.Replacing] is the same answer that says leave.
     */
    @Test
    fun `saying yes and leaving are the same moment, with no grace period between them`() {
        val afterYes = ApkInstaller.stateAfterConfirmDialog(InstallState.AwaitingUserConfirmation, confirmed = true)

        assertTrue(ApkInstaller.mustLeaveNow(afterYes))
    }

    /**
     * Every other state is one the app is still expected to be alive for --
     * including the one where Android is asking the question, which is where
     * the warning is now drawn precisely because the app is still there to
     * draw it.
     */
    @Test
    fun `nothing short of the rider's yes takes the app off the screen`() {
        val staying = listOf(
            InstallState.Idle,
            InstallState.NeedsInstallPermission,
            InstallState.Downloading(1, 2),
            InstallState.Verifying,
            InstallState.AwaitingUserConfirmation,
            InstallState.Installed,
            InstallState.Failed("Play Protect blocked it."),
        )

        staying.forEach { state -> assertFalse(ApkInstaller.mustLeaveNow(state), state.toString()) }
    }

    @Test
    fun `saying no leaves the app exactly where it was`() {
        val afterNo = ApkInstaller.stateAfterConfirmDialog(InstallState.AwaitingUserConfirmation, confirmed = false)

        assertFalse(ApkInstaller.mustLeaveNow(afterNo))
    }

    /**
     * What the rider is told while the close-and-wait is happening, either
     * because Android's dialog is up or because the replace has already
     * started. Two versions: one gives the rider something to wait for
     * (a notification), the other is an honest instruction for a rider who
     * has nothing coming.
     */
    @Test
    fun `with notifications on, the rider is told one is coming`() {
        val message = ApkInstaller.readyToLeaveMessage(notificationsEnabled = true)

        assertTrue(message.contains("close"), message)
        assertTrue(message.contains("notification", ignoreCase = true), message)
    }

    @Test
    fun `without notifications, the rider is told to leave it closed instead`() {
        val message = ApkInstaller.readyToLeaveMessage(notificationsEnabled = false)

        assertTrue(message.contains("close"), message)
        assertFalse(message.contains("notification", ignoreCase = true), message)
        assertTrue(message.contains("leave it closed", ignoreCase = true), message)
    }
}
