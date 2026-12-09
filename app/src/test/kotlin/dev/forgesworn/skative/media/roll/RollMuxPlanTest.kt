package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The order and the track slots a kept roll is written in. A muxer that is
 * told about a track and then given no samples for it writes a file that
 * nothing will play, so the plan decides the tracks from what was actually
 * kept rather than from what the recorder happened to have running.
 */
class RollMuxPlanTest {

    private fun video(ptsUs: Long, keyframe: Boolean) =
        RollSample(RollTrack.VIDEO, ptsUs, if (keyframe) RollSample.FLAG_KEYFRAME else 0, ByteArray(8))

    private fun audio(ptsUs: Long) = RollSample(RollTrack.AUDIO, ptsUs, 0, ByteArray(4))

    private fun selectionOf(vararg samples: RollSample) =
        KeepPlan.select(samples.toList(), windowUs = 60_000_000, nowUs = 10_000_000)

    @Test
    fun `a silent roll is written as one video track`() {
        val plan = RollMuxPlan.of(selectionOf(video(0, keyframe = true), video(33_333, keyframe = false)))

        assertEquals(0, plan.videoSlot)
        assertNull(plan.audioSlot)
        assertEquals(1, plan.trackCount)
        assertEquals(listOf(0, 0), plan.writes.map { it.trackSlot })
    }

    @Test
    fun `audio is written into a second track`() {
        val plan = RollMuxPlan.of(
            selectionOf(video(0, keyframe = true), audio(10_000), video(33_333, keyframe = false)),
        )

        assertEquals(1, plan.audioSlot)
        assertEquals(2, plan.trackCount)
        assertEquals(listOf(0, 1, 0), plan.writes.map { it.trackSlot })
    }

    @Test
    fun `the first thing written is a video keyframe`() {
        val plan = RollMuxPlan.of(
            selectionOf(audio(0), video(0, keyframe = true), audio(20_000)),
        )

        val first = plan.writes.first().sample
        assertEquals(RollTrack.VIDEO, first.track)
        assertTrue(first.keyframe)
    }

    @Test
    fun `writes are in presentation order`() {
        val plan = RollMuxPlan.of(
            selectionOf(video(0, keyframe = true), audio(120_000), video(33_333, keyframe = false), audio(20_000)),
        )

        assertEquals(listOf(0L, 20_000L, 33_333L, 120_000L), plan.writes.map { it.sample.ptsUs })
    }

    @Test
    fun `an empty selection writes nothing and needs no tracks`() {
        val plan = RollMuxPlan.of(KeepPlan.EMPTY)

        assertEquals(0, plan.trackCount)
        assertTrue(plan.writes.isEmpty())
        assertTrue(plan.isEmpty)
    }
}
