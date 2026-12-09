package dev.forgesworn.skative.ui.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PendingSendsLineTest {

    @Test
    fun `the line counts things, in plain words`() {
        assertEquals("1 thing waiting to send", pendingSendsText(1))
        assertEquals("3 things waiting to send", pendingSendsText(3))
    }

    @Test
    fun `the line says nothing about keys, relays or protocols`() {
        val words = pendingSendsText(3).lowercase()
        listOf("key", "relay", "nip", "sign").forEach { assertFalse(it in words, "'$it' in \"$words\"") }
    }
}
