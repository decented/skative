package dev.forgesworn.skative

import android.app.Application
import android.os.Build
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.diagnostics.CrashRecord
import java.io.File
import java.time.Instant

class SkativeApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        installCrashRecorder()
        // Relay sockets, the feed subscriptions and the outbox all outlive any
        // one screen, so they start with the process rather than with a
        // composable.
        registerActivityLifecycleCallbacks(SkativeContainer.foreground)
        SkativeContainer.start(this)
    }

    /**
     * Writes one file the owner can read after a crash. Dogfooding now
     * happens on a phone that isn't on adb, so without this a crash leaves
     * no trace anyone can reach. Delegates to whatever handler Android (or
     * another library) already installed, so the process still dies the
     * normal way -- this only adds a file, it never swallows the crash.
     */
    private fun installCrashRecorder() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeLastCrash(thread, throwable)
            } catch (_: Throwable) {
                // The recorder itself must never be the reason the crash
                // handler crashes -- worst case here is simply no file.
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun writeLastCrash(thread: Thread, throwable: Throwable) {
        val dir = File(filesDir, "crash").also { it.mkdirs() }
        val device = CrashRecord.DeviceInfo(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toLong(),
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
        )
        val text = CrashRecord.format(Instant.now(), device, thread.name, throwable)
        File(dir, "last-crash.txt").writeText(text)
    }
}
