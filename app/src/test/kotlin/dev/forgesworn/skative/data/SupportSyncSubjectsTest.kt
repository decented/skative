package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [SupportSync.start] only ever widens what it watches (§13a).
 *
 * The Support screen used to restart it with the rider's own key alone, which
 * dropped every friend and spot owner the container had asked about until the
 * next launch.
 */
class SupportSyncSubjectsTest {

    private val me = "a".repeat(64)
    private val friend = "b".repeat(64)
    private val owner = "c".repeat(64)

    @Test
    fun `a screen asking about one rider keeps everybody already watched`() {
        val container = SupportSync.subjects(emptyList(), listOf(me, friend, owner))

        assertEquals(listOf(me, friend, owner), SupportSync.subjects(container, listOf(me)))
    }

    @Test
    fun `new keys are added lower-cased and without repeats`() {
        assertEquals(listOf(me, friend), SupportSync.subjects(listOf(me), listOf(friend.uppercase(), me.uppercase())))
    }

    @Test
    fun `the keys already held keep their place under the cap`() {
        val held = (0 until SupportSync.MAX_SUBJECTS).map { it.toString(16).padStart(64, '0') }

        assertEquals(held, SupportSync.subjects(held, listOf(friend)))
    }
}
