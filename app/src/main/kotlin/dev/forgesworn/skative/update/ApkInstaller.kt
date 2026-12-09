package dev.forgesworn.skative.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import dev.forgesworn.skative.protocol.release.Release
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/** Progress and outcome of downloading + installing one [Release]. */
sealed class InstallState {
    object Idle : InstallState()

    /** The device must grant "install unknown apps" for Skative before a download starts. */
    object NeedsInstallPermission : InstallState()

    data class Downloading(val bytesRead: Long, val totalBytes: Long) : InstallState()
    object Verifying : InstallState()

    /**
     * A verified APK is sitting on disk, and nothing has been done with it
     * yet -- the rider decides when the 20-second close happens, instead of
     * it happening the moment the download finishes.
     *
     * [apk] and [release] are both held here, rather than looked up again
     * when the rider taps Install, because they are exactly what
     * [ApkInstaller.installDownloaded] needs and there is nowhere else left
     * to ask: the download that produced them may have finished minutes
     * ago, in a different composition than the one drawing this state.
     */
    data class Downloaded(val apk: File, val release: Release) : InstallState()

    /**
     * Android's confirm screen is the next thing the rider sees.
     *
     * The Intent that opens it is not held here: [ApkInstaller.takeConfirmIntent]
     * hands it over exactly once, so the screen is launched from an Activity
     * and its answer comes back as a result rather than being guessed at.
     */
    object AwaitingUserConfirmation : InstallState()

    /**
     * The rider said yes, and Android is replacing the package.
     *
     * The last thing this process draws, on purpose: the package manager
     * force-stops it the moment the replacement starts, so anything after
     * this is drawn by a process already being killed -- which is exactly
     * what the old "Waiting for the install confirmation..." spinner was.
     *
     * The last thing drawn is not the last thing that happens, though. Play
     * Protect can still reject the session a minute later, and that answer
     * comes back to a [Failed] recorded by [UpdateInstallResultReceiver] --
     * usually in a process that did not exist when this was drawn.
     */
    object Replacing : InstallState()

    /** The session finished while this process was somehow still alive. Rare, and worth saying. */
    object Installed : InstallState()

    data class Failed(val reason: String) : InstallState()
}

/**
 * What one [PackageInstaller] session status means to a rider.
 *
 * Separate from [InstallState] so the mapping is a pure function over an int:
 * the statuses that matter most -- an abort, a Play Protect block -- only ever
 * arrive on a real phone, and a rule that can only be exercised there is a
 * rule nothing checks.
 */
sealed class InstallOutcome {
    /** Android wants the rider's answer first; the session has not finished either way. */
    object NeedsConfirmation : InstallOutcome()
    object Installed : InstallOutcome()
    data class Failed(val reason: String) : InstallOutcome()
}

/**
 * An install that ended badly, written down so it can be said out loud later.
 *
 * [appVersionCode] is the version Skative was on when it failed, not the one
 * it was trying to reach: it is what makes the record self-expiring. If the
 * update eventually lands by any route -- the rider gets past Play Protect
 * from their file manager, someone `adb install -r`s it -- this device's own
 * version code moves, and a warning about an attempt on a build that is no
 * longer running is a warning about nothing.
 */
data class InstallFailure(val reason: String, val appVersionCode: Int)

/**
 * Where the last install's outcome is kept between processes.
 *
 * An interface for [UpdateCheckStore]'s reason: the real one is DataStore,
 * and a test that needed DataStore and a Context to check "does a block
 * survive the process the install killed" would be checking DataStore.
 */
interface InstallOutcomeStore {
    suspend fun lastFailure(): InstallFailure?
    suspend fun setLastFailure(value: InstallFailure?)
}

/** [InstallOutcomeStore] backed by [UpdatePreferences] (Preferences DataStore) for real app use. */
class DataStoreInstallOutcomeStore(context: Context) : InstallOutcomeStore {
    private val preferences = UpdatePreferences(context.applicationContext)
    override suspend fun lastFailure(): InstallFailure? = preferences.lastInstallFailure.firstOrNull()
    override suspend fun setLastFailure(value: InstallFailure?) = preferences.setLastInstallFailure(value)
}

/**
 * Downloads the APK named by a verified [Release], checks it hashes to
 * [Release.sha256], and hands it to [PackageInstaller] — falling back to an
 * `ACTION_VIEW` FileProvider intent if the session approach is unavailable.
 * Ported from kintrinsic/carrier's `ApkStager` (download+verify) and
 * `SelfUpdater` (PackageInstaller session).
 *
 * Lives in the container rather than in the Settings composable: 66 MB takes a
 * minute on a phone, and the download used to be held in a `remember` inside a
 * LazyColumn item — so scrolling the Updates section off the screen cancelled
 * it and put the button back with nothing said.
 */
class ApkInstaller(
    private val context: Context,
    private val scope: CoroutineScope,
    private val client: OkHttpClient = OkHttpClient(),
    private val outcomes: InstallOutcomeStore = DataStoreInstallOutcomeStore(context),
    private val pendingInstall: PendingInstallStore = DataStorePendingInstallStore(context),
    private val currentVersionCode: Int = installedVersionCode(context),
) {
    private val _state = MutableStateFlow<InstallState>(InstallState.Idle)
    val state: StateFlow<InstallState> = _state.asStateFlow()

    /** The confirm screen Android handed us, waiting for an Activity to launch it for a result. */
    private val pendingConfirm = AtomicReference<Intent?>(null)

    private var job: Job? = null

    /**
     * Where the `ACTION_VIEW` hand-off has got to: [Handoff.STARTED] when the
     * installer screen has been asked for, [Handoff.LEFT] once this app has
     * stopped behind it. That path reports nothing back, so the app coming to
     * the front again *in this same process* is the only evidence there is: a
     * successful install replaces the package and kills the process, so a
     * process that is still here afterwards was not replaced.
     */
    private enum class Handoff { NONE, STARTED, LEFT }

    @Volatile private var handoff = Handoff.NONE

    /**
     * Counts install attempts, so the clean-up [appStarted] launches can tell
     * that a newer attempt has begun since and leave its flag and state alone
     * (review P3-3, case C).
     */
    private val attempt = java.util.concurrent.atomic.AtomicInteger()

    init {
        // The last install's answer, from the process it could not be
        // delivered to. Only over [InstallState.Idle]: this runs on a
        // coroutine, and a rider fast enough to have started a download
        // before it lands must not have it replaced by last week's block.
        scope.launch {
            val failure = outcomes.lastFailure() ?: return@launch
            if (failure.appVersionCode != currentVersionCode) {
                outcomes.setLastFailure(null)
            } else if (_state.value == InstallState.Idle) {
                _state.value = InstallState.Failed(failure.reason)
            }
        }
    }

    /** The installer screen is about to cover the app: see [Handoff]. */
    internal fun viewHandoffBegan() {
        attempt.incrementAndGet()
        handoff = Handoff.STARTED
    }

    /** Called when the last activity stops (MainActivity.onStop). */
    fun appStopped() {
        if (handoff == Handoff.STARTED) handoff = Handoff.LEFT
    }

    /**
     * Called when the app comes to the front (MainActivity.onStart). After an
     * `ACTION_VIEW` hand-off it means the rider cancelled, or the install did
     * not complete: the pending-install flag is cleared (nothing is coming to
     * be told about) and the section says so rather than spinning.
     */
    fun appStarted() {
        if (handoff != Handoff.LEFT) return
        handoff = Handoff.NONE
        val mine = attempt.get()
        scope.launch {
            // A rider quick enough to start another install before this ran
            // owns the flag and the state now.
            if (attempt.get() != mine) return@launch
            pendingInstall.setPending(null)
            if (attempt.get() == mine && _state.value == InstallState.AwaitingUserConfirmation) {
                _state.value = InstallState.Failed("The update was not completed, so Skative is still on this version.")
            }
        }
    }

    fun canInstallPackages(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Intent to send the user to the "allow installs from this app" system screen. */
    fun requestInstallPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /**
     * Starts (or re-starts) the update, on a scope that outlives the screen.
     *
     * A second tap while one is already running is ignored rather than queued:
     * two concurrent downloads of the same 66 MB would be two chances to fill
     * the phone and one guaranteed wasted minute of the rider's data.
     */
    fun start(release: Release) {
        if (job?.isActive == true) return
        job = scope.launch { downloadAndInstall(release) }
    }

    /**
     * Downloads [release]'s first URL and verifies its sha256, then stops at
     * [InstallState.Downloaded] -- installing is a separate step now, started
     * by the rider's own tap on [installDownloaded]. Safe to call repeatedly;
     * each call starts fresh from [InstallState.Idle]-equivalent work.
     */
    suspend fun downloadAndInstall(release: Release) {
        // The rider is trying again, so last time's answer stops being the
        // answer -- before anything that could fail, or a retry that fell over
        // at the first step would leave the previous reason on the screen
        // looking like this one's.
        outcomes.setLastFailure(null)
        if (!canInstallPackages()) {
            _state.value = InstallState.NeedsInstallPermission
            return
        }
        try {
            // Before a byte is fetched: a release signed by the right key that
            // names the wrong signing certificate is a release this device
            // cannot install anyway, and saying so first saves a download the
            // rider would be charged for.
            certMismatch(release.cert, installedCertSha256())?.let { throw IOException(it) }
            val apk = withContext(Dispatchers.IO) { reuseOrDownload(release) }
            // The hash proves these are the bytes announced, not that the
            // announcement named the right build inside them.
            versionMismatch(release.versionCode, apkVersionCode(apk))?.let {
                apk.delete()
                throw IOException(it)
            }
            _state.value = InstallState.Downloaded(apk, release)
        } catch (e: Exception) {
            _state.value = InstallState.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * The rider's own tap on Install, once [InstallState.Downloaded] is on
     * screen -- the step the download used to run into automatically.
     *
     * Ignored unless the state is actually [InstallState.Downloaded]: a stray
     * call from a stale composition, or a second tap while the first is still
     * running, must not start a second install of the same file. The [job]
     * check is what catches the second tap -- the state itself does not
     * change again until the session's own broadcast or the confirm dialog's
     * result says something, which can be well after this returns.
     */
    fun installDownloaded() {
        val downloaded = _state.value as? InstallState.Downloaded ?: return
        if (job?.isActive == true) return
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { install(downloaded.apk, downloaded.release) }
            } catch (e: Exception) {
                _state.value = InstallState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * Last time's download, if it is still on disk and still hashes to
     * [Release.sha256], or a fresh one otherwise.
     *
     * A rider who leaves Settings between downloading and installing -- and
     * Settings is not somewhere anyone stays -- must not be charged the same
     * 66 MB twice for tapping the same button twice. [download] already
     * clears the cache directory of anything that is not this release's own
     * file, so what is found here was never a stale release's leftovers.
     */
    private fun reuseOrDownload(release: Release): File {
        val dir = File(context.cacheDir, "updates")
        val cached = File(dir, "${release.sha256}.apk")
        if (cached.exists()) {
            _state.value = InstallState.Verifying
            if (sha256(cached).equals(release.sha256, ignoreCase = true)) return cached
            // Not the file its name claims to be -- a write that was cut off
            // mid-way, say. Fall through to a fresh download rather than
            // fail: the whole point of the cache is to save a rider a wait,
            // not to strand them on a corrupt file forever.
            cached.delete()
        }
        val apk = download(release)
        _state.value = InstallState.Verifying
        return apk
    }

    private fun apkVersionCode(apk: File): Long? = runCatching {
        context.packageManager.getPackageArchiveInfo(apk.path, 0)?.longVersionCode
    }.getOrNull()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The confirm screen, handed over once.
     *
     * Once, because the caller launches it as an Activity result and a second
     * launch would put a second copy of Android's dialog on the stack.
     */
    fun takeConfirmIntent(): Intent? = pendingConfirm.getAndSet(null)

    /**
     * What the rider said to Android's confirm screen.
     *
     * A yes is the last thing this process is told: the commit that follows
     * force-stops it. A no is the case the old code could not see at all --
     * it had already unregistered its receiver -- and left the section sitting
     * on a spinner until the rider walked away from Settings.
     */
    fun onConfirmDialogResult(confirmed: Boolean) {
        _state.value = stateAfterConfirmDialog(_state.value, confirmed)
    }

    /**
     * One status broadcast from the [PackageInstaller] session, delivered by
     * [UpdateInstallResultReceiver].
     *
     * Not private, and not guarded by what the state currently is: the whole
     * point is that this arrives *after* [InstallState.Replacing] -- after the
     * rider said yes, after Skative closed its own task, and often after the
     * process that started the install was reaped and a new one was launched
     * to hear this. Play Protect takes about a minute to reject a build it
     * has never seen, which is a minute of Skative not existing.
     *
     * Returns the write that records the outcome, so the receiver can hold
     * the process open until it has actually hit the disk.
     */
    fun onSessionStatus(status: Int, message: String?, confirmIntent: Intent?): Job = when (
        val outcome = outcomeFor(status, message)
    ) {
        InstallOutcome.NeedsConfirmation ->
            if (confirmIntent == null) {
                recordFailure("Android did not send its confirmation screen.")
            } else {
                pendingConfirm.set(confirmIntent)
                _state.value = InstallState.AwaitingUserConfirmation
                noRecord()
            }
        InstallOutcome.Installed -> {
            _state.value = InstallState.Installed
            // Whatever went wrong last time is over, and a rider on the new
            // build must not open Settings to a warning about the old one.
            scope.launch { outcomes.setLastFailure(null) }
        }
        is InstallOutcome.Failed -> recordFailure(outcome.reason)
    }

    private fun recordFailure(reason: String): Job {
        _state.value = InstallState.Failed(reason)
        return scope.launch { outcomes.setLastFailure(InstallFailure(reason, currentVersionCode)) }
    }

    /** Nothing about this status needs writing down; the receiver may finish at once. */
    private fun noRecord(): Job = Job().apply { complete() }

    /**
     * The sha256 of the certificate the running app is signed with, in hex.
     *
     * Null when the platform will not say -- an unusual install, a stripped
     * package manager -- and null is treated as "cannot check" rather than as
     * "does not match": refusing every update because the check is unavailable
     * would strand the rider on an old build, and the release event's own
     * signature and the APK's sha256 are still verified.
     */
    private fun installedCertSha256(): String? = runCatching {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES,
        )
        val signatures = info.signingInfo?.let { signing ->
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        }
        signatures?.firstOrNull()?.toByteArray()?.let { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()

    private fun download(release: Release): File {
        val url = release.urls.first()
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val dest = File(dir, "${release.sha256}.apk")
        val tmp = File(dir, "${release.sha256}.apk.part")
        // Last update's 66 MB is still sitting here, and nothing will ever ask
        // for it again: the process that downloaded it was killed by the
        // install it started, so there is no "afterwards" in which it could
        // have tidied up. The next download is that afterwards.
        dir.listFiles()?.forEach { file ->
            if (file.name != dest.name && file.name != tmp.name) file.delete()
        }
        _state.value = InstallState.Downloading(0, release.size)
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} fetching $url")
            val body = response.body ?: throw IOException("empty response body from $url")
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            try {
                body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            read += n
                            if (overSize(read, release.size)) {
                                throw IOException("$url sent more than the ${release.size} bytes it announced")
                            }
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            _state.value = InstallState.Downloading(read, release.size)
                        }
                    }
                }
            } catch (e: IOException) {
                tmp.delete()
                throw e
            }
            val gotSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (!gotSha256.equals(release.sha256, ignoreCase = true)) {
                tmp.delete()
                throw IOException("downloaded bytes did not match the announced sha256")
            }
            dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.delete()
                throw IOException("could not stage the downloaded APK")
            }
            return dest
        }
    }

    private suspend fun install(apk: File, release: Release) {
        try {
            installViaPackageInstaller(apk, release)
        } catch (_: Exception) {
            installViaIntent(apk, release)
        }
    }

    /**
     * Writes the APK into a session and commits it.
     *
     * Returns as soon as the commit is scheduled rather than waiting for the
     * session to speak: everything the session has to say now arrives at
     * [UpdateInstallResultReceiver], which is declared in the manifest and so
     * can be delivered to a process that does not exist yet. A dynamically
     * registered receiver could not -- and the app deliberately closes itself
     * the moment the rider says yes, which is exactly the window in which
     * Play Protect makes up its mind.
     */
    private suspend fun installViaPackageInstaller(apk: File, release: Release) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            // The rider is standing there having just tapped the button; this
            // is not a background top-up, and the reason is what Android shows
            // in its own "recently updated by" accounting.
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            // The rider is waiting with the app closed the whole time this
            // runs -- Skative cannot be opened again until the install ends
            // -- so this is exactly the case INSTALL_SCENARIO_FAST exists
            // for: skip whatever background optimisation (dexopt and the
            // like) the platform would otherwise spend time on before
            // handing control back, and let it happen later instead, once
            // there is nobody standing over the phone waiting for it.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setInstallScenario(PackageManager.INSTALL_SCENARIO_FAST)
            }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        try {
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
        } catch (e: Exception) {
            // Closing alone leaves the half-written session, and its staged
            // bytes, behind until the platform expires it.
            runCatching { session.abandon() }
            session.close()
            throw e
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            sessionId,
            // Explicit, at the receiver rather than at an action: an implicit
            // broadcast has reached no manifest receiver since Android 8, and
            // a manifest receiver is the only kind Android will start a
            // process for. The action is carried anyway so a session can be
            // told from another in a log.
            Intent(context, UpdateInstallResultReceiver::class.java).setAction("$ACTION_PREFIX$sessionId"),
            // Mutable because PackageInstaller fills in the status extras --
            // including the confirm screen -- on its way through.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        // Written before the commit, not after: the commit is what starts the
        // process being replaced out from under itself, and a write scheduled
        // for "after" a call that can end this process never runs. Suspending
        // here rather than firing a fresh coroutine is what makes "before" a
        // promise instead of a hope -- this call does not return, and the
        // commit does not happen, until the write is on disk.
        attempt.incrementAndGet()
        pendingInstall.setPending(PendingInstall(currentVersionCode, release.version))
        session.commit(pendingIntent.intentSender)
        // The commit is already scheduled; the handle is not the session.
        session.close()
    }

    /**
     * Fallback if a PackageInstaller session cannot be created/committed on
     * this device.
     *
     * Started from here rather than handed to [takeConfirmIntent]: an
     * `ACTION_VIEW` on an APK reports nothing back about what the rider
     * chose, and a "you cancelled it" read off a meaningless result code
     * would be a worse lie than saying nothing.
     *
     * Because nothing reports back, there is no failure broadcast on this path
     * the way there is for [installViaPackageInstaller]: the flag is cleared
     * instead when the app is next in front in this same process after having
     * been covered by the installer ([appStopped], [appStarted]) -- a
     * successful install would have replaced the process. (Cancelled ACTION_VIEW
     * installs used to leave the flag set until the next install.)
     */
    private suspend fun installViaIntent(apk: File, release: Release) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // Same reasoning as the PackageInstaller path: written before the
        // call that hands off to Android, because there is no "after" this
        // process is guaranteed to see.
        // Counted before the flag is written, so a clean-up from the last
        // attempt that is still to run sees it has been superseded first.
        attempt.incrementAndGet()
        pendingInstall.setPending(PendingInstall(currentVersionCode, release.version))
        _state.value = InstallState.AwaitingUserConfirmation
        viewHandoffBegan()
        context.startActivity(intent)
    }

    companion object {
        private const val ACTION_PREFIX = "dev.forgesworn.skative.UPDATE_INSTALL_RESULT."

        /** A mebibyte over the announced size: room for a rounding, not for a flood. */
        const val SIZE_SLACK_BYTES: Long = 1024L * 1024

        /**
         * Whether a download has stopped answering the question and started
         * filling the phone's storage.
         *
         * The release event says how big the APK is, and the sha256 check that
         * would eventually catch a wrong one only runs once the whole body is
         * on disk -- so without this, "verify what you downloaded" is a
         * promise kept after the disk is full. [SIZE_SLACK_BYTES] is room for
         * a rounding, not for a flood. A release that announces no size at all
         * has said nothing to check against, and is left to the hash.
         */
        fun overSize(read: Long, announced: Long): Boolean =
            announced > 0 && read > announced + SIZE_SLACK_BYTES

        /**
         * What a [PackageInstaller] session status means, in words a rider can
         * act on.
         *
         * "installer status 2" was the whole of what the old code could say,
         * and status 2 is the one that happens to every Skative release: Play
         * Protect has never seen this developer, blocks the install, and hides
         * the way past it behind "More details". A rider told the number gives
         * up; a rider told about Play Protect taps twice more and is updated.
         */
        fun outcomeFor(status: Int, message: String?): InstallOutcome = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> InstallOutcome.NeedsConfirmation
            PackageInstaller.STATUS_SUCCESS -> InstallOutcome.Installed
            PackageInstaller.STATUS_FAILURE_ABORTED ->
                InstallOutcome.Failed("The update was cancelled, so Skative is still on this version.")
            PackageInstaller.STATUS_FAILURE_BLOCKED ->
                InstallOutcome.Failed(
                    "Play Protect blocked it. Choose \"More details\" then \"Install anyway\" when it asks, " +
                        "then retry.",
                )
            PackageInstaller.STATUS_FAILURE_STORAGE ->
                InstallOutcome.Failed("There is not enough free space on this phone to install the update.")
            PackageInstaller.STATUS_FAILURE_CONFLICT ->
                InstallOutcome.Failed(
                    "Android would not replace the Skative already on this phone" +
                        (message?.let { ": $it" } ?: "."),
                )
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                InstallOutcome.Failed("That build does not run on this phone.")
            PackageInstaller.STATUS_FAILURE_INVALID ->
                InstallOutcome.Failed("Android rejected the downloaded APK as invalid.")
            PackageInstaller.STATUS_FAILURE ->
                InstallOutcome.Failed("Android could not install the update${message?.let { ": $it" } ?: "."}")
            else ->
                InstallOutcome.Failed("Android could not install the update (status $status)${message?.let { ": $it" } ?: "."}")
        }

        /**
         * What the rider's answer to Android's confirm screen does to the
         * state the section is drawing.
         *
         * Only from [InstallState.AwaitingUserConfirmation]: the session's own
         * broadcast and the dialog's result race each other, the broadcast is
         * the one that knows what actually happened, and a result arriving
         * second must not paint over it.
         */
        /**
         * Whether Skative has to take its own task out of recents now, in this
         * frame, with nothing waited on first.
         *
         * The rider has said yes and Android has started replacing the
         * package. From here the package manager force-stops this process --
         * `installPackageLI`, at adj 0, straight out of the foreground -- and
         * a resumed activity killed that way is force-removed "app died, no
         * saved state", leaving an empty task behind. A launcher icon then
         * resumes into that empty task and nothing happens, which is a Skative
         * that will not open again until the phone is rebooted and the task
         * list is rebuilt. That is the bug the Pixel 4a 5G reported.
         *
         * There is no grace period here, and there must not be one. The
         * previous version of this waited 1.2 s so the "Skative is closing"
         * sentence could be read, and that turned an ordering the app controls
         * into a race it can lose: whether 1.2 s is enough depends on whether
         * Play Protect stops to ask this particular rider a question, which is
         * not something the app gets a say in. The sentence is now said while
         * Android's dialog is still up, which is both earlier and longer.
         *
         * Pure, so the rule survives being read: what has to be true for
         * Skative to leave is one value of one state, not a timer somewhere in
         * a composable.
         */
        fun mustLeaveNow(state: InstallState): Boolean = state == InstallState.Replacing

        fun stateAfterConfirmDialog(current: InstallState, confirmed: Boolean): InstallState =
            if (current != InstallState.AwaitingUserConfirmation) {
                current
            } else if (confirmed) {
                InstallState.Replacing
            } else {
                InstallState.Failed("The update was cancelled, so Skative is still on this version.")
            }

        /**
         * What the rider is told from the moment Android's confirm dialog is
         * up through [InstallState.Replacing] -- one sentence for both,
         * because both states end the same way: the app closes and there is
         * nothing left for the rider to do but wait roughly 20 seconds.
         *
         * Two endings rather than one. A rider with notifications on has
         * something coming that tells them when it is safe to look again, so
         * they are free to do something else in the meantime. A rider
         * without them has no such signal, and the honest instruction is the
         * one the old single-state text already gave: leave it alone until
         * the clock has run out, then try the icon again.
         */
        fun readyToLeaveMessage(notificationsEnabled: Boolean): String {
            val base = "Skative will close now and be back in about 20 seconds."
            return base + if (notificationsEnabled) {
                " You'll get a notification when it's ready."
            } else {
                " Leave it closed until then, then open it again."
            }
        }

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        /**
         * Why this release must not be installed, or null if it may be.
         *
         * Android refuses to update a package with an APK signed by a
         * different key, so a mismatch here is a download and a system dialog
         * that were always going to end in "App not installed" -- and, worse,
         * a rider who is told that and does not know why. The release event
         * carries the publisher's `cert` precisely so the answer can be given
         * before any of that happens.
         *
         * Two absences are not failures. A release event without a `cert` is
         * one from before the tag existed, and a device that will not report
         * its own signing certificate has not said anything about the release
         * at all. Both fall through to the checks that always run: the event's
         * own signature, and the APK's sha256.
         *
         * Pure, so the comparison is testable without a package manager.
         */
        fun certMismatch(releaseCert: String?, installedCert: String?): String? {
            val announced = releaseCert?.takeIf { HEX64.matches(it) } ?: return null
            val installed = installedCert?.takeIf { HEX64.matches(it) } ?: return null
            if (announced.equals(installed, ignoreCase = true)) return null
            return "That update is signed by a different key than the app on this phone, so it will not install. " +
                "Get it from where you installed Skative from."
        }

        /**
         * Why a downloaded APK is not the build its release announced, or null
         * if it is (or the platform could not read the file, which the install
         * itself will then refuse). Pure, like [certMismatch].
         */
        fun versionMismatch(announcedVersionCode: Int, apkVersionCode: Long?): String? {
            if (apkVersionCode == null || apkVersionCode == announcedVersionCode.toLong()) return null
            return "The downloaded update is not the version it was announced as, so it was not installed."
        }
    }
}

/**
 * The version code of the Skative running right now, or 0 if the platform
 * will not say.
 *
 * Shared by [UpdateChecker] (what "behind" is measured against) and by
 * [InstallFailure] (which build a remembered failure was about), because two
 * readings of the same number would be two chances to disagree about whether
 * an update has landed.
 */
internal fun installedVersionCode(context: Context): Int = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    PackageInfoCompat.getLongVersionCode(info).toInt()
} catch (_: Exception) {
    0
}
