package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [Sport.pickTaggingSport]: the §35 review fix for entry points ("Tag now",
 * "Add clip here", a SKATE challenge) that used to guess the same sport for
 * every rider with more than one enabled, regardless of context.
 */
class SportTest {

    @Test
    fun `prefers a sport the context names, over the guess`() {
        val enabled = setOf(Sport.SKATE, Sport.BMX)

        // Context names BMX; without context the guess would be SKATE (first
        // enum entry among enabled sports).
        assertEquals(Sport.BMX, Sport.pickTaggingSport(listOf("bmx"), enabled))
    }

    @Test
    fun `a context sport the rider has not enabled is skipped`() {
        val enabled = setOf(Sport.SKATE)

        assertEquals(Sport.SKATE, Sport.pickTaggingSport(listOf("bmx", "scooter"), enabled))
    }

    @Test
    fun `no context falls back to the first enabled sport in catalogue order`() {
        // Sport.entries order is skate, scooter, bmx: scooter is "first
        // enabled" here even though bmx was added to the set first.
        val enabled = setOf(Sport.BMX, Sport.SCOOTER)

        assertEquals(Sport.SCOOTER, Sport.pickTaggingSport(emptyList(), enabled))
    }

    @Test
    fun `nothing enabled at all falls back to the first sport overall`() {
        assertEquals(Sport.SKATE, Sport.pickTaggingSport(listOf("bmx"), emptySet()))
    }

    @Test
    fun `the first matching context sport wins when the context names several`() {
        val enabled = setOf(Sport.SKATE, Sport.SCOOTER, Sport.BMX)

        // Sport.entries order is skate, scooter, bmx -- scooter should win
        // over bmx even though bmx is listed first in the context.
        assertEquals(Sport.SCOOTER, Sport.pickTaggingSport(listOf("bmx", "scooter"), enabled))
    }
}
