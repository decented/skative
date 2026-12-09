package dev.forgesworn.skative.update

import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the app knows about an install it did not live to see the end of.
 *
 * The rider taps yes, Skative says Android is replacing it and closes itself
 * -- and a minute later Play Protect rejects the session:
 *
 *     Finsky VerifyApps: Returning package verification result id=74,
 *                        result=REJECT
 *     PackageInstallerSession: Failed to verify session
 *
 * By then there is no Activity, often no process, and the old code had
 * nothing but a `MutableStateFlow` in a process-scoped object to remember it
 * with. So the rejection landed nowhere: the rider reopened Settings and was
 * shown the same "Download and install" button, with no word that the last
 * attempt had been blocked or how to get past it. The outcome has to outlive
 * the process the install kills, or it is not an outcome at all.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, for [dev.forgesworn.skative.data.db.RoomTest]'s reason:
// `SkativeApplication.onCreate` builds the whole container, which mints an
// identity in the Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class InstallOutcomeMemoryTest {

    private class FakeOutcomeStore(var failure: InstallFailure? = null) : InstallOutcomeStore {
        override suspend fun lastFailure(): InstallFailure? = failure
        override suspend fun setLastFailure(value: InstallFailure?) {
            failure = value
        }
    }

    @Test
    fun `a Play Protect block after the app said its goodbyes still becomes a failure`() = runTest {
        val store = FakeOutcomeStore()
        val installer = installer(store)
        advanceUntilIdle()

        installer.onSessionStatus(PackageInstaller.STATUS_PENDING_USER_ACTION, null, Intent())
        installer.onConfirmDialogResult(confirmed = true)
        assertEquals(InstallState.Replacing, installer.state.value, "the rider said yes")

        installer.onSessionStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, null, null)
        advanceUntilIdle()

        val state = installer.state.value
        assertTrue(state is InstallState.Failed, "a block is a failure, not the end of the road: $state")
        assertTrue(state.reason.contains("Play Protect"), state.reason)
        assertTrue(state.reason.contains("anyway", ignoreCase = true), state.reason)
    }

    @Test
    fun `the block outlives the process the install killed`() = runTest {
        val store = FakeOutcomeStore()
        val first = installer(store)
        advanceUntilIdle()
        first.onSessionStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, null, null)
        advanceUntilIdle()

        // The process is gone; the next launch builds everything again.
        val second = installer(store)
        advanceUntilIdle()

        val state = second.state.value
        assertTrue(state is InstallState.Failed, "the next launch should still know: $state")
        assertTrue(state.reason.contains("Play Protect"), state.reason)
    }

    @Test
    fun `an install that lands clears the block`() = runTest {
        val store = FakeOutcomeStore(InstallFailure(reason = "Play Protect blocked it.", appVersionCode = VERSION))
        val installer = installer(store)
        advanceUntilIdle()
        assertTrue(installer.state.value is InstallState.Failed, "the stored block is where we start")

        installer.onSessionStatus(PackageInstaller.STATUS_SUCCESS, null, null)
        advanceUntilIdle()

        assertEquals(InstallState.Installed, installer.state.value)
        assertNull(store.failure, "nothing is left to warn the rider about")
        assertEquals(InstallState.Idle, installer(store).also { advanceUntilIdle() }.state.value)
    }

    /**
     * The rider gets past Play Protect on their own -- sideloading the APK
     * from the file manager, say -- and the version code moves under a stored
     * failure that is now about a build this phone no longer runs.
     */
    @Test
    fun `a block recorded against a build that has since been replaced is forgotten`() = runTest {
        val store = FakeOutcomeStore(InstallFailure(reason = "Play Protect blocked it.", appVersionCode = VERSION - 1))

        val installer = installer(store)
        advanceUntilIdle()

        assertEquals(InstallState.Idle, installer.state.value)
        assertNull(store.failure, "and it is not kept around to be shown again")
    }

    @Test
    fun `retrying puts the block down before it starts`() = runTest {
        val store = FakeOutcomeStore(InstallFailure(reason = "Play Protect blocked it.", appVersionCode = VERSION))
        val installer = installer(store)
        advanceUntilIdle()

        installer.downloadAndInstall(BLOCKED_RELEASE)
        advanceUntilIdle()

        assertNull(store.failure, "the rider is trying again; last time's answer is not this time's")
    }

    private fun kotlinx.coroutines.test.TestScope.installer(store: InstallOutcomeStore) = ApkInstaller(
        context = RuntimeEnvironment.getApplication(),
        scope = this,
        outcomes = store,
        currentVersionCode = VERSION,
    )

    private companion object {
        const val VERSION = 42

        /**
         * Never downloaded: Robolectric's package manager says no to
         * "install unknown apps", so [ApkInstaller.downloadAndInstall] stops
         * at [InstallState.NeedsInstallPermission] -- after it has cleared
         * the stored failure, which is the part under test.
         */
        val BLOCKED_RELEASE = dev.forgesworn.skative.protocol.release.Release(
            version = "0.2.2",
            versionCode = VERSION + 1,
            sha256 = "0".repeat(64),
            size = 1,
            cert = "a".repeat(64),
            urls = listOf("https://example.invalid/skative.apk"),
            notes = "",
            createdAt = 0,
        )
    }
}
