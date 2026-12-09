package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.PoolQueryResult
import dev.forgesworn.skative.net.PoolSubscription
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.SignetDependantStatus.Stage
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import dev.forgesworn.skative.protocol.IdentityKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reading My Signet's word about this device, against a fake relay and a real
 * pair of keys.
 *
 * The encryption is real -- a guardian key and this device's transport key,
 * NIP-44 both ways -- because the whole question is whether a record that is
 * *not* ours to read is treated as silence rather than as permission, and a
 * mocked decrypt could not answer that.
 */
class SignetStatusSyncTest {

    private class FakeRelays(var events: List<NostrEvent> = emptyList()) : StatusRelays {
        var filters: List<Filter> = emptyList()
        var subscribed = 0
        var closed = 0
        override var connected: Boolean = true

        /** Whether a relay finished answering. False is a relay that connected and never sent its EOSE. */
        var answered: Boolean = true

        /** Whether every relay answered; false with [answered] true is one relay of several. */
        var complete: Boolean = true

        override suspend fun query(filters: List<Filter>): List<NostrEvent> {
            this.filters = filters
            return events
        }

        override suspend fun queryResult(filters: List<Filter>): PoolQueryResult {
            this.filters = filters
            // A relay that timed out keeps what it had sent so far, which is nothing here.
            return PoolQueryResult(events = if (answered) events else emptyList(), complete = answered && complete, answered = answered)
        }

        override suspend fun subscribe(
            filters: List<Filter>,
            onEvent: (NostrEvent) -> Unit,
        ): PoolSubscription {
            this.filters = filters
            subscribed++
            events.forEach(onEvent)
            return object : PoolSubscription {
                override val id: String = "fake"

                override suspend fun close() {
                    closed++
                }
            }
        }
    }

    private class FakeCache : DependantStatusCache {
        var status: SignetDependantStatus.Status? = null
        var token: String? = null
        var writes = 0
        var binding: String? = null

        override suspend fun readStatus() = CachedDependantStatus(binding, status?.stage, status?.createdAt ?: 0, status?.eventId)
        override suspend fun bindStatus(binding: String?) {
            if (this.binding != binding) status = null
            this.binding = binding
        }

        override suspend fun setDependantStatus(status: SignetDependantStatus.Status?, rawToken: String?) {
            this.status = status
            this.token = rawToken
            writes++
        }
    }

    private val guardian: LocalSigner = KeyGen.randomSigner()

    private fun adultSigners(): SignerProvider = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(guardian, "bunker://adult", guardian.pubkeyHex)
    }

    @Test
    fun `a dependant endpoint never becomes adult because its first status record is missing`() = runTest {
        val provider = signers()
        val sync = SignetStatusSync(provider, FakeRelays(), FakeCache())
        sync.refreshOnce()
        assertTrue(sync.attemptFinished())
        assertEquals(SignetStatusSync.Policy(), sync.policy.first())
    }

    @Test
    fun `only an answered empty query opens an adult pairing, and a new pairing closes immediately`() = runTest {
        val provider = adultSigners()
        val relays = FakeRelays().apply { answered = false }
        val sync = SignetStatusSync(provider, relays, FakeCache(), adultInferenceOpensGates = true)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        sync.refreshOnce()
        assertTrue(!sync.policy.first().unmanaged)
        relays.answered = true
        sync.refreshOnce()
        assertEquals(SignetStatusSync.Policy(stage = null, unmanaged = true, likelyAdult = true), sync.policy.first())
        provider.useSignet(KeyGen.randomSigner(), "bunker://second", guardian.pubkeyHex)
        assertEquals(SignetStatusSync.Policy(), sync.policy.first(), "the old rider's answer never grants the new rider permission")
    }

    @Test
    fun `one relay's empty answer of several does not make a rider likely adult`() = runTest {
        val provider = adultSigners()
        val relays = FakeRelays().apply { complete = false }
        val sync = SignetStatusSync(provider, relays, FakeCache(), adultInferenceOpensGates = true)
        sync.refreshOnce()
        assertTrue(!sync.policy.first().likelyAdult)
        relays.complete = true
        sync.refreshOnce()
        assertTrue(sync.policy.first().likelyAdult)
    }

    @Test
    fun `a late guardian record closes an adult answer and survives an empty query after restart`() = runTest {
        val provider = adultSigners()
        val relays = FakeRelays()
        val cache = FakeCache()
        val sync = SignetStatusSync(provider, relays, cache, adultInferenceOpensGates = true)
        sync.refreshOnce()
        assertTrue(sync.policy.first().unmanaged)
        sync.ingest(statusEvent(guardian, provider.transportPubkey, "request-approve"), provider.transportSigner)
        assertEquals(Stage.REQUEST_APPROVE, sync.policy.first().stage)
        assertTrue(!sync.policy.first().unmanaged)
        val restarted = SignetStatusSync(provider, relays, cache, adultInferenceOpensGates = true)
        restarted.refreshOnce()
        assertEquals(Stage.REQUEST_APPROVE, restarted.policy.first().stage)
        assertTrue(!restarted.policy.first().unmanaged)
    }

    @Test
    fun `an unreadable addressed guardian record stays closed even if a later query is empty`() = runTest {
        val provider = adultSigners()
        val cache = FakeCache()
        val relays = FakeRelays().apply { events = listOf(statusEvent(guardian, provider.transportPubkey, "full-autonomy", version = 99)) }
        val sync = SignetStatusSync(provider, relays, cache)
        sync.refreshOnce()
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        relays.events = emptyList()
        SignetStatusSync(provider, relays, cache).also {
            it.refreshOnce()
            assertEquals(Stage.UNKNOWN, it.policy.first().stage)
            assertTrue(!it.policy.first().unmanaged)
        }
    }

    @Test
    fun `an unbound old dependant cache migrates closed rather than becoming an adult`() = runTest {
        val provider = adultSigners()
        val cache = FakeCache().apply {
            status = SignetDependantStatus.parse(statusEvent(guardian, provider.transportPubkey, "full-control"), provider.transportSigner, guardian.pubkeyHex)
        }
        val sync = SignetStatusSync(provider, FakeRelays(), cache)
        sync.refreshOnce()
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        assertTrue(!sync.policy.first().unmanaged)
    }

    @Test
    fun `a newer unreadable guardian record closes cached full autonomy and prevents older permission replay`() = runTest {
        val provider = signers()
        val cache = FakeCache()
        val relays = FakeRelays()
        val sync = SignetStatusSync(provider, relays, cache)
        sync.refreshOnce()
        val old = statusEvent(guardian, provider.transportPubkey, "full-autonomy", createdAt = 100)
        sync.ingest(old, provider.transportSigner)
        assertEquals(Stage.FULL_AUTONOMY, sync.policy.first().stage)
        sync.ingest(statusEvent(guardian, provider.transportPubkey, "full-autonomy", createdAt = 200, version = 99), provider.transportSigner)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        val restarted = SignetStatusSync(provider, relays, cache)
        restarted.refreshOnce()
        restarted.ingest(old, provider.transportSigner)
        assertEquals(Stage.UNKNOWN, restarted.policy.first().stage)
        assertTrue(!restarted.policy.first().unmanaged)
    }

    /**
     * A provider already paired to [guardian] over NIP-46.
     *
     * Every rule under test is about a *Signet* identity, and since the
     * guardian's endpoint key is now what a status record is pinned to, a
     * provider that has never paired can no longer read one at all.
     */
    private fun signers(endpoint: LocalSigner? = guardian): SignerProvider =
        SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also { provider ->
            endpoint?.let { provider.useSignet(KeyGen.randomSigner(), "bunker://test", it.pubkeyHex) }
        }

    private suspend fun statusEvent(
        author: LocalSigner,
        transportPubkey: String,
        stage: String,
        createdAt: Long = 1_700_000_000,
        version: Int = SignetDependantStatus.SCHEMA_VERSION,
        guardianName: String? = "Mum",
    ): NostrEvent {
        val payload = buildString {
            append("""{"v":$version,"stage":"$stage","updatedAt":${createdAt - 5}""")
            guardianName?.let { append(""","guardianName":"$it"""") }
            append("}")
        }
        return author.sign(
            UnsignedEvent(
                kind = SignetDependantStatus.KIND,
                createdAt = createdAt,
                tags = listOf(
                    listOf("d", SignetDependantStatus.D_TAG),
                    listOf("p", transportPubkey),
                ),
                content = author.nip44Encrypt(transportPubkey, payload),
            ),
        )
    }

    @Test
    fun `the filter asks for this device's record, by d and by p`() {
        val signers = signers()
        val sync = SignetStatusSync(signers, FakeRelays(), FakeCache())
        val filter = sync.filter()
        assertEquals(listOf(SignetDependantStatus.KIND), filter.kinds)
        assertEquals(listOf(SignetDependantStatus.D_TAG), filter.tags["d"])
        assertEquals(listOf(signers.transportPubkey), filter.tags["p"])
        assertEquals(listOf(guardian.pubkeyHex), filter.authors)
    }

    @Test
    fun `the transport pubkey survives a restart, or a guardian could never address it twice`() {
        val kv = FakeKeyValueStore()
        val first = SignerProvider(IdentityStore(kv, FakeKeyVault())).transportPubkey
        val second = SignerProvider(IdentityStore(kv, FakeKeyVault())).transportPubkey
        assertEquals(first, second)
    }

    @Test
    fun `the transport key is not the rider's identity key`() {
        val signers = signers()
        assertTrue(signers.transportPubkey != signers.activePubkey.value)
    }

    @Test
    fun `an attempt has finished only once a read was answered, with or without a record`() = runTest {
        val signers = signers()
        val relays = FakeRelays()
        val sync = SignetStatusSync(signers, relays, FakeCache())
        assertTrue(!sync.attemptFinished(), "nothing asked yet")

        // No relay to ask is not an answer.
        relays.connected = false
        assertTrue(!sync.ensureAttempted())
        assertTrue(!sync.attemptFinished())

        // An adult's attempt finishes with no record at all, and that counts.
        relays.connected = true
        assertTrue(sync.ensureAttempted())
        assertTrue(sync.attemptFinished())

        // A new pairing is a new sign-in: not yet attempted.
        signers.useSignet(KeyGen.randomSigner(), "bunker://other", KeyGen.randomSigner().pubkeyHex)
        assertTrue(!sync.attemptFinished())
        assertTrue(sync.ensureAttempted())
    }

    @Test
    fun `signing out and straight back into the same pairing needs a fresh answer`() = runTest {
        val provider = adultSigners()
        val relays = FakeRelays()
        val sync = SignetStatusSync(provider, relays, FakeCache())
        assertTrue(sync.ensureAttempted())

        provider.disconnect()
        provider.useSignet(guardian, "bunker://adult", guardian.pubkeyHex)
        relays.answered = false
        assertFalse(sync.attemptFinished())
        assertFalse(sync.ensureAttempted())
        assertTrue(sync.isDependantNow())
    }

    @Test
    fun `a queued subscription record stays with the rider who opened the subscription`() = runTest {
        val provider = signers()
        val relays = FakeRelays(listOf(statusEvent(guardian, provider.transportPubkey, "full-autonomy")))
        val cache = FakeCache()
        val sync = SignetStatusSync(provider, relays, cache)
        sync.start(backgroundScope)
        provider.useSignet(KeyGen.randomSigner(), "bunker://sibling", guardian.pubkeyHex)
        testScheduler.runCurrent()
        assertNull(cache.status)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
    }

    @Test
    fun `a query no relay answered is not an attempt, and a late answer settles it`() = runTest {
        val signers = signers()
        val relays = FakeRelays().apply { answered = false }
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, relays, cache)

        // A relay is up, but it never sent its EOSE: the empty result is silence, not "no record".
        assertTrue(!sync.ensureAttempted())
        assertTrue(!sync.attemptFinished())
        assertTrue(!sync.ensureAttempted(), "and asking again while it is still silent is still not an answer")

        // A relay answers with a dependant's record.
        relays.answered = true
        relays.events = listOf(statusEvent(guardian, signers.transportPubkey, "full-control"))
        assertTrue(sync.ensureAttempted())
        assertTrue(sync.attemptFinished())
        assertEquals(Stage.FULL_CONTROL, cache.status?.stage)
    }

    @Test
    fun `a record from the guardian is decrypted and cached`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)
        val event = statusEvent(guardian, signers.transportPubkey, "full-autonomy")

        val status = sync.ingest(event, signers.transportSigner)

        assertEquals(Stage.FULL_AUTONOMY, status?.stage)
        assertEquals(Stage.FULL_AUTONOMY, cache.status?.stage)
        assertEquals("full-autonomy", cache.token)
        assertEquals("Mum", cache.status?.guardianName)
    }

    @Test
    fun `a record addressed to somebody else changes nothing`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)
        val other = KeyGen.randomSigner()

        assertNull(sync.ingest(statusEvent(guardian, other.pubkeyHex, "full-autonomy"), signers.transportSigner))
        assertEquals(0, cache.writes)
    }

    @Test
    fun `a record we cannot decrypt is silence, not permission`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)
        // Addressed to us, but encrypted to somebody else's conversation.
        val stranger = KeyGen.randomSigner()
        val decoy = guardian.sign(
            UnsignedEvent(
                kind = SignetDependantStatus.KIND,
                createdAt = 1_700_000_000,
                tags = listOf(
                    listOf("d", SignetDependantStatus.D_TAG),
                    listOf("p", signers.transportPubkey),
                ),
                content = guardian.nip44Encrypt(stranger.pubkeyHex, """{"v":1,"stage":"full-autonomy","updatedAt":1}"""),
            ),
        )

        assertNull(sync.ingest(decoy, signers.transportSigner))
        assertEquals(Stage.UNKNOWN, cache.status?.stage)
        assertTrue(!sync.policy.first().unmanaged)
    }

    @Test
    fun `a stage this build does not know is cached as unknown, with its token kept`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)

        val status = sync.ingest(
            statusEvent(guardian, signers.transportPubkey, "supervised-weekends"),
            signers.transportSigner,
        )

        assertEquals(Stage.UNKNOWN, status?.stage)
        // The token is kept exactly as the guardian published it. This build
        // cannot act on it, but the next one may, and a cache that wrote
        // UNKNOWN's empty token would have destroyed the guardian's answer.
        assertEquals("supervised-weekends", cache.token)
    }

    @Test
    fun `an older copy off a slow relay cannot walk over a newer stage`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)

        sync.ingest(
            statusEvent(guardian, signers.transportPubkey, "full-control", createdAt = 1_700_000_100),
            signers.transportSigner,
        )
        val stale = sync.ingest(
            statusEvent(guardian, signers.transportPubkey, "full-autonomy", createdAt = 1_700_000_000),
            signers.transportSigner,
        )

        assertNull(stale)
        assertEquals(Stage.FULL_CONTROL, cache.status?.stage)
    }

    @Test
    fun `the newest of several copies is the one believed`() = runTest {
        val signers = signers()
        val old = statusEvent(guardian, signers.transportPubkey, "full-control", createdAt = 1_700_000_000)
        val new = statusEvent(guardian, signers.transportPubkey, "full-autonomy", createdAt = 1_700_000_500)
        assertEquals(new.id, SignetStatusSync.newest(listOf(old, new, old))?.id)
    }

    @Test
    fun `a payload from an unreadable schema leaves the guardian stage unknown`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)

        assertNull(
            sync.ingest(
                statusEvent(guardian, signers.transportPubkey, "full-autonomy", version = 99),
                signers.transportSigner,
            ),
        )
        assertEquals(Stage.UNKNOWN, cache.status?.stage)
    }


    @Test
    fun `a record from anybody but the paired guardian changes nothing`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)
        val impostor = KeyGen.randomSigner()

        // Correctly addressed, correctly encrypted, wrong author. Anybody who
        // learns this device's transport pubkey can write one of these.
        val event = statusEvent(impostor, signers.transportPubkey, "full-autonomy")

        assertNull(sync.ingest(event, signers.transportSigner))
        assertEquals(0, cache.writes)
    }

    @Test
    fun `a pairing with no guardian key is managed, never open`() = runTest {
        // A nostrconnect:// handshake need not report the bunker's endpoint
        // key. With nothing to pin an author to, there is no stage that could
        // be believed -- so the identity is managed with an unknown stage,
        // which is closed, rather than left looking like a free local key.
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        signers.useSignet(KeyGen.randomSigner(), "bunker://no-endpoint", endpointPubkey = null)
        val cache = FakeCache()
        val relays = FakeRelays()
        val sync = SignetStatusSync(signers, relays, cache)

        sync.start(backgroundScope)

        assertEquals(0, relays.subscribed, "nothing on that relay could be trusted, so nothing is asked for")
        assertEquals(Stage.UNKNOWN, cache.status?.stage)
        assertNull(
            sync.ingest(
                statusEvent(guardian, signers.transportPubkey, "full-autonomy"),
                signers.transportSigner,
            ),
        )
    }

    @Test
    fun `re-pairing to another guardian forgets the last one's stage`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val relays = FakeRelays()
        val sync = SignetStatusSync(signers, relays, cache)

        sync.start(backgroundScope)
        sync.ingest(
            statusEvent(guardian, signers.transportPubkey, "full-autonomy", createdAt = 1_700_000_900),
            signers.transportSigner,
        )
        assertEquals(Stage.FULL_AUTONOMY, cache.status?.stage)

        val newGuardian = KeyGen.randomSigner()
        signers.useSignet(KeyGen.randomSigner(), "bunker://second", newGuardian.pubkeyHex)
        sync.start(backgroundScope)

        assertNull(cache.status, "a stage belongs to the guardian who set it, not to the app")
        assertEquals(2, relays.subscribed, "the new pairing needs its own subscription")
        // And the high-water mark went with it: the new guardian's first
        // record is older than the old guardian's last, and must still land.
        val fresh = sync.ingest(
            statusEvent(newGuardian, signers.transportPubkey, "full-control", createdAt = 1_700_000_100),
            signers.transportSigner,
        )
        assertEquals(Stage.FULL_CONTROL, fresh?.stage)
    }

    @Test
    fun `switching rider on the same pairing forgets the stage too`() = runTest {
        val signers = signers()
        val cache = FakeCache()
        val sync = SignetStatusSync(signers, FakeRelays(), cache)

        sync.start(backgroundScope)
        sync.ingest(statusEvent(guardian, signers.transportPubkey, "full-autonomy"), signers.transportSigner)
        assertEquals(Stage.FULL_AUTONOMY, cache.status?.stage)

        // Same bunker, different rider key: a sibling's stage is not this
        // rider's, and the endpoint key alone would not have noticed.
        signers.useSignet(KeyGen.randomSigner(), "bunker://test", guardian.pubkeyHex)
        sync.start(backgroundScope)

        assertNull(cache.status)
    }

    /**
     * Three relays deliver the same replaceable record within a few
     * milliseconds of each other, and a guardian's tightening is exactly the
     * record that must survive the collision.
     *
     * Ingest used to be a `scope.launch` per event, which made the high-water
     * mark a check-then-set with a gap in the middle: both records read the old
     * mark, both passed, and whichever finished second won. The loser here is
     * the *permissive* stage, so the race resolved in the one direction it must
     * never resolve by accident.
     */
    @Test
    fun `two relays delivering at once cannot let the older, looser record win`() = runTest {
        val signers = signers()
        val looser = statusEvent(guardian, signers.transportPubkey, "full-autonomy", createdAt = 1_700_000_100)
        val tighter = statusEvent(guardian, signers.transportPubkey, "full-control", createdAt = 1_700_000_900)

        repeat(50) {
            val cache = FakeCache()
            val sync = SignetStatusSync(signers, FakeRelays(), cache)
            // The order the two arrive in is the relays' business, not ours;
            // whichever wins the lock, the newer record has to be the one
            // believed at the end.
            listOf(
                async(Dispatchers.Default) { sync.ingest(tighter, signers.transportSigner) },
                async(Dispatchers.Default) { sync.ingest(looser, signers.transportSigner) },
            ).awaitAll()
            assertEquals(Stage.FULL_CONTROL, cache.status?.stage, "the guardian's newer word is the one that stands")
        }
    }

    @Test
    fun `a logged-out phone subscribes to nothing and forgets whatever was cached`() = runTest {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val cache = FakeCache()
        val relays = FakeRelays()
        val sync = SignetStatusSync(signers, relays, cache)

        sync.start(backgroundScope)
        sync.refreshOnce()

        assertEquals(0, relays.subscribed)
        assertNull(cache.status)
        assertTrue(cache.writes > 0, "logging out must clear the cache, not leave it")
    }

    // --- the child defaults fail closed (decisions v0.2 §57) ---

    @Test
    fun `the child defaults apply to every stage short of full autonomy, and to no stage at all`() {
        for (stage in Stage.entries) {
            assertEquals(stage != Stage.FULL_AUTONOMY, SignetStatusSync.Policy(stage = stage).dependant, "$stage")
        }
        assertTrue(SignetStatusSync.Policy(stage = null).dependant, "no record read is not an adult")
        assertFalse(SignetStatusSync.Policy(stage = null, likelyAdult = true).dependant)
        assertTrue(
            SignetStatusSync.Policy(stage = Stage.FULL_CONTROL, likelyAdult = true).dependant,
            "a guardian's stage outranks the inference",
        )
    }

    @Test
    fun `a newer unreadable record keeps a known dependant on the child defaults, across a restart`() = runTest {
        val child = childPairedTo(guardian)
        val cache = StatusTestCache()
        val relays = StatusTestRelays()
        val sync = SignetStatusSync(child, relays, cache)
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 100), child.transportSigner)
        assertTrue(sync.dependant.first())

        // The guardian's next record is one this build cannot read: the stage becomes UNKNOWN, still a dependant.
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 200, version = 99), child.transportSigner)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        assertTrue(sync.dependant.first())
        assertTrue(sync.isDependantNow())

        val restarted = SignetStatusSync(child, relays, cache)
        restarted.refreshOnce()
        assertTrue(restarted.isDependantNow())
    }

    @Test
    fun `a child with no record, an unknown stage or no endpoint key is a dependant`() = runTest {
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        assertTrue(sync.isDependantNow(), "before anything is read")
        sync.refreshOnce()
        assertTrue(sync.attemptFinished())
        assertTrue(sync.isDependantNow(), "an answered empty read on a child's separate endpoint")

        sync.ingest(guardianStatus(guardian, child.transportPubkey, "supervised-weekends"), child.transportSigner)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
        assertTrue(sync.isDependantNow(), "a token this build does not know")

        val unpinned = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
            it.useSignet(KeyGen.randomSigner(), "bunker://no-endpoint", endpointPubkey = null)
        }
        val noKey = SignetStatusSync(unpinned, StatusTestRelays(), StatusTestCache())
        noKey.refreshOnce()
        assertTrue(noKey.isDependantNow())
    }

    @Test
    fun `logged out there is nobody to put on the child defaults`() = runTest {
        val sync = SignetStatusSync(SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())), StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        assertFalse(sync.isDependantNow())
    }

    @Test
    fun `with the switch off a likely adult gets adult filter defaults but every outward gate stays closed`() = runTest {
        val persona = selfSigningPersona()
        val sync = SignetStatusSync(persona, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()

        assertEquals(SignetStatusSync.Policy(stage = null, unmanaged = false, likelyAdult = true), sync.policy.first())
        assertFalse(sync.isDependantNow(), "the U18 filter and report privacy treat them as an adult")

        val gate = FeedGateway(flowOf(IdentityKind.SIGNET), MutableStateFlow(true), sync.policy)
        assertFalse(gate.publicSharing.first())
        assertFalse(gate.rsvpPublishing.first())
        assertFalse(gate.coachContact.first())
        assertFalse(gate.access.first().isOpen, "the Everyone feed stays closed")
    }

    @Test
    fun `with the switch on the same likely adult opens the gates`() = runTest {
        val persona = selfSigningPersona()
        val sync = SignetStatusSync(persona, StatusTestRelays(), StatusTestCache(), adultInferenceOpensGates = true)
        sync.refreshOnce()
        val gate = FeedGateway(flowOf(IdentityKind.SIGNET), MutableStateFlow(true), sync.policy)
        assertTrue(gate.publicSharing.first())
        assertTrue(gate.access.first().isOpen)
        assertFalse(sync.isDependantNow())
    }

    @Test
    fun `full autonomy is not a dependant and still opens the gates with the switch off`() = runTest {
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy"), child.transportSigner)

        assertFalse(sync.isDependantNow())
        val gate = FeedGateway(flowOf(IdentityKind.SIGNET), MutableStateFlow(true), sync.policy)
        assertTrue(gate.publicSharing.first())
        assertTrue(gate.rsvpPublishing.first())
        assertTrue(gate.coachContact.first())
        assertTrue(gate.access.first().isOpen)
    }

    // --- an unanswered first read is retried ---

    @Test
    fun `an unanswered first read is retried with backoff until a later answer settles it`() = runTest {
        val persona = selfSigningPersona()
        val relays = StatusTestRelays().apply { answered = false }
        val sync = SignetStatusSync(persona, relays, StatusTestCache())
        sync.start(backgroundScope)
        sync.refreshOnce()
        assertEquals(1, relays.queries)
        assertTrue(sync.isDependantNow(), "not read yet: child defaults")

        advanceTimeBy(SignetStatusSync.RETRY_FIRST_MS + 1)
        assertEquals(2, relays.queries, "asked again after the first wait")
        advanceTimeBy(2 * SignetStatusSync.RETRY_FIRST_MS + 1)
        assertEquals(3, relays.queries, "and again after twice that")

        relays.answered = true
        advanceTimeBy(4 * SignetStatusSync.RETRY_FIRST_MS + 1)
        assertEquals(4, relays.queries)
        assertTrue(sync.attemptFinished())
        assertTrue(sync.policy.first().likelyAdult)
        assertFalse(sync.isDependantNow())

        advanceTimeBy(10 * SignetStatusSync.RETRY_CAP_MS)
        assertEquals(4, relays.queries, "nothing more once a read has finished")
    }

    @Test
    fun `the retry stops when the pairing changes`() = runTest {
        val persona = selfSigningPersona()
        val relays = StatusTestRelays().apply { answered = false }
        val sync = SignetStatusSync(persona, relays, StatusTestCache())
        sync.start(backgroundScope)
        sync.refreshOnce()
        advanceTimeBy(SignetStatusSync.RETRY_FIRST_MS + 1)
        assertEquals(2, relays.queries)

        persona.useSignet(KeyGen.randomSigner(), "bunker://other", guardian.pubkeyHex)
        advanceTimeBy(10 * SignetStatusSync.RETRY_CAP_MS)
        assertEquals(2, relays.queries, "the old pairing's retry asks nothing for the new one")
    }

    @Test
    fun `stopping cancels the retry`() = runTest {
        val persona = selfSigningPersona()
        val relays = StatusTestRelays().apply { answered = false }
        val sync = SignetStatusSync(persona, relays, StatusTestCache())
        sync.start(backgroundScope)
        sync.stop()
        advanceTimeBy(10 * SignetStatusSync.RETRY_CAP_MS)
        assertEquals(0, relays.queries)
    }

    // --- created_at: the high-water mark ---

    @Test
    fun `a newer record applies whatever its date, and an older one is ignored`() = runTest {
        val now = 1_800_000_000L
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = now), child.transportSigner)
        // Dated in the future, it is accepted like any other: the known cost of a guardian phone with a fast clock.
        val ahead = guardianStatus(guardian, child.transportPubkey, "request-approve", createdAt = now + 86_400)
        assertEquals(Stage.REQUEST_APPROVE, sync.ingest(ahead, child.transportSigner)?.stage)
        assertNull(sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = now + 60), child.transportSigner))
        assertEquals(Stage.REQUEST_APPROVE, sync.policy.first().stage)
    }

    @Test
    fun `the mark survives a restart and still refuses an older permissive replay`() = runTest {
        val now = 1_800_000_000L
        val child = childPairedTo(guardian)
        val cache = StatusTestCache()
        val mark = guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = now)
        SignetStatusSync(child, StatusTestRelays(), cache).also {
            it.refreshOnce()
            it.ingest(mark, child.transportSigner)
        }

        val old = guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = now - 10)
        val restarted = SignetStatusSync(child, StatusTestRelays(listOf(old)), cache)
        restarted.refreshOnce()
        assertEquals(Stage.FULL_CONTROL, restarted.policy.first().stage)
        assertNull(restarted.ingest(old, child.transportSigner))
        assertEquals(mark.id.lowercase(), cache.status?.eventId)
        assertTrue(restarted.isDependantNow())
    }

    @Test
    fun `a same-second pair ends on the tighter stage in either arrival order, and across a restart`() = runTest {
        val child = childPairedTo(guardian)
        val looser = guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = 1_700_000_000)
        val tighter = guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 1_700_000_000)

        for (order in listOf(listOf(looser, tighter), listOf(tighter, looser))) {
            val cache = StatusTestCache()
            val sync = SignetStatusSync(child, StatusTestRelays(), cache)
            sync.refreshOnce()
            order.forEach { sync.ingest(it, child.transportSigner) }
            assertEquals(Stage.FULL_CONTROL, sync.policy.first().stage, "order ${order.map { it.id.take(6) }}")
            assertEquals(tighter.id.lowercase(), cache.status?.eventId)
        }

        // Across a restart the held stage comes back from the cache, and the looser copy still loses.
        val cache = StatusTestCache()
        SignetStatusSync(child, StatusTestRelays(), cache).also {
            it.refreshOnce()
            it.ingest(tighter, child.transportSigner)
        }
        val restarted = SignetStatusSync(child, StatusTestRelays(listOf(looser)), cache)
        restarted.refreshOnce()
        assertNull(restarted.ingest(looser, child.transportSigner))
        assertEquals(Stage.FULL_CONTROL, restarted.policy.first().stage)
    }

    @Test
    fun `an unreadable record in the same second replaces a readable looser one, but not an equally tight one`() = runTest {
        val child = childPairedTo(guardian)
        val sync = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = 1_700_000_000), child.transportSigner)
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = 1_700_000_000, version = 99), child.transportSigner)
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)

        val held = SignetStatusSync(child, StatusTestRelays(), StatusTestCache())
        held.refreshOnce()
        held.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 1_700_000_000), child.transportSigner)
        held.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 1_700_000_000, version = 99), child.transportSigner)
        assertEquals(Stage.FULL_CONTROL, held.policy.first().stage, "the same rank keeps what is held")
    }

    @Test
    fun `an upper-cased replay of the mark's own record is ignored`() = runTest {
        val child = childPairedTo(guardian)
        val cache = StatusTestCache()
        val sync = SignetStatusSync(child, StatusTestRelays(), cache)
        sync.refreshOnce()
        val record = guardianStatus(guardian, child.transportPubkey, "full-control")
        sync.ingest(record.copy(id = record.id.uppercase()), child.transportSigner)
        assertEquals(record.id.lowercase(), cache.status?.eventId, "stored in lower case")
        cache.status = null
        assertNull(sync.ingest(record, child.transportSigner))
        assertNull(sync.ingest(record.copy(id = record.id.uppercase()), child.transportSigner))
        assertNull(cache.status, "neither copy was written again")
    }

    @Test
    fun `a failed save closes the stage, an older looser record cannot pass it, and a re-delivery then applies`() = runTest {
        val child = childPairedTo(guardian)
        val cache = StatusTestCache()
        val sync = SignetStatusSync(child, StatusTestRelays(), cache)
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "request-approve", createdAt = 1_700_000_000), child.transportSigner)

        val tighter = guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 1_700_000_200)
        cache.failWrites = true
        assertTrue(runCatching { sync.ingest(tighter, child.transportSigner) }.isFailure)
        // Not saved, so not believed either way: closed, and the mark has moved past it.
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)

        cache.failWrites = false
        // A stale relay's record from between the two: newer than what is on disk, older than what was accepted.
        val staleLooser = guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = 1_700_000_100)
        assertNull(sync.ingest(staleLooser, child.transportSigner))
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)

        assertEquals(Stage.FULL_CONTROL, sync.ingest(tighter, child.transportSigner)?.stage)
        assertEquals(Stage.FULL_CONTROL, sync.policy.first().stage)
        assertEquals(tighter.id.lowercase(), cache.status?.eventId)
    }

    @Test
    fun `a tightening whose save failed still holds the mark against an older looser one`() = runTest {
        val child = childPairedTo(guardian)
        val cache = StatusTestCache()
        val sync = SignetStatusSync(child, StatusTestRelays(), cache)
        sync.refreshOnce()
        sync.ingest(guardianStatus(guardian, child.transportPubkey, "request-approve", createdAt = 1_700_000_000), child.transportSigner)

        cache.failWrites = true
        runCatching { sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 1_700_000_200), child.transportSigner) }
        cache.failWrites = false

        assertNull(sync.ingest(guardianStatus(guardian, child.transportPubkey, "full-autonomy", createdAt = 1_700_000_150), child.transportSigner))
        assertEquals(Stage.UNKNOWN, sync.policy.first().stage)
    }
}
