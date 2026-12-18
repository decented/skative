package dev.forgesworn.skative.rehearsal

import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import dev.forgesworn.skative.media.roll.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit opt-in on a dedicated test phone aimed at a blank surface. No microphone or gallery. */
class SustainedCameraTest {
    @Test fun silentRollWithRestarts() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("silentCamera") == "confirmed")
        val seconds = requireNotNull(args.getString("seconds")?.toIntOrNull())
        require(seconds in 30..1800)
        val fixture = RiderFixture('e')
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val power = context.getSystemService(PowerManager::class.java)
        val recorder = RollRecorder(context)
        val library = RollLibrary(context, fixture.media)
        val writer = RollWriter(context)
        val started = SystemClock.elapsedRealtime()
        val target = fixture.media.takeFile("silent-test")
        var peak = 0
        var count = 0
        ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 3).use { preview ->
            preview.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
            try {
                repeat(2) { turn ->
                    withTimeout(30_000) {
                        recorder.start(preview.surface, RollQuality.P720, 5, false,
                            if (turn == 0) Surface.ROTATION_0 else Surface.ROTATION_90)
                    }
                    val deadline = SystemClock.elapsedRealtime() + seconds * 500L
                    var next = SystemClock.elapsedRealtime() + 5000
                    do {
                        delay(1000)
                        peak = maxOf(peak, power.currentThermalStatus)
                        check(peak < PowerManager.THERMAL_STATUS_SEVERE) { "Thermal stop" }
                        check(recorder.cameraLost == null)
                        if (SystemClock.elapsedRealtime() >= next) {
                            val kept = checkNotNull(recorder.keep(5))
                            check(kept.audioFormat == null && kept.plan.durationUs >= 2_000_000)
                            writer.writeTake(kept, target)
                            check(library.decodes(target))
                            check(target.delete())
                            count++
                            Log.i("SkativeRollTest", "keeps=$count peakThermal=$peak elapsedMs=${SystemClock.elapsedRealtime() - started}")
                            next += 30_000
                        }
                    } while (SystemClock.elapsedRealtime() < deadline)
                    recorder.stop()
                }
                check(count >= 2)
            } finally {
                recorder.stop()
                target.delete()
            }
        }
    }
}
