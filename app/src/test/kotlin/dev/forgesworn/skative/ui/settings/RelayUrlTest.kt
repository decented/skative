package dev.forgesworn.skative.ui.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which relay addresses Settings will take (decisions-v0.2 §7/§8). */
class RelayUrlTest {

    @Test
    fun `a wss relay is accepted`() {
        assertTrue(isValidRelayUrl("wss://relay.damus.io"))
        assertTrue(isValidRelayUrl("  wss://relay.damus.io  "), "a pasted address arrives with whitespace")
    }

    @Test
    fun `a cleartext ws relay is refused, because the platform would block it anyway`() {
        assertFalse(isValidRelayUrl("ws://relay.example.com"))
        val problem = relayUrlProblem("ws://relay.example.com")
        assertNotNull(problem)
        assertTrue("ws://" in problem, "the message has to name what was wrong with it: $problem")
    }

    @Test
    fun `the scheme on its own is not an address`() {
        assertFalse(isValidRelayUrl("wss://"))
    }

    @Test
    fun `nothing typed yet is not an error`() {
        assertNull(relayUrlProblem(""))
        assertNull(relayUrlProblem("   "))
    }

    @Test
    fun `anything else is told what a relay address looks like`() {
        assertEquals("Relay addresses start with wss://", relayUrlProblem("https://relay.example.com"))
    }
}
