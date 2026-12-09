package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What "Keep the last 20 seconds" actually means once the samples in the ring
 * are the only thing there is (decisions-v0.2 §16): the roll starts at the
 * last keyframe at or before the window, and the tap is the end of it.
 */
class KeepPlanTest {

    private fun video(ptsUs: Long, keyframe: Boolean) =
        RollSample(RollTrack.VIDEO, ptsUs, if (keyframe) RollSample.FLAG_KEYFRAME else 0, ByteArray(8))

    private fun audio(ptsUs: Long) = RollSample(RollTrack.AUDIO, ptsUs, 0, ByteArray(4))

    /** 30 fps video with a keyframe every half second, from [fromUs] to [toUs]. */
    private fun roll(fromUs: Long, toUs: Long): List<RollSample> =
        generateSequence(fromUs) { it + 33_333L }
            .takeWhile { it <= toUs }
            .map { video(it, keyframe = (it - fromUs) % 500_000L < 33_333L) }
            .toList()

    @Test
    fun `starts at the last keyframe at or before the window opens`() {
        val samples = roll(0, 30_000_000)

        val selection = KeepPlan.select(samples, windowUs = 15_000_000, nowUs = 30_000_000)

        // now - window is 15 s; the keyframe at or before it is 14.999.850 us
        // (the 450th frame), so the roll opens no later than the rider asked.
        val firstOriginal = samples.first { it.keyframe && it.ptsUs <= 15_000_000 && it.ptsUs + 500_000 > 15_000_000 }
        assertEquals(0L, selection.samples.first().ptsUs)
        assertTrue(selection.samples.first().keyframe)
        assertEquals(30_000_000L - firstOriginal.ptsUs, selection.durationUs)
        assertTrue(firstOriginal.ptsUs <= 15_000_000)
        assertTrue(firstOriginal.ptsUs > 14_500_000)
    }

    @Test
    fun `rebases every kept sample onto zero`() {
        val samples = listOf(
            video(10_000_000, keyframe = true),
            video(10_033_333, keyframe = false),
            video(10_066_666, keyframe = false),
        )

        val selection = KeepPlan.select(samples, windowUs = 5_000_000, nowUs = 10_100_000)

        assertEquals(listOf(0L, 33_333L, 66_666L), selection.samples.map { it.ptsUs })
    }

    @Test
    fun `keeps the audio that falls inside the same range`() {
        val samples = listOf(
            audio(9_000_000),
            video(10_000_000, keyframe = true),
            audio(10_010_000),
            video(10_033_333, keyframe = false),
            audio(10_500_000),
        )

        val selection = KeepPlan.select(samples, windowUs = 1_000_000, nowUs = 10_400_000)

        assertEquals(
            listOf(RollTrack.VIDEO, RollTrack.AUDIO, RollTrack.VIDEO),
            selection.samples.map { it.track },
        )
        assertEquals(listOf(0L, 10_000L, 33_333L), selection.samples.map { it.ptsUs })
    }

    @Test
    fun `nothing encoded after the tap goes in`() {
        val samples = listOf(
            video(0, keyframe = true),
            video(500_000, keyframe = true),
            video(1_000_000, keyframe = true),
        )

        val selection = KeepPlan.select(samples, windowUs = 20_000_000, nowUs = 600_000)

        assertEquals(listOf(0L, 500_000L), selection.samples.map { it.ptsUs })
        assertEquals(600_000L, selection.durationUs)
    }

    @Test
    fun `a roll shorter than the window keeps everything it has`() {
        val samples = roll(0, 4_000_000)

        val selection = KeepPlan.select(samples, windowUs = 20_000_000, nowUs = 4_000_000)

        assertEquals(samples.size, selection.samples.size)
        assertEquals(0L, selection.samples.first().ptsUs)
    }

    @Test
    fun `a ring whose first frames are not a keyframe starts at the first one that is`() {
        val samples = listOf(
            video(0, keyframe = false),
            video(33_333, keyframe = false),
            video(66_666, keyframe = true),
            video(100_000, keyframe = false),
        )

        val selection = KeepPlan.select(samples, windowUs = 20_000_000, nowUs = 200_000)

        assertEquals(listOf(0L, 33_334L), selection.samples.map { it.ptsUs })
    }

    @Test
    fun `no video keyframe means there is nothing to keep`() {
        val samples = listOf(video(0, keyframe = false), audio(10_000))

        val selection = KeepPlan.select(samples, windowUs = 20_000_000, nowUs = 200_000)

        assertTrue(selection.isEmpty)
        assertEquals(0L, selection.durationUs)
    }

    @Test
    fun `the samples come out in presentation order`() {
        val samples = listOf(
            audio(120_000),
            video(0, keyframe = true),
            audio(20_000),
            video(33_333, keyframe = false),
        )

        val selection = KeepPlan.select(samples, windowUs = 20_000_000, nowUs = 200_000)

        assertEquals(listOf(0L, 20_000L, 33_333L, 120_000L), selection.samples.map { it.ptsUs })
    }
}
