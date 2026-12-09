package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.Nip46Refused
import dev.forgesworn.skative.protocol.Nip46Timeout
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.ui.identity.SignetLine
import dev.forgesworn.skative.ui.identity.signetLine
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.social.FakeOutboxStore
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.OutboxJobType
import dev.forgesworn.skative.social.OutboxProcessor
import dev.forgesworn.skative.social.OutboxState
import dev.forgesworn.skative.social.TEST_PUBKEY
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Logged out, or logged in as a Signet pubkey -- and never a key on the phone (§45). */
class SignerProviderTest {

    private fun provider(
        kv: FakeKeyValueStore = FakeKeyValueStore(),
        vault: FakeKeyVault = FakeKeyVault(),
    ): Pair<SignerProvider, IdentityStore> {
        val identity = IdentityStore(kv, vault)
        return SignerProvider(identity) to identity
    }

    @Test
    fun `boot with no pairing is logged out and mints no key`() {
        val kv = FakeKeyValueStore()
        val vault = FakeKeyVault()
        val (signers, _) = provider(kv, vault)

        assertEquals(LoginState.LoggedOut, signers.login.value)
        assertNull(signers.activePubkey.value)
        assertNull(signers.signer.value)
        assertFalse(signers.signetReachable.value)
        assertFailsWith<NotLoggedIn> { signers.requireSigner() }
        assertFailsWith<NotLoggedIn> { signers.requirePubkey() }
        assertEquals(0, vault.wrapCount, "the vault must stay empty: no key is minted by starting up")
        assertTrue(kv.values.isEmpty(), "found ${kv.values.keys}")
    }

    @Test
    fun `boot with a remembered pairing is logged in while Signet is not answering`() {
        val kv = FakeKeyValueStore()
        val remote = KeyGen.randomSigner().pubkeyHex
        IdentityStore(kv, FakeKeyVault()).rememberSignet("bunker://${"ab".repeat(32)}?relay=wss://r", remote)

        val (signers, _) = provider(kv)

        assertEquals(LoginState.LoggedIn(remote), signers.login.value)
        assertEquals(remote, signers.activePubkey.value)
        assertEquals(remote, signers.requirePubkey())
        assertFalse(signers.signetReachable.value, "nothing has answered yet")
        assertFailsWith<SignetNotConnected> { signers.requireSigner() }
    }

    @Test
    fun `a session answering as the remembered pubkey reattaches, and makes Signet reachable`() {
        val kv = FakeKeyValueStore()
        val remote: LocalSigner = KeyGen.randomSigner()
        IdentityStore(kv, FakeKeyVault()).rememberSignet("bunker://x?relay=wss://r", remote.pubkeyHex)
        val (signers, _) = provider(kv)

        assertTrue(signers.attachSession(remote))

        assertTrue(signers.signetReachable.value)
        assertEquals(remote.pubkeyHex, signers.requireSigner().pubkeyHex)
    }

    @Test
    fun `a session answering as somebody else is not this login coming back`() {
        val kv = FakeKeyValueStore()
        IdentityStore(kv, FakeKeyVault()).rememberSignet("bunker://x?relay=wss://r", KeyGen.randomSigner().pubkeyHex)
        val (signers, _) = provider(kv)

        assertFalse(signers.attachSession(KeyGen.randomSigner()))

        assertFalse(signers.signetReachable.value)
        assertNull(signers.signer.value)
    }

    @Test
    fun `a session cannot log anybody in by reattaching`() {
        val (signers, _) = provider()

        assertFalse(signers.attachSession(KeyGen.randomSigner()))
        assertEquals(LoginState.LoggedOut, signers.login.value)
    }

    @Test
    fun `pairing logs in, attaches the session and remembers it`() {
        val kv = FakeKeyValueStore()
        val (signers, _) = provider(kv)
        val remote: LocalSigner = KeyGen.randomSigner()

        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")

        assertEquals(LoginState.LoggedIn(remote.pubkeyHex), signers.login.value)
        assertEquals(remote.pubkeyHex, signers.requireSigner().pubkeyHex)
        assertEquals(remote.pubkeyHex, signers.activePubkey.value)
        assertTrue(signers.signetReachable.value)
        val reloaded = IdentityStore(kv, FakeKeyVault())
        assertEquals(remote.pubkeyHex, reloaded.loggedInPubkey())
        assertEquals("bunker://x?relay=wss://r", reloaded.signetConnection.value?.bunkerUri)
    }

    @Test
    fun `a request Signet leaves unanswered makes it unreachable, and its next answer makes it reachable`() = runTest {
        val (signers, _) = provider()
        val remote = QuietSigner()
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val unsigned = UnsignedEvent(kind = 1, createdAt = 1)

        remote.quiet = true
        assertFailsWith<Nip46Timeout> { signers.requireSigner().sign(unsigned) }

        assertFalse(signers.signetReachable.value, "a quiet Signet must not read as reachable")
        assertTrue(signers.signetAwaitingReply.value, "a request went out and nothing came back")
        assertEquals(LoginState.LoggedIn(remote.pubkeyHex), signers.login.value, "and never logs anybody out")

        remote.quiet = false
        signers.requireSigner().sign(unsigned)

        assertTrue(signers.signetReachable.value)
        assertFalse(signers.signetAwaitingReply.value)
    }

    /** My Signet holding a sign until the rider taps Approve, [holdMillis] after it was asked. */
    private class HoldingSigner(private val holdMillis: Long, private val inner: LocalSigner = KeyGen.randomSigner()) :
        dev.forgesworn.skative.protocol.Signer by inner {
        override suspend fun sign(unsigned: UnsignedEvent): dev.forgesworn.skative.protocol.NostrEvent {
            kotlinx.coroutines.delay(holdMillis)
            return inner.sign(unsigned)
        }
    }

    /**
     * 2026-10-03, the first profile after Sign in with Signet: My Signet holds
     * a kind 0 for the rider. Past the answer window the line says so, and
     * the request is still the one whose answer finishes the sign -- it used
     * to be given up, and a reconnect then made it ask again.
     */
    @Test
    fun `a sign held past the answer window reads as waiting, holds off a reconnect, and its late answer still lands`() = runTest {
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val signers = SignerProvider(identity, answerWithinMillis = 30_000)
        val remote = HoldingSigner(holdMillis = 60_000)
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")

        val signed = async { signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1, content = "{}")) }
        advanceTimeBy(29_000)
        assertTrue(signers.signetReachable.value, "still inside the window")
        assertTrue(signers.signetHoldingRequest, "held from the moment it went out, not only past the window")

        advanceTimeBy(2_000)
        assertFalse(signers.signetReachable.value, "past the window the banner shows")
        assertTrue(signers.signetAwaitingReply.value, "as waiting for the rider, not as gone")
        assertTrue(signers.signetHoldingRequest, "and a reconnect leaves this session alone")
        assertFalse(signed.isCompleted, "the request is still out")

        advanceUntilIdle()
        assertEquals(remote.pubkeyHex, signed.await().pubkey, "the held request's own answer finishes it")
        assertTrue(signers.signetReachable.value)
        assertFalse(signers.signetAwaitingReply.value)
        assertFalse(signers.signetHoldingRequest)
    }

    @Test
    fun `a sign answered inside the window never reads as held`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        signers.useSignet(HoldingSigner(holdMillis = 5_000), bunkerUri = "bunker://x?relay=wss://r")

        signers.requireSigner().sign(UnsignedEvent(kind = 0, createdAt = 1))
        advanceUntilIdle()

        assertTrue(signers.signetReachable.value)
        assertFalse(signers.signetAwaitingReply.value)
        assertFalse(signers.signetHoldingRequest)
    }

    /**
     * My Signet as a script: each call takes its own time, then answers or
     * fails the way Nip46Client would. [signCalls] is one per request sent.
     */
    private class ScriptedSigner(
        private val identity: LocalSigner = KeyGen.randomSigner(),
        var signMillis: Long = 0,
        var signFailure: Exception? = null,
        var decryptMillis: Long = 0,
        var decryptFailure: Exception? = null,
    ) : Signer by identity {
        val signCalls = AtomicInteger()

        override suspend fun sign(unsigned: UnsignedEvent): NostrEvent {
            signCalls.incrementAndGet()
            delay(signMillis)
            signFailure?.let { throw it }
            return identity.sign(unsigned)
        }

        override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
            delay(decryptMillis)
            decryptFailure?.let { throw it }
            return "plain"
        }
    }

    private fun kindZero() = UnsignedEvent(kind = 0, createdAt = 1, content = "{}")

    /**
     * The hole in the first guard: a feed decrypt times out at thirty seconds
     * and takes the whole session to "not reachable" while a kind 0 sent ten
     * seconds after it is only twenty seconds old. A resume then would
     * replace the session and orphan the kind 0's approval.
     */
    @Test
    fun `a sign counts as held from the moment it is asked, not from thirty seconds in`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        val remote = ScriptedSigner(
            signMillis = 100_000,
            decryptMillis = 30_000,
            decryptFailure = Nip46Timeout("the signer did not answer 'nip44_decrypt' within 30000ms"),
        )
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val session = signers.requireSigner()

        val decrypt = async { runCatching { session.nip44Decrypt("aa", "bb") } }
        advanceTimeBy(10_000)
        runCurrent()
        val signed = async { session.sign(kindZero()) }
        runCurrent()
        assertTrue(signers.signetHoldingRequest, "a sign that has only just gone out is already one a reconnect would orphan")

        advanceTimeBy(20_001)
        assertTrue(decrypt.isCompleted, "the decrypt has timed out")
        assertFalse(signers.signetReachable.value, "so the session reads as not reachable")
        assertFalse(signed.isCompleted, "while the sign, twenty seconds old, is still out")
        assertTrue(signers.signetHoldingRequest, "and a resume must still leave this session alone")

        advanceUntilIdle()
        assertEquals(remote.pubkeyHex, signed.await().pubkey, "the late answer finishes the one request")
        assertEquals(1, remote.signCalls.get())
        assertTrue(signers.signetReachable.value)
        assertFalse(signers.signetAwaitingReply.value)
        assertFalse(signers.signetHoldingRequest)
        assertEquals(0, signers.signsInFlightTotal)
    }

    @Test
    fun `an answer to another request does not end the waiting cue while a sign is held`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        val remote = ScriptedSigner(signMillis = 100_000)
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val session = signers.requireSigner()

        val signed = async { session.sign(kindZero()) }
        advanceTimeBy(40_000)
        assertEquals(SignetLine.WAITING_FOR_APPROVAL, signetLine(signers.signetReachable.value, signers.signetAwaitingReply.value, false))

        // My Signet answers a decrypt on its own, as it does for an app it trusts.
        assertEquals("plain", session.nip44Decrypt("aa", "bb"))

        assertFalse(signers.signetReachable.value, "the kind 0 is still waiting on the rider")
        assertTrue(signers.signetAwaitingReply.value)
        assertEquals(SignetLine.WAITING_FOR_APPROVAL, signetLine(signers.signetReachable.value, signers.signetAwaitingReply.value, false))
        assertTrue(signers.signetHoldingRequest)

        advanceUntilIdle()
        signed.await()
        assertTrue(signers.signetReachable.value, "the sign's own answer does end it")
        assertFalse(signers.signetAwaitingReply.value)
    }

    @Test
    fun `a held sign that runs out its wait nudges one reconnect, with nothing held by then`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        val remote = ScriptedSigner(
            signMillis = Nip46Client.APPROVAL_TIMEOUT_MS,
            signFailure = Nip46Timeout("the signer did not answer 'sign_event' within 180000ms"),
        )
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val nudges = AtomicInteger()
        var heldWhenNudged: Boolean? = null
        signers.onHeldSignTimeout = {
            nudges.incrementAndGet()
            heldWhenNudged = signers.signetHoldingRequest
        }

        val signed = async { runCatching { signers.requireSigner().sign(kindZero()) } }
        advanceTimeBy(179_000)
        assertTrue(signers.signetHoldingRequest)
        assertEquals(1, signers.signsInFlightTotal)
        assertEquals(0, nudges.get(), "nothing is nudged while the sign is still out")

        advanceUntilIdle()
        assertTrue(signed.await().exceptionOrNull() is Nip46Timeout)
        assertEquals(1, nudges.get(), "one nudge for the one timeout")
        assertEquals(false, heldWhenNudged, "and by then the sign no longer holds the session, so the reconnect can run")
        assertEquals(0, signers.signsInFlightTotal)
        assertFalse(signers.signetHoldingRequest)
        assertFalse(signers.signetReachable.value)
        assertTrue(signers.signetAwaitingReply.value)
    }

    @Test
    fun `silence that was never a held sign nudges nothing, and a cancelled sign counts out`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        val remote = ScriptedSigner(
            signFailure = Nip46Timeout("quiet"),
            decryptFailure = Nip46Timeout("quiet"),
        )
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val nudges = AtomicInteger()
        signers.onHeldSignTimeout = { nudges.incrementAndGet() }

        assertFailsWith<Nip46Timeout> { signers.requireSigner().sign(kindZero()) }
        assertFailsWith<Nip46Timeout> { signers.requireSigner().nip44Decrypt("aa", "bb") }
        assertEquals(0, nudges.get(), "a timeout inside the answer window, or on a decrypt, is not a held sign running out")

        signers.attachSession(remote)
        remote.signFailure = null
        remote.signMillis = 100_000
        val held = launch { signers.requireSigner().sign(kindZero()) }
        advanceTimeBy(40_000)
        assertEquals(1, signers.signsInFlightTotal)
        held.cancel()
        runCurrent()
        assertEquals(0, signers.signsInFlightTotal)
        assertFalse(signers.signetHoldingRequest)
        assertEquals(0, nudges.get(), "cancelled is not timed out")
    }

    /**
     * End to end through the send queue: the first publish after sign-in is a
     * kind 0 My Signet holds. A feed decrypt times out first, and the app is
     * resumed three times while the sign waits. One request goes out, its
     * late answer finishes the job, and the job is done exactly once.
     */
    @Test
    fun `a held queued kind 0 is asked once and its late answer finishes the job once`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()), answerWithinMillis = 30_000)
        val remote = ScriptedSigner(
            signMillis = 100_000,
            decryptMillis = 3_000,
            decryptFailure = Nip46Timeout("the signer did not answer 'nip44_decrypt' within 30000ms"),
        )
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val coordinator = SignetPairingCoordinator(
            scope = backgroundScope,
            signers = signers,
            transportFactory = { error("a reconnect was started; the held sign's session must be left alone") },
        )
        val store = FakeOutboxStore().apply {
            save(
                OutboxJob(
                    id = "job-1", type = OutboxJobType.PUBLISH_PROFILE, claimId = null, payload = "{}",
                    state = OutboxState.PENDING, attempts = 0, lastError = null, progress = 0,
                    createdAt = 1, updatedAt = 1, pubkey = TEST_PUBKEY,
                ),
            )
        }
        val completions = AtomicInteger()
        val processor = OutboxProcessor(
            store = store,
            activePubkey = { TEST_PUBKEY },
            signerReachable = { signers.signetReachable.value },
        ) { _, _ ->
            signers.requireSigner().sign(kindZero())
            completions.incrementAndGet()
        }

        val feed = async { runCatching { signers.requireSigner().nip44Decrypt("aa", "bb") } }
        val run = async { processor.runPending() }
        for (resumeAt in listOf(4_000L, 31_000L, 90_000L)) {
            advanceTimeBy(resumeAt - currentTime)
            coordinator.reconnect()
            assertFalse(coordinator.reconnecting.value, "resume at $resumeAt ms must not replace the session")
        }
        assertTrue(feed.isCompleted)
        advanceUntilIdle()

        assertEquals(1, run.await(), "the job completed")
        assertEquals(OutboxState.DONE, store.jobs.getValue("job-1").state)
        assertEquals(1, remote.signCalls.get(), "one request, never a second id")
        assertEquals(1, completions.get())
        assertEquals(0, store.jobs.getValue("job-1").attempts)
        assertTrue(signers.signetReachable.value)
    }

    @Test
    fun `a Reject is an answer, so the line goes from waiting to signing without ever saying not answering`() = runTest(UnconfinedTestDispatcher()) {
        val (signers, _) = provider()
        val remote = QuietSigner()
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val unsigned = UnsignedEvent(kind = 1, createdAt = 1)

        // Every line the Identity screen would draw, in order, as the two flags move.
        val lines = mutableListOf<SignetLine>()
        val watcher = launch {
            combine(signers.signetReachable, signers.signetAwaitingReply) { reachable, awaiting ->
                signetLine(reachable, awaiting, reconnecting = false)
            }.collect { lines += it }
        }

        remote.quiet = true
        assertFailsWith<Nip46Timeout> { signers.requireSigner().sign(unsigned) }
        assertEquals(SignetLine.WAITING_FOR_APPROVAL, lines.last(), "unanswered: waiting for the rider")

        remote.quiet = false
        remote.refusing = true
        assertFailsWith<Nip46Refused> { signers.requireSigner().sign(unsigned) }
        watcher.cancel()

        assertTrue(signers.signetReachable.value, "a refusal came from My Signet, so it is there")
        assertFalse(signers.signetAwaitingReply.value)
        assertEquals(SignetLine.SIGNING, lines.last())
        assertFalse(SignetLine.NOT_ANSWERING in lines, "never 'isn't answering' at any point: $lines")
    }

    @Test
    fun `a session that never sent anything is not awaiting a reply, and a reattach clears it`() = runTest {
        val (signers, _) = provider()
        val remote = QuietSigner()
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        assertFalse(signers.signetAwaitingReply.value)

        remote.quiet = true
        assertFailsWith<Nip46Timeout> { signers.requireSigner().sign(UnsignedEvent(kind = 1, createdAt = 1)) }
        assertTrue(signers.signetAwaitingReply.value)

        signers.attachSession(remote)
        assertFalse(signers.signetAwaitingReply.value, "a fresh session is asking again, not waiting on the old request")
        signers.disconnect()
        assertFalse(signers.signetAwaitingReply.value)
    }

    @Test
    fun `a replaced session going quiet says nothing about the one that replaced it`() = runTest {
        val (signers, _) = provider()
        val remote = QuietSigner()
        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        val old = signers.requireSigner()
        signers.attachSession(remote)

        remote.quiet = true
        assertFailsWith<Nip46Timeout> { old.sign(UnsignedEvent(kind = 1, createdAt = 1)) }

        assertTrue(signers.signetReachable.value)
    }

    @Test
    fun `log out forgets the pairing and keeps everything else on the phone`() {
        val kv = FakeKeyValueStore()
        val (signers, identity) = provider(kv)
        val transport = signers.transportPubkey
        signers.useSignet(KeyGen.randomSigner(), bunkerUri = "bunker://x?relay=wss://r")
        identity.setProfile(displayName = "Rider", nip05 = null)

        signers.disconnect()

        assertEquals(LoginState.LoggedOut, signers.login.value)
        assertNull(signers.activePubkey.value)
        assertFalse(signers.signetReachable.value)
        assertFailsWith<NotLoggedIn> { signers.requireSigner() }
        val reloaded = IdentityStore(kv, FakeKeyVault())
        assertNull(reloaded.signetConnection.value)
        assertEquals("Rider", reloaded.profile.value.displayName)
        assertEquals(transport, reloaded.transportSigner().pubkeyHex, "the transport key is not the login")
    }

    @Test
    fun `a collector sees logging in and out without resubscribing`() = runTest {
        val (signers, _) = provider()
        val collected = mutableListOf<String?>()
        val job = launch { signers.activePubkey.toList(collected) }
        advanceUntilIdle()
        val remote = KeyGen.randomSigner()

        signers.useSignet(remote, bunkerUri = "bunker://x?relay=wss://r")
        advanceUntilIdle()
        signers.disconnect()
        advanceUntilIdle()

        assertEquals(listOf(null, remote.pubkeyHex, null), collected)
        job.cancel()
    }
}
