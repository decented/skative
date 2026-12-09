package dev.forgesworn.skative.social

import kotlin.test.Test
import kotlin.test.assertEquals

class SpotFlagRowsTest {

    @Test
    fun `a flag that has not been published yet is keyed by its local id`() {
        assertEquals("local-1", SpotFlagRows.rowId("local-1", null))
    }

    @Test
    fun `a published flag is keyed by its event id, so the relay's copy lands on the same row`() {
        assertEquals("e".repeat(64), SpotFlagRows.rowId("local-1", "e".repeat(64)))
    }

    @Test
    fun `an event id that is not one is not allowed to become a key`() {
        assertEquals("local-1", SpotFlagRows.rowId("local-1", "not-an-event-id"))
        assertEquals("local-1", SpotFlagRows.rowId("local-1", ""))
    }
}
