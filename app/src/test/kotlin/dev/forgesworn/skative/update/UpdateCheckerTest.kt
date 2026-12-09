package dev.forgesworn.skative.update

import dev.forgesworn.skative.protocol.Entropy
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Schnorr
import dev.forgesworn.skative.protocol.release.ReleaseTrust
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val SHA256 = "b4a22dccc0fd7557000eb33b77df2a92b3b193af8731eac219a6905ab8dc61a2"
private const val CERT = "247ec0bdfd8cad802d745af50cd4e05409c99a00258cfddebdaa882643f8be7e"
private const val SIX_HOURS_MILLIS = 6L * 60 * 60 * 1000

/** A fake [ReleaseEventSource] so these tests never touch a real relay. */
private class FakeEventSource(private val result: FetchResult) : ReleaseEventSource {
    var callCount = 0
        private set

    override suspend fun fetch(relays: List<String>, kind: Int, channel: String, authors: List<String>): FetchResult {
        callCount++
        return result
    }
}

/** A fake [UpdateCheckStore] so these tests never touch DataStore/Context. */
private class FakeStore(initial: Long? = null) : UpdateCheckStore {
    var value: Long? = initial
        private set

    override suspend fun lastCheckedAtMillis(): Long? = value
    override suspend fun setLastCheckedAtMillis(value: Long) {
        this.value = value
    }
}

private fun signReleaseEvent(secretKey: ByteArray, versionCode: Int, channel: String = ReleaseTrust.RELEASE_CHANNEL): NostrEvent {
    val tags = listOf(
        listOf("d", channel),
        listOf("version", "0.$versionCode.0"),
        listOf("version_code", versionCode.toString()),
        listOf("x", SHA256),
        listOf("size", "20000000"),
        listOf("cert", CERT),
        listOf("url", "https://blossom.primal.net/$SHA256.apk"),
    )
    return Events.sign(secretKey, ReleaseTrust.RELEASE_KIND, 1_757_000_000L, tags, "release notes")
}

class UpdateCheckerTest {

    private val releaseSecretKey = Entropy.bytes(32)
    private val releasePubkeyHex = Schnorr.publicKeyHex(releaseSecretKey)

    @Test
    fun `starts NotConfigured with a placeholder pubkey and never calls the event source`() = runTest {
        val source = FakeEventSource(FetchResult.NoAnswer)
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 1,
            store = FakeStore(),
            trustedPubkeyHex = "0".repeat(64),
        )

        assertEquals(UpdateState.NotConfigured, checker.state.value)

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(UpdateState.NotConfigured, checker.state.value)
        assertEquals(0, source.callCount)
    }

    @Test
    fun `the shipped trust anchor is a real key, so a build is configured out of the box`() = runTest {
        // The key ceremony ran on 2026-09-08; a build that regressed to the
        // placeholder would say "not configured" on every phone.
        assertTrue(ReleaseTrust.isConfigured)
        val checker = UpdateChecker(
            eventSource = FakeEventSource(FetchResult.NoAnswer),
            currentVersionCode = 1,
            store = FakeStore(),
        )
        assertEquals(UpdateState.Current, checker.state.value)
    }

    @Test
    fun `Behind when the relays answer with a higher version code`() = runTest {
        val event = signReleaseEvent(releaseSecretKey, versionCode = 99)
        val source = FakeEventSource(FetchResult.Answered(listOf(event)))
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = FakeStore(),
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        val state = checker.state.value
        val behind = assertIs<UpdateState.Behind>(state)
        assertEquals(99, behind.release.versionCode)
    }

    @Test
    fun `Current when the relays answer with no newer release`() = runTest {
        val event = signReleaseEvent(releaseSecretKey, versionCode = 3)
        val source = FakeEventSource(FetchResult.Answered(listOf(event)))
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = FakeStore(),
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(UpdateState.Current, checker.state.value)
    }

    @Test
    fun `Current when the relays answer with zero events`() = runTest {
        val source = FakeEventSource(FetchResult.Answered(emptyList()))
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = FakeStore(),
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(UpdateState.Current, checker.state.value)
    }

    @Test
    fun `Unreachable when no relay answers`() = runTest {
        val source = FakeEventSource(FetchResult.NoAnswer)
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = FakeStore(),
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(UpdateState.Unreachable, checker.state.value)
    }

    @Test
    fun `Unreachable when the event source throws`() = runTest {
        val source = object : ReleaseEventSource {
            override suspend fun fetch(relays: List<String>, kind: Int, channel: String, authors: List<String>): FetchResult {
                throw RuntimeException("boom")
            }
        }
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = FakeStore(),
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(UpdateState.Unreachable, checker.state.value)
    }

    @Test
    fun `checkIfDue skips a check made less than six hours ago`() = runTest {
        val store = FakeStore(initial = System.currentTimeMillis() - 1_000)
        val source = FakeEventSource(FetchResult.NoAnswer)
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = store,
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkIfDue(this)
        advanceUntilIdle()

        assertEquals(0, source.callCount)
    }

    @Test
    fun `checkIfDue runs when the last check was over six hours ago`() = runTest {
        val store = FakeStore(initial = System.currentTimeMillis() - SIX_HOURS_MILLIS - 1_000)
        val source = FakeEventSource(FetchResult.NoAnswer)
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = store,
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkIfDue(this)
        advanceUntilIdle()

        assertEquals(1, source.callCount)
    }

    @Test
    fun `checkIfDue runs when never checked before`() = runTest {
        val store = FakeStore(initial = null)
        val source = FakeEventSource(FetchResult.NoAnswer)
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = store,
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkIfDue(this)
        advanceUntilIdle()

        assertEquals(1, source.callCount)
    }

    @Test
    fun `checkNow always runs, bypassing the six hour throttle`() = runTest {
        val store = FakeStore(initial = System.currentTimeMillis())
        val source = FakeEventSource(FetchResult.Answered(emptyList()))
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = store,
            trustedPubkeyHex = releasePubkeyHex,
        )

        checker.checkNow(this)
        advanceUntilIdle()

        assertEquals(1, source.callCount)
    }

    @Test
    fun `a successful answered check records the checked-at timestamp`() = runTest {
        val store = FakeStore()
        val source = FakeEventSource(FetchResult.Answered(emptyList()))
        val checker = UpdateChecker(
            eventSource = source,
            currentVersionCode = 5,
            store = store,
            trustedPubkeyHex = releasePubkeyHex,
        )

        assertEquals(null, store.value)
        checker.checkNow(this)
        advanceUntilIdle()

        assertTrue(store.value != null)
    }
}
