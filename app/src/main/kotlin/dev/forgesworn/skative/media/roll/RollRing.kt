package dev.forgesworn.skative.media.roll

/** Which encoder a sample came out of. */
enum class RollTrack { VIDEO, AUDIO }

/**
 * One encoded sample on its way to nowhere in particular: it either falls off
 * the front of the [RollRing] or it is written into a kept roll
 * (decisions-v0.2 §16). Deliberately free of `android.media` types so the
 * ring and the keep window can be reasoned about — and tested — as arithmetic.
 */
class RollSample(
    val track: RollTrack,
    val ptsUs: Long,
    val flags: Int,
    val bytes: ByteArray,
) {
    val keyframe: Boolean get() = flags and FLAG_KEYFRAME != 0

    val sizeBytes: Int get() = bytes.size

    /** Rebased onto a new zero, for a file whose first frame is time zero. */
    fun shiftedTo(originUs: Long): RollSample =
        RollSample(track = track, ptsUs = ptsUs - originUs, flags = flags, bytes = bytes)

    companion object {
        /** The value of `MediaCodec.BUFFER_FLAG_KEY_FRAME`, without the import. */
        const val FLAG_KEYFRAME: Int = 1
    }
}

/**
 * The last few seconds of the roll, and nothing else.
 *
 * Samples go in at the back; when the byte cap is passed the front is dropped
 * until the ring is inside it again *and* its oldest video sample is a
 * keyframe, because half a group of pictures decodes to nothing and would only
 * be paying for memory a Keep could never use.
 *
 * Every method is synchronized: the encoder callback thread fills it while the
 * Keep tap reads it.
 */
class RollRing(capacityBytes: Long) {

    private var capacityBytes: Long = capacityBytes

    private val samples = ArrayDeque<RollSample>()

    var sizeBytes: Long = 0L
        private set
        get() = synchronized(this) { field }

    fun add(sample: RollSample) = synchronized(this) {
        samples.addLast(sample)
        sizeBytes += sample.sizeBytes
        evict()
    }

    /** A copy, so the muxer can take its time while the ring keeps filling. */
    fun snapshot(): List<RollSample> = synchronized(this) { samples.toList() }

    /**
     * The window is changeable while rolling (§16), so the cap moves with it.
     * Narrowing gives the memory back at that moment rather than at whatever
     * frame happens to arrive next.
     */
    fun resize(capacityBytes: Long) = synchronized(this) {
        this.capacityBytes = capacityBytes
        evict()
    }

    fun clear() = synchronized(this) {
        samples.clear()
        sizeBytes = 0L
    }

    private fun evict() {
        while (samples.size > 1 && sizeBytes > capacityBytes) {
            dropOldest()
        }
        // Whatever the cap left behind, the front is now trimmed to the first
        // keyframe: the frames before it cannot be decoded without the one
        // that was just dropped.
        while (samples.size > 1 && !samples.first().let { it.track == RollTrack.VIDEO && it.keyframe }) {
            dropOldest()
        }
    }

    private fun dropOldest() {
        sizeBytes -= samples.removeFirst().sizeBytes
    }

    companion object {

        /** The least a ring may be squeezed to: a few seconds is still a Keep. */
        const val MIN_BUDGET_BYTES: Long = 16L * 1024 * 1024

        /** The most one is ever allowed, however roomy the heap looks. */
        const val MAX_BUDGET_BYTES: Long = 192L * 1024 * 1024

        /**
         * How big a ring a window needs: the bits the encoders will produce in
         * that many seconds, plus half again, because a bitrate is an average
         * and a keyframe is far bigger than the frames around it -- and never
         * more than [maxBytes].
         *
         * The cap is not a nicety. §16 offers a 60-second window and 1080p at
         * 10 Mbit, and that arithmetic comes to 114 MB of `ByteArray` held in
         * the Java heap, on a phone whose heap limit is often 256 MB and whose
         * image cache has already taken a quarter of it. Unbounded, the rider
         * who picks the widest window gets an `OutOfMemoryError` somewhere in
         * the middle of a session; capped, they get a roll that is as long as
         * the phone can actually hold, which [KeepPlan] already knows how to
         * produce -- it is the same case as a roll younger than the window.
         */
        fun capacityBytes(
            windowSeconds: Int,
            videoBitrate: Int,
            audioBitrate: Int,
            maxBytes: Long = budgetBytes(Runtime.getRuntime().maxMemory()),
        ): Long = minOf(bytesPerSecond(videoBitrate, audioBitrate) * windowSeconds.toLong(), maxBytes)

        /** What a second of roll costs, keyframe allowance and all. */
        private fun bytesPerSecond(videoBitrate: Int, audioBitrate: Int): Long =
            (videoBitrate.toLong() + audioBitrate.toLong()) / 8L * 3L / 2L

        /**
         * How many seconds the ring will really hold, which is not always the
         * number on the chip.
         *
         * §16 offers 60 seconds and 1080p at 10 Mbit, and [budgetBytes] will
         * not spend more than a quarter of the heap on it -- so on an ordinary
         * phone the widest window is about half of what it says. The recorder
         * has always handled that correctly (a full ring is the same case as a
         * roll younger than the window); the screen was the part that lied,
         * offering a button that said 60 and produced 34. This is the number
         * the button should be showing.
         */
        fun effectiveWindowSeconds(
            windowSeconds: Int,
            videoBitrate: Int,
            audioBitrate: Int,
            maxBytes: Long = budgetBytes(Runtime.getRuntime().maxMemory()),
        ): Int {
            val perSecond = bytesPerSecond(videoBitrate, audioBitrate)
            if (perSecond <= 0L) return windowSeconds
            val held = capacityBytes(windowSeconds, videoBitrate, audioBitrate, maxBytes) / perSecond
            return held.coerceIn(0L, windowSeconds.toLong()).toInt()
        }

        /**
         * What this device may spend on buffered video: a quarter of the Java
         * heap, floored and ceilinged.
         *
         * A quarter rather than a half because the ring is not the only thing
         * in the heap -- the preview, Compose, and an image cache that helps
         * itself to a quarter as well -- and because the moment a Keep starts
         * the muxer is walking the same arrays.
         */
        fun budgetBytes(maxMemoryBytes: Long): Long =
            (maxMemoryBytes / 4L).coerceIn(MIN_BUDGET_BYTES, MAX_BUDGET_BYTES)
    }
}
