package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which clock "now" is on.
 *
 * The first roll kept on a Pixel 8 came out 0.5 s long with its audio track
 * twelve thousand seconds after its video: the camera stamps its frames on
 * `nanoTime` while `SENSOR_INFO_TIMESTAMP_SOURCE` said `REALTIME`, and the two
 * are the phone's sleep time apart. So "now" is no longer asked of any system
 * clock -- it is read off the stream itself, which cannot disagree with the
 * samples it is being compared against.
 */
class RollClockTest {

    private fun video(ptsUs: Long) = RollSample(RollTrack.VIDEO, ptsUs, RollSample.FLAG_KEYFRAME, ByteArray(1))

    private fun audio(ptsUs: Long) = RollSample(RollTrack.AUDIO, ptsUs, 0, ByteArray(1))

    @Test
    fun `now is the newest frame the encoder has produced`() {
        val samples = listOf(video(1_000), video(34_000), video(67_000))

        assertEquals(67_000L, RollClock.nowUsOf(samples, fallbackUs = 999_999_999L))
    }

    @Test
    fun `audio on some other timebase cannot drag now with it`() {
        val samples = listOf(video(1_000), audio(9_000_000_000L), video(34_000))

        assertEquals(34_000L, RollClock.nowUsOf(samples, fallbackUs = 0L))
    }

    @Test
    fun `with no frames yet, now is whatever the caller last knew`() {
        assertEquals(42L, RollClock.nowUsOf(emptyList(), fallbackUs = 42L))
        assertEquals(42L, RollClock.nowUsOf(listOf(audio(7)), fallbackUs = 42L))
    }
}
