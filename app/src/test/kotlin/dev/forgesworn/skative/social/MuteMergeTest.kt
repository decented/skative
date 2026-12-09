package dev.forgesworn.skative.social

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a relay's copy of the mute list is allowed to do to this device's
 * mirror (§14, review round 2).
 *
 * Kind 10000 is replaceable, so a refresh is a whole-list overwrite -- and the
 * refresh runs on a schedule the rider knows nothing about. A rider who mutes
 * somebody on a train with no signal has a queued PUBLISH_MUTE and a relay
 * copy that predates it; a refresh that landed in between used to hand them
 * back the person they had just blocked.
 */
class MuteMergeTest {

    private val bully = "a".repeat(64)
    private val other = "b".repeat(64)
    private val third = "c".repeat(64)

    @Test
    fun `with nothing queued the relay's copy simply wins`() {
        // Which is the point of a refresh: another client's mute arrives, and
        // another client's *unmute* takes effect too.
        assertEquals(
            setOf(other),
            MuteMerge.merge(relay = setOf(other), local = setOf(bully), pending = emptyList()),
        )
    }

    @Test
    fun `a queued mute survives a relay copy that predates it`() {
        val merged = MuteMerge.merge(
            relay = setOf(other),
            local = setOf(other, bully),
            pending = listOf(MuteMerge.Pending(bully, muted = true)),
        )
        assertTrue(bully in merged, "the rider muted them; a stale relay copy does not undo that")
        assertTrue(other in merged)
    }

    @Test
    fun `nothing already muted is lost while any write is in flight`() {
        // The queued job is about one person, but the relay copy is stale as a
        // whole -- so while it is un-flushed, the mirror does not shrink.
        val merged = MuteMerge.merge(
            relay = emptySet(),
            local = setOf(bully, other),
            pending = listOf(MuteMerge.Pending(third, muted = true)),
        )
        assertEquals(setOf(bully, other, third), merged)
    }

    @Test
    fun `a queued unmute is honoured, since that is the rider's own intent too`() {
        val merged = MuteMerge.merge(
            relay = setOf(bully, other),
            local = setOf(bully, other),
            pending = listOf(MuteMerge.Pending(bully, muted = false)),
        )
        assertEquals(setOf(other), merged)
    }

    @Test
    fun `the later of two queued answers about one person wins`() {
        val merged = MuteMerge.merge(
            relay = emptySet(),
            local = setOf(bully),
            pending = listOf(MuteMerge.Pending(bully, muted = false), MuteMerge.Pending(bully, muted = true)),
        )
        assertEquals(setOf(bully), merged)
    }

    @Test
    fun `pubkeys are compared in one case`() {
        val merged = MuteMerge.merge(
            relay = setOf(bully.uppercase()),
            local = emptySet(),
            pending = emptyList(),
        )
        assertEquals(setOf(bully), merged)
    }
}
