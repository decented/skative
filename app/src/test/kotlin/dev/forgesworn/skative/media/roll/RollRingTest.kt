package dev.forgesworn.skative.media.roll

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ring the roll recorder fills while nothing is being saved
 * (decisions-v0.2 §16). Encoded samples go in at the back and fall off the
 * front, so a roll of any length costs a fixed amount of memory.
 */
class RollRingTest {

    private fun video(ptsUs: Long, keyframe: Boolean, bytes: Int = 100) =
        RollSample(RollTrack.VIDEO, ptsUs, if (keyframe) RollSample.FLAG_KEYFRAME else 0, ByteArray(bytes))

    private fun audio(ptsUs: Long, bytes: Int = 10) =
        RollSample(RollTrack.AUDIO, ptsUs, 0, ByteArray(bytes))

    @Test
    fun `keeps everything while it is under the cap`() {
        val ring = RollRing(capacityBytes = 1_000)

        ring.add(video(0, keyframe = true))
        ring.add(video(33_333, keyframe = false))
        ring.add(audio(20_000))

        assertEquals(listOf(0L, 33_333L, 20_000L), ring.snapshot().map { it.ptsUs })
        assertEquals(210L, ring.sizeBytes)
    }

    @Test
    fun `drops the oldest samples once the cap is passed`() {
        val ring = RollRing(capacityBytes = 250)

        ring.add(video(0, keyframe = true))
        ring.add(video(500_000, keyframe = true))
        ring.add(video(1_000_000, keyframe = true))

        assertEquals(listOf(500_000L, 1_000_000L), ring.snapshot().map { it.ptsUs })
        assertTrue(ring.sizeBytes <= 250)
    }

    @Test
    fun `the oldest video sample it keeps is always a keyframe`() {
        // Half a GOP is unplayable, so evicting a keyframe evicts the frames
        // that depended on it rather than leaving them stranded at the front.
        val ring = RollRing(capacityBytes = 250)

        ring.add(video(0, keyframe = true))
        ring.add(video(33_333, keyframe = false))
        ring.add(video(500_000, keyframe = true))

        assertEquals(listOf(500_000L), ring.snapshot().map { it.ptsUs })
    }

    @Test
    fun `audio older than the oldest video keyframe is not stranded either`() {
        val ring = RollRing(capacityBytes = 130)

        ring.add(video(0, keyframe = true))
        ring.add(audio(10_000))
        ring.add(video(500_000, keyframe = true))

        assertEquals(listOf(500_000L), ring.snapshot().map { it.ptsUs })
    }

    @Test
    fun `a single sample larger than the cap is still kept`() {
        val ring = RollRing(capacityBytes = 50)

        ring.add(video(0, keyframe = true, bytes = 400))

        assertEquals(1, ring.snapshot().size)
    }

    @Test
    fun `the cap is the window times the bitrate with headroom`() {
        // 20 s of 8 Mbps video and 128 kbps audio, times 1.5.
        assertEquals(
            (20L * (8_000_000L + 128_000L) / 8L * 3L / 2L),
            RollRing.capacityBytes(windowSeconds = 20, videoBitrate = 8_000_000, audioBitrate = 128_000),
        )
    }

    @Test
    fun `widening the window keeps what is already buffered`() {
        val ring = RollRing(capacityBytes = 250)
        ring.add(video(0, keyframe = true))
        ring.add(video(500_000, keyframe = true))

        ring.resize(1_000)
        ring.add(video(1_000_000, keyframe = true))

        assertEquals(listOf(0L, 500_000L, 1_000_000L), ring.snapshot().map { it.ptsUs })
    }

    @Test
    fun `narrowing the window drops the excess at once`() {
        // The rider goes from 60 s to 15 s mid-roll: the memory has to come
        // back then, not at whatever moment the next frame happens to land.
        val ring = RollRing(capacityBytes = 1_000)
        ring.add(video(0, keyframe = true))
        ring.add(video(500_000, keyframe = true))
        ring.add(video(1_000_000, keyframe = true))

        ring.resize(150)

        assertEquals(listOf(1_000_000L), ring.snapshot().map { it.ptsUs })
    }

    @Test
    fun `clearing frees everything`() {
        val ring = RollRing(capacityBytes = 1_000)
        ring.add(video(0, keyframe = true))

        ring.clear()

        assertEquals(emptyList<RollSample>(), ring.snapshot())
        assertEquals(0L, ring.sizeBytes)
    }

    // --- what the window is allowed to cost ---------------------------------

    @Test
    fun `a window costs the bits the encoders make in it, plus half again`() {
        // 20 s of 10 Mbit video and 128 kbit audio, x1.5 for keyframes.
        val bytes = RollRing.capacityBytes(
            windowSeconds = 20,
            videoBitrate = 10_000_000,
            audioBitrate = 128_000,
            maxBytes = Long.MAX_VALUE,
        )

        assertEquals(20L * 10_128_000L / 8L * 3L / 2L, bytes)
    }

    @Test
    fun `the widest window at the highest bitrate is capped, not honoured`() {
        // 60 s of 1080p is 114 MB of byte arrays, which is most of a phone's
        // Java heap and an OutOfMemoryError halfway through a session. The cap
        // is what turns that into a shorter roll instead of a crash.
        val uncapped = RollRing.capacityBytes(60, 10_000_000, 128_000, maxBytes = Long.MAX_VALUE)
        val capped = RollRing.capacityBytes(60, 10_000_000, 128_000, maxBytes = 64L * 1024 * 1024)

        assertTrue(uncapped > 100L * 1024 * 1024, "60 s of 1080p really is that big: $uncapped")
        assertEquals(64L * 1024 * 1024, capped)
    }

    @Test
    fun `a window that fits is left alone`() {
        // 60 s of 720p is well inside the budget, which is the whole reason
        // 720p is offered: the rider who wants the long window can have it.
        val bytes = RollRing.capacityBytes(60, 5_000_000, 128_000, maxBytes = 64L * 1024 * 1024)

        assertEquals(60L * 5_128_000L / 8L * 3L / 2L, bytes)
        assertTrue(bytes < 64L * 1024 * 1024)
    }

    // --- what the button is allowed to say ----------------------------------

    @Test
    fun `the widest window says what the phone can actually hold`() {
        // The cap turns 60 s of 1080p into however many seconds 64 MB is, and
        // §16's button used to promise the 60 regardless.
        val seconds = RollRing.effectiveWindowSeconds(60, 10_000_000, 0, maxBytes = 64L * 1024 * 1024)

        assertEquals(35, seconds)
        assertTrue(seconds < 60)
    }

    @Test
    fun `a window that fits is reported as asked for`() {
        assertEquals(60, RollRing.effectiveWindowSeconds(60, 5_000_000, 128_000, maxBytes = 64L * 1024 * 1024))
        assertEquals(20, RollRing.effectiveWindowSeconds(20, 10_000_000, 128_000, maxBytes = 64L * 1024 * 1024))
    }

    @Test
    fun `the seconds reported are as many as the ring is sized for and no more`() {
        val cap = 64L * 1024 * 1024
        val seconds = RollRing.effectiveWindowSeconds(60, 10_000_000, 128_000, maxBytes = cap)

        // What the ring will hold has to fit inside it, and one more second
        // would not: the number on the button is the honest one either way.
        assertTrue(RollRing.capacityBytes(seconds, 10_000_000, 128_000, maxBytes = Long.MAX_VALUE) <= cap)
        assertTrue(RollRing.capacityBytes(seconds + 1, 10_000_000, 128_000, maxBytes = Long.MAX_VALUE) > cap)
    }

    @Test
    fun `the budget is a quarter of the heap, between a floor and a ceiling`() {
        assertEquals(64L * 1024 * 1024, RollRing.budgetBytes(256L * 1024 * 1024))
        // A tiny heap still gets enough for a few seconds rather than nothing.
        assertEquals(RollRing.MIN_BUDGET_BYTES, RollRing.budgetBytes(16L * 1024 * 1024))
        // A huge heap does not get to spend all of it on buffered video.
        assertEquals(RollRing.MAX_BUDGET_BYTES, RollRing.budgetBytes(4L * 1024 * 1024 * 1024))
    }
}
