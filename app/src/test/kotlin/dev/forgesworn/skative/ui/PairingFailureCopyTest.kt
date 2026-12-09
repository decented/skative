package dev.forgesworn.skative.ui

import dev.forgesworn.skative.identity.PairingState
import dev.forgesworn.skative.identity.RelayAttempt
import dev.forgesworn.skative.identity.RelayFailureKind
import dev.forgesworn.skative.identity.RelayProgress
import dev.forgesworn.skative.identity.SignInWithSignet
import dev.forgesworn.skative.ui.identity.IdentityUiState
import dev.forgesworn.skative.ui.identity.PairingRetry
import dev.forgesworn.skative.ui.identity.pairingFailureCopy
import dev.forgesworn.skative.ui.identity.pairingRetryFor
import dev.forgesworn.skative.ui.identity.withMessageDismissed
import dev.forgesworn.skative.ui.identity.withPairingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PairingFailureCopyTest {

    private val noConnect = pairingFailureCopy("no signer answered the pairing QR")
    private val noPubkey = pairingFailureCopy("the signer did not answer 'get_public_key' within 30000ms")

    @Test fun `a stalled get_public_key says My Signet connected`() {
        assertTrue(noPubkey.startsWith("My Signet connected"), noPubkey)
    }

    @Test fun `the two pairing steps read differently`() {
        assertNotEquals(noConnect, noPubkey)
    }

    @Test fun `a bunker connect timeout still reads as didn't answer`() {
        assertEquals(
            "My Signet didn't answer. Check it says connected, then try again.",
            pairingFailureCopy("the signer did not answer 'connect' within 180000ms"),
        )
    }

    @Test fun `no relay reachable is a network problem`() {
        assertTrue(pairingFailureCopy("could not reach any relay").startsWith("Couldn't reach the network"))
    }

    @Test fun `anything else is shown as given`() {
        assertEquals("the signer refused 'connect': nope", pairingFailureCopy("the signer refused 'connect': nope"))
    }

    // ---- Sign in with Signet ---------------------------------------------

    @Test fun `a decline in My Signet says so, with Try again`() {
        assertEquals("You declined in My Signet.", pairingFailureCopy(SignInWithSignet.DECLINED))
        assertEquals(PairingRetry.SIGN_IN, pairingRetryFor(PairingState.Failed(SignInWithSignet.DECLINED, signIn = true)))
    }

    @Test fun `a profile with no bunker is pointed at its guardian or the QR pairing`() {
        assertEquals(
            "This profile can't sign for Skative from My Signet yet. Ask your guardian, or pair with a QR code instead.",
            pairingFailureCopy(SignInWithSignet.NO_BUNKER),
        )
        assertEquals(PairingRetry.QR_INSTEAD, pairingRetryFor(PairingState.Failed(SignInWithSignet.NO_BUNKER, signIn = true)))
    }

    @Test fun `an unanswered sign-in has its own copy, not the QR pairing's`() {
        val copy = pairingFailureCopy(SignInWithSignet.NO_ANSWER)
        assertTrue("Approve the sign-in" in copy, copy)
        assertEquals(PairingRetry.SIGN_IN, pairingRetryFor(PairingState.Failed(SignInWithSignet.NO_ANSWER, signIn = true)))
    }

    @Test fun `a relay refusing the sign-in says so, and offers Try again`() {
        assertEquals(
            "The relay wouldn't pass on My Signet's answer. Try again, or pair with a QR code instead.",
            pairingFailureCopy(SignInWithSignet.RELAY_REFUSED),
        )
        assertEquals(PairingRetry.SIGN_IN, pairingRetryFor(PairingState.Failed(SignInWithSignet.RELAY_REFUSED, signIn = true)))
    }

    @Test fun `a bunker answering as another profile says the rider is not logged in`() {
        assertTrue("not logged in" in pairingFailureCopy(SignInWithSignet.WRONG_PROFILE))
        assertEquals(PairingRetry.SIGN_IN, pairingRetryFor(PairingState.Failed(SignInWithSignet.WRONG_PROFILE, signIn = true)))
    }

    @Test fun `a retry starts the login that failed`() {
        assertEquals(PairingRetry.SIGN_IN, pairingRetryFor(PairingState.Failed("could not reach any relay", signIn = true)))
        assertEquals(PairingRetry.QR_AGAIN, pairingRetryFor(PairingState.Failed("could not reach any relay")))
        assertEquals(PairingRetry.QR_AGAIN, pairingRetryFor(PairingState.Failed("no signer answered the pairing QR")))
        assertNull(pairingRetryFor(PairingState.Failed("the signer refused 'connect': nope")))
    }

    // ---- A retry belongs to the failure it was offered with -----------------

    private val declined = IdentityUiState().withPairingState(PairingState.Failed(SignInWithSignet.DECLINED, signIn = true))

    @Test fun `a decline offers Try again`() {
        assertEquals(PairingRetry.SIGN_IN, declined.pairingRetry)
    }

    @Test fun `Cancel after a decline takes the retry away, so a later snackbar cannot start a sign-in`() {
        val cancelled = declined.withPairingState(PairingState.Idle)
        assertNull(cancelled.pairingRetry)
        assertEquals(false, cancelled.pairingTimedOut)
    }

    @Test fun `dismissing the failure takes its retry away`() {
        val timedOut = IdentityUiState().withPairingState(PairingState.Failed(SignInWithSignet.NO_ANSWER, signIn = true))
        assertEquals(true, timedOut.pairingTimedOut)
        val dismissed = timedOut.withMessageDismissed()
        assertNull(dismissed.pairingRetry)
        assertEquals(false, dismissed.pairingTimedOut)
        assertNull(dismissed.error)
    }

    @Test fun `the screen state carries the relays tried and the attempt it is on, and drops them after`() {
        val attempts = listOf(RelayAttempt("nos.lol", RelayFailureKind.CLOSED))
        val failed = IdentityUiState().withPairingState(
            PairingState.Failed(SignInWithSignet.RELAY_REFUSED, signIn = true, relayAttempts = attempts),
        )
        assertEquals(attempts, failed.pairingRelayAttempts)
        assertEquals(emptyList(), failed.withMessageDismissed().pairingRelayAttempts)

        val trying = failed.withPairingState(PairingState.Waiting(relayProgress = RelayProgress(2, 3)))
        assertEquals(RelayProgress(2, 3), trying.pairingRelayProgress)
        assertEquals(emptyList(), trying.pairingRelayAttempts)
        assertNull(trying.withPairingState(PairingState.Idle).pairingRelayProgress)
    }

    @Test fun `a sign-in that every relay failed has a headline that does not blame one relay`() {
        val copy = pairingFailureCopy(SignInWithSignet.ALL_RELAYS_FAILED)
        assertTrue(copy.startsWith("No relay would carry the sign-in"), copy)
        assertEquals(
            PairingRetry.SIGN_IN,
            pairingRetryFor(PairingState.Failed(SignInWithSignet.ALL_RELAYS_FAILED, signIn = true)),
        )
    }

    @Test fun `the relay list belongs to its own error and goes when another error replaces it`() {
        val attempts = listOf(RelayAttempt("nos.lol", RelayFailureKind.CLOSED))
        val failed = IdentityUiState().withPairingState(
            PairingState.Failed(SignInWithSignet.ALL_RELAYS_FAILED, signIn = true, relayAttempts = attempts),
        )
        assertEquals(attempts, failed.failedRelayAttempts)
        assertEquals(emptyList(), failed.copy(error = "Could not save").failedRelayAttempts)
        assertEquals(emptyList(), failed.copy(error = null).failedRelayAttempts)
    }
}
