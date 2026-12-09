package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one door every "this needs an account" tap goes through (login-gate
 * plan, part C): don't rely on catching [NotLoggedIn] after the tap.
 */
class LoginGateTest {

    private fun provider(): SignerProvider = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))

    @Test
    fun `a first login waits for all first-run screens and continues once`() {
        val signers = provider()
        val gate = LoginGate(signers)
        var ran = 0
        gate.runGated { ran++ }
        assertFalse(gate.resumePending(ready = true), "a stale ready screen cannot bypass login")
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test")
        repeat(3) { assertFalse(gate.resumePending(ready = false)) }
        assertEquals(0, ran)
        assertTrue(gate.resumePending(ready = true))
        assertFalse(gate.resumePending(ready = true))
        assertEquals(1, ran)
    }

    @Test
    fun `logout before first-run completes keeps the action from running`() {
        val signers = provider()
        val gate = LoginGate(signers)
        var ran = 0
        gate.runGated { ran++ }
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test")
        signers.disconnect()
        assertFalse(gate.resumePending(ready = true))
        gate.dismiss()
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test")
        assertFalse(gate.resumePending(ready = true))
        assertEquals(0, ran)
    }

    @Test
    fun `a gated tap runs right away when already logged in`() {
        val signers = provider().also { it.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test") }
        val gate = LoginGate(signers)
        var ran = 0

        gate.runGated { ran++ }

        assertEquals(1, ran)
        assertNull(gate.pendingAction.value, "nothing to show a sheet for -- it already ran")
    }

    @Test
    fun `a gated tap while logged out is queued rather than run, and opens the sheet`() {
        val gate = LoginGate(provider())
        var ran = 0

        gate.runGated { ran++ }

        assertEquals(0, ran, "not run until a login lands")
        assertEquals(true, gate.pendingAction.value != null, "the sheet has something to show")
    }

    @Test
    fun `the queued tap runs once the sheet's host takes it, and only once`() {
        val gate = LoginGate(provider())
        var ran = 0
        gate.runGated { ran++ }

        val action = gate.takePending()
        action?.invoke()

        assertEquals(1, ran)
        assertNull(gate.pendingAction.value, "taken, so a second host reading this sees nothing queued")
        assertNull(gate.takePending(), "already taken once")
    }

    @Test
    fun `dismissing the sheet drops the queued tap without running it`() {
        val gate = LoginGate(provider())
        var ran = 0
        gate.runGated { ran++ }

        gate.dismiss()

        assertEquals(0, ran)
        assertNull(gate.pendingAction.value)
    }

    @Test
    fun `a second gated tap while the sheet is open replaces the first`() {
        val gate = LoginGate(provider())
        var first = 0
        var second = 0
        gate.runGated { first++ }

        gate.runGated { second++ }
        gate.takePending()?.invoke()

        assertEquals(0, first, "superseded by the tap the rider is actually looking at")
        assertEquals(1, second)
    }

    @Test
    fun `a queued screen action waits for the recreated host and uses its current callback`() {
        val signers = provider()
        val gate = LoginGate(signers)
        var oldCalls = 0
        var currentArgument: Any? = null
        val dispose = gate.registerAction("event:rsvp") { oldCalls++ }
        gate.runGated("event:rsvp", "going")
        dispose()
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test")
        assertFalse(gate.resumePending(ready = true), "wait for the current destination to register")
        gate.registerAction("event:rsvp") { currentArgument = it }
        assertFalse(gate.resumePending(ready = false), "setup still owns the screen")
        assertTrue(gate.resumePending(ready = true))
        assertEquals("going", currentArgument)
        assertEquals(0, oldCalls)
        assertFalse(gate.resumePending(ready = true))
    }

    @Test
    fun `disposing an old host cannot unregister its replacement`() {
        val signers = provider()
        val gate = LoginGate(signers)
        var currentCalls = 0
        val disposeOld = gate.registerAction("spot:flag") { error("old screen") }
        gate.runGated("spot:flag")
        gate.registerAction("spot:flag") { currentCalls++ }
        disposeOld()
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://test")
        assertTrue(gate.resumePending(ready = true))
        assertEquals(1, currentCalls)
    }
}
