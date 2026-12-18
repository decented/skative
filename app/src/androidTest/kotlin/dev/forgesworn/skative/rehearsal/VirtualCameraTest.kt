package dev.forgesworn.skative.rehearsal

import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import dev.forgesworn.skative.media.roll.RollLibrary
import dev.forgesworn.skative.media.roll.RollQuality
import dev.forgesworn.skative.media.roll.RollRecorder
import dev.forgesworn.skative.media.roll.RollWriter
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in only on an AVD started with -camera-back emulated. No microphone or gallery. */
class VirtualCameraTest {
    @Test fun resumeSilentRoll() = runBlocking<Unit> {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assumeTrue(InstrumentationRegistry.getArguments().getString("virtualCamera") == "emulated")
        val fixture = RiderFixture('e')
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val recorder = RollRecorder(context)
        val library = RollLibrary(context, fixture.media)
        ImageReader.newInstance(1280, 720, ImageFormat.PRIVATE, 3).use { reader ->
            reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
            for (turn in listOf(Surface.ROTATION_0, Surface.ROTATION_90)) {
                try {
                    withTimeout(30_000) {
                        recorder.start(reader.surface, RollQuality.P720, 5, false, turn)
                        var kept: RollRecorder.Kept?
                        do {
                            delay(400)
                            kept = recorder.keep(5)
                        } while (kept == null || kept.plan.durationUs < 1_000_000)
                        check(kept.audioFormat == null)
                        val target = fixture.media.takeFile("virtual-$turn")
                        RollWriter(context).writeTake(kept, target)
                        check(library.decodes(target))
                    }
                } finally { recorder.stop() }
            }
        }
    }
}
