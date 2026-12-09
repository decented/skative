package dev.forgesworn.skative.update

import dev.forgesworn.skative.protocol.release.Release
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Downloading and installing used to be one call
 * ([ApkInstaller.downloadAndInstall] ran straight into [ApkInstaller.install]);
 * now they are two, split at [InstallState.Downloaded], because installing is
 * the step that costs the rider a ~20 s close and should happen when they are
 * ready for it, not the instant the last byte lands.
 *
 * These are the two decisions that split gave rise to: what a tap on Install
 * does depending on what state it finds, and that a rider who left Settings
 * between downloading and installing is not charged for the same bytes
 * twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class InstallDownloadedTest {

    private class FakeOutcomeStore : InstallOutcomeStore {
        var failure: InstallFailure? = null
        override suspend fun lastFailure(): InstallFailure? = failure
        override suspend fun setLastFailure(value: InstallFailure?) {
            failure = value
        }
    }

    /**
     * [wroteOnce] exists because [ApkInstaller.install] genuinely hops to the
     * real `Dispatchers.IO` (not a test-controlled one), from inside a
     * detached `scope.launch` ([ApkInstaller.installDownloaded] does not
     * suspend the caller). [advanceUntilIdle] only drains work still queued
     * on the *test* scheduler, so it returns the instant that work leaves
     * for a real dispatcher -- it does not, and cannot, wait for a different
     * thread to get around to it. Awaiting a real suspension point
     * ([CompletableDeferred.await]) is what actually waits.
     */
    private class FakePendingInstallStore : PendingInstallStore {
        var pending: PendingInstall? = null
        private val wroteOnce = CompletableDeferred<Unit>()
        override suspend fun takePending(): PendingInstall? = pending.also { pending = null }
        override suspend fun setPending(value: PendingInstall?) {
            pending = value
            wroteOnce.complete(Unit)
        }
        // `withTimeout` on the TestScope's own (virtual-time) dispatcher
        // times out instantly rather than waiting: there is nothing else
        // queued on the *test* scheduler once this suspends, so runTest
        // auto-advances virtual time straight to the deadline. Stepping onto
        // a real, single-threaded dispatcher first is what makes this an
        // actual, real-time wait for the IO-dispatcher write.
        suspend fun awaitWrite() = withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { wroteOnce.await() }
        }
    }

    @Test
    fun `a tap on Install before anything has downloaded does nothing`() = runTest {
        val installer = installer()
        advanceUntilIdle()

        installer.installDownloaded()
        advanceUntilIdle()

        assertEquals(InstallState.Idle, installer.state.value)
    }

    /**
     * A rider who leaves the app between download and install must not be
     * charged the same 66 MB a second time for tapping the same button
     * twice. Proven here by never giving the release a URL that resolves --
     * if [ApkInstaller] fell through to a real download instead of finding
     * the cached file, this test would fail (or hang) rather than pass.
     */
    @Test
    fun `a release already verified and sitting in the cache is found without a network call`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.packageManager).setCanRequestPackageInstalls(true)

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val bytes = "skative apk bytes".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        File(dir, "$sha256.apk").writeBytes(bytes)

        val release = Release(
            version = "0.3.0",
            versionCode = 999,
            sha256 = sha256,
            size = bytes.size.toLong(),
            cert = "",
            urls = listOf("https://example.invalid/must-not-be-fetched.apk"),
            notes = "",
            createdAt = 0,
        )

        val installer = installer(context = context)
        advanceUntilIdle()

        installer.downloadAndInstall(release)

        val state = installer.state.value
        assertTrue(state is InstallState.Downloaded, "a cache hit should reach Downloaded: $state")
        assertEquals(release, state.release)
        assertEquals(File(dir, "$sha256.apk"), state.apk)
    }

    /**
     * The rider's own tap is what turns [InstallState.Downloaded] into an
     * install attempt -- proven by the pending-install flag being written,
     * which only happens right before one of [ApkInstaller]'s two install
     * paths hands off to Android. The state itself does not necessarily move
     * on the same tick: [installer.installViaPackageInstaller]'s success
     * path waits on the session's own broadcast, which nothing simulates in
     * a plain unit test the way [UpdateInstallResultReceiver] does on a
     * device.
     */
    @Test
    fun `tapping Install from Downloaded writes the pending-install flag`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context.packageManager).setCanRequestPackageInstalls(true)

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val bytes = "skative apk bytes".toByteArray()
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        File(dir, "$sha256.apk").writeBytes(bytes)

        val release = Release(
            version = "0.3.0",
            versionCode = 999,
            sha256 = sha256,
            size = bytes.size.toLong(),
            cert = "",
            urls = listOf("https://example.invalid/must-not-be-fetched.apk"),
            notes = "",
            createdAt = 0,
        )

        val pendingInstall = FakePendingInstallStore()
        val installer = installer(context = context, pendingInstall = pendingInstall)
        advanceUntilIdle()
        installer.downloadAndInstall(release)
        assertTrue(installer.state.value is InstallState.Downloaded)
        assertEquals(null, pendingInstall.pending, "nothing has been attempted yet")

        installer.installDownloaded()
        // Starts the launched job running up to its own `withContext(Dispatchers.IO)`
        // -- a `StandardTestDispatcher` job does not run on its own just
        // because this coroutine is about to suspend on something else.
        advanceUntilIdle()
        // ...and this is what actually waits for that real dispatcher hop to
        // finish, in real wall-clock time: advanceUntilIdle only drains the
        // *test* scheduler, and the write happens on a real IO thread.
        pendingInstall.awaitWrite()

        assertEquals(
            PendingInstall(appVersionCode = 42, targetVersionName = release.version),
            pendingInstall.pending,
        )
    }

    // ---- the ACTION_VIEW fallback has no result to hear ----------------------

    @Test
    fun `coming back to the app after the view hand-off clears the pending flag`() = runTest {
        val pendingInstall = FakePendingInstallStore()
        pendingInstall.pending = PendingInstall(appVersionCode = 42, targetVersionName = "9.9.9")
        val installer = installer(pendingInstall = pendingInstall)
        advanceUntilIdle()

        installer.viewHandoffBegan() // the installer screen is about to take over
        installer.appStopped()
        installer.appStarted() // the rider cancelled, or it did not complete: we are still this process
        advanceUntilIdle()

        assertEquals(null, pendingInstall.pending, "no install is waiting to be told about")
    }

    @Test
    fun `starting up is not coming back, and nothing is cleared without a hand-off`() = runTest {
        val pendingInstall = FakePendingInstallStore()
        val flag = PendingInstall(appVersionCode = 42, targetVersionName = "9.9.9")
        pendingInstall.pending = flag
        val installer = installer(pendingInstall = pendingInstall)
        advanceUntilIdle()

        // No hand-off at all (the PackageInstaller path): resuming says nothing about the flag.
        installer.appStopped()
        installer.appStarted()
        // A hand-off the app has not left yet (the activity starting up under the launch).
        installer.viewHandoffBegan()
        installer.appStarted()
        advanceUntilIdle()

        assertEquals(flag, pendingInstall.pending)
    }

    @Test
    fun `coming back clears only its own attempt, not a newer one started before the clean-up ran`() = runTest {
        val pendingInstall = FakePendingInstallStore()
        val installer = installer(pendingInstall = pendingInstall)
        advanceUntilIdle()

        installer.viewHandoffBegan()
        installer.appStopped()
        installer.appStarted() // schedules the clean-up on the scope; it has not run yet
        // The rider taps Install again before it does.
        val newer = PendingInstall(appVersionCode = 42, targetVersionName = "9.9.9")
        pendingInstall.pending = newer
        installer.viewHandoffBegan()
        advanceUntilIdle()

        assertEquals(newer, pendingInstall.pending, "the newer attempt's flag survives")
    }

    private fun TestScope.installer(
        context: android.content.Context = RuntimeEnvironment.getApplication(),
        pendingInstall: PendingInstallStore = FakePendingInstallStore(),
    ) = ApkInstaller(
        context = context,
        scope = this,
        outcomes = FakeOutcomeStore(),
        pendingInstall = pendingInstall,
        currentVersionCode = 42,
    )
}
