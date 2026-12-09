package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReplaceableTest {

    @Test
    fun `newer replaces and older does not`() {
        assertTrue(Replaceable.mayReplace(11, "bb", 10, "aa"))
        assertFalse(Replaceable.mayReplace(9, "00", 10, "aa"))
    }

    @Test
    fun `a tie goes to the lower id, and the same event again is let through`() {
        assertTrue(Replaceable.mayReplace(10, "aa", 10, "bb"))
        assertFalse(Replaceable.mayReplace(10, "bb", 10, "aa"))
        assertTrue(Replaceable.mayReplace(10, "AA", 10, "aa"))
        // The relay echoing the rider's own unsent row.
        assertTrue(Replaceable.mayReplace(10, "bb", 10, null))
    }

    @Test
    fun `only a strictly newer copy, or a tie won on id, outlives a tombstone`() {
        assertTrue(Replaceable.outlives(11, "ff", 10, "00"))
        assertFalse(Replaceable.outlives(10, "ff", 10, "00"))
        assertFalse(Replaceable.outlives(9, "00", 10, "ff"))
        assertTrue(Replaceable.outlives(10, "00", 10, "ff"))
        assertFalse(Replaceable.outlives(10, "00", 10, null))
        assertFalse(Replaceable.outlives(10, "aa", 10, "aa"))
    }
}
