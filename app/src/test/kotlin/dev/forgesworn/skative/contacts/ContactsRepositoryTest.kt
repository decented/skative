package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.RelayIo
import dev.forgesworn.signet.contacts.json.Json
import dev.forgesworn.signet.contacts.json.JsonObject
import dev.forgesworn.signet.contacts.json.JsonString
import dev.forgesworn.signet.contacts.wire.*
import dev.forgesworn.skative.identity.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ContactsRepositoryTest {
    private val noRelay = object : RelayIo {
        override suspend fun fetchNewest(filter: NostrFilter, relays: List<String>, author: String?) = null
        override suspend fun publish(event: SignedNostrEvent, relays: List<String>) = false
    }
    @Test fun `offline restoration preserves contacts blocks and local labels for only that login`() = runTest {
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        identity.rememberSignet("bunker://x?relay=wss://relay.example", OWNER)
        val signers = SignerProvider(identity)
        val cache = ContactsCache(FakeKeyValueStore(), FakeKeyVault())
        cache.write(OWNER, "pairing", pairing().toJson().stringify())
        cache.write(OWNER, "snapshot", directory().contacts.toJson().stringify())
        cache.write(OWNER, "label:" + KIN, "Local nickname")
        val repo = SignetContactsRepository(signers, cache, noRelay, backgroundScope) { testScheduler.currentTime }
        assertEquals(listOf(BLOCKED), repo.current().contacts.blockedPubkeys)
        assertEquals("Local nickname", repo.current().localLabels[KIN])
        assertEquals(setOf(KIN, KITH), contactsAsFriends(repo.current(), OWNER).map { it.pubkey }.toSet())
        assertFalse(signers.signetReachable.value)
        repo.start(); runCurrent()
        signers.disconnect()
        assertFalse(repo.current().blocksAvailable, "account restoration has not run yet")
        assertTrue(contactsAsFriends(repo.current(), null).isEmpty())
        runCurrent()
        assertNull(repo.current().owner)
    }
    @Test fun `missing snapshot or unreadable approval hides public feed instead of forgetting blocks`() = runTest {
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        identity.rememberSignet("bunker://x?relay=wss://relay.example", OWNER)
        val cache = ContactsCache(FakeKeyValueStore(), FakeKeyVault())
        cache.write(OWNER, "pairing", pairing().toJson().stringify())
        val repo = SignetContactsRepository(SignerProvider(identity), cache, noRelay, backgroundScope) { 0 }
        assertFalse(repo.current().blocksAvailable)
        cache.write(OWNER, "pairing", "{}")
        val bad = SignetContactsRepository(SignerProvider(identity), cache, noRelay, backgroundScope) { 0 }
        assertFalse(bad.current().blocksAvailable)
    }
    @Test fun `Signet invite queue acknowledgement never becomes a friendship`() = runTest {
        val signer = KeyGen.randomSigner(); val rail = KeyGen.randomSigner()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault()); val signers = SignerProvider(identity)
        signers.useSignet(signer, "bunker://x?relay=wss://relay.example")
        val grant = pairing().copy(railPubkey = rail.pubkeyHex)
        val cache = ContactsCache(FakeKeyValueStore(), FakeKeyVault())
        cache.write(signer.pubkeyHex, "pairing", grant.toJson().stringify())
        cache.write(signer.pubkeyHex, "snapshot", ContactsState(GRANT, null, 0, emptyList(), false).toJson().stringify())
        var published: SignedNostrEvent? = null
        val io = object : RelayIo {
            override suspend fun publish(event: SignedNostrEvent, relays: List<String>): Boolean {
                assertTrue(Events.verify(event.toSkative()))
                published = event
                return true
            }
            override suspend fun fetchNewest(filter: NostrFilter, relays: List<String>, author: String?): SignedNostrEvent? {
                val req = published ?: return null
                val body = Json.parse(rail.nip44Decrypt(signer.pubkeyHex, req.content)) as JsonObject
                assertEquals("receive-invite", (body["action"] as JsonString).value)
                val requestId = (body["requestId"] as JsonString).value
                val now = System.currentTimeMillis() / 1000
                val response = """{"v":1,"grantId":"$GRANT","requestId":"$requestId","createdAt":$now,"status":"queued"}"""
                return rail.sign(UnsignedEvent(30078, now, listOf(listOf("d", appInviteTag(GRANT, requestId))), rail.nip44Encrypt(signer.pubkeyHex, response))).toContacts()
            }
        }
        val repo = SignetContactsRepository(signers, cache, io, this) { testScheduler.currentTime }
        repo.receiveInvite(ContactInvite(KIN, "8".repeat(64), listOf("wss://relay.example/")))
        advanceUntilIdle()
        assertNotNull(published)
        assertNull(repo.current().error)
        assertTrue(repo.current().message!!.contains("three words"))
        assertTrue(contactsAsFriends(repo.current(), signer.pubkeyHex).isEmpty())
        assertNull(repo.current().contacts.projection)
    }

    @Test fun `a refresh does not wait behind a decrypt that is waiting for My Signet`() = runTest {
        val owner = KeyGen.randomSigner(); val rail = KeyGen.randomSigner()
        // Every decrypt times out: My Signet has gone quiet.
        val quiet = object : Signer by owner {
            override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String =
                throw Nip46Timeout("the signer did not answer 'nip44_decrypt'")
        }
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        signers.useSignet(quiet, "bunker://x?relay=wss://relay.example")
        val cache = ContactsCache(FakeKeyValueStore(), FakeKeyVault())
        cache.write(owner.pubkeyHex, "pairing", pairing().copy(railPubkey = rail.pubkeyHex).toJson().stringify())
        cache.write(owner.pubkeyHex, "snapshot", ContactsState(GRANT, null, 0, emptyList(), false).toJson().stringify())
        var published: SignedNostrEvent? = null
        val io = object : RelayIo {
            override suspend fun publish(event: SignedNostrEvent, relays: List<String>): Boolean {
                published = event
                return true
            }
            override suspend fun fetchNewest(filter: NostrFilter, relays: List<String>, author: String?): SignedNostrEvent? {
                if (filter == projectionFilter(rail.pubkeyHex, GRANT)) return null
                val req = published ?: return null
                val body = Json.parse(rail.nip44Decrypt(owner.pubkeyHex, req.content)) as JsonObject
                val requestId = (body["requestId"] as JsonString).value
                val now = System.currentTimeMillis() / 1000
                val response = """{"v":1,"grantId":"$GRANT","requestId":"$requestId","createdAt":$now,"status":"queued"}"""
                return rail.sign(UnsignedEvent(30078, now, listOf(listOf("d", appInviteTag(GRANT, requestId))), rail.nip44Encrypt(owner.pubkeyHex, response))).toContacts()
            }
        }
        var waiting = false
        val repo = SignetContactsRepository(
            signers, cache, io, this,
            // Nothing wakes My Signet: the decrypt waits its full minute.
            reconnectSignet = { waiting = true },
        ) { testScheduler.currentTime }
        repo.receiveInvite(ContactInvite(KIN, "8".repeat(64), listOf("wss://relay.example/")))
        runCurrent()
        assertTrue(waiting, "the invite answer's decrypt is waiting for My Signet")
        assertTrue(repo.current().busy)

        val before = testScheduler.currentTime
        repo.refresh()
        assertEquals(before, testScheduler.currentTime, "the refresh ran without waiting out the decrypt")
        assertTrue(repo.current().busy, "and the invite is still waiting")

        advanceUntilIdle()
        assertFalse(repo.current().busy)
        assertNotNull(repo.current().error)
    }

    /**
     * A relay holding My Signet's pairing answer (kind 21237, from a throwaway
     * key, encrypted to the owner) for whatever challenge Skative's pairing
     * link carries at the time it is asked.
     */
    private fun ackRelay(owner: String, granted: List<Capability>, link: () -> String?) = object : RelayIo {
        val ephemeral = KeyGen.randomSigner()
        val rail = KeyGen.randomSigner()
        override suspend fun publish(event: SignedNostrEvent, relays: List<String>) = true
        override suspend fun fetchNewest(filter: NostrFilter, relays: List<String>, author: String?): SignedNostrEvent? {
            if (filter == projectionFilter(rail.pubkeyHex, GRANT)) return projectionEvent(owner)
            if (ACK_KIND !in filter.kinds.orEmpty()) return null
            val challenge = link()?.substringAfter("challenge=")?.substringBefore('&') ?: return null
            val ack = PairingAckV2(GRANT, rail.pubkeyHex, projectionTag(GRANT), proposalTag(GRANT, owner),
                "wss://relay.example/", granted, 21600, challenge)
            val content = ephemeral.nip44Encrypt(owner, buildPairingAckV2(ack))
            val template = ackEventTemplate(ephemeral.pubkeyHex, owner, System.currentTimeMillis() / 1000, content)
            return ephemeral.sign(UnsignedEvent(template.kind, template.createdAt, template.tags, template.content)).toContacts()
        }

        /** The first projection, which My Signet 0.14.0 publishes before it asks for the code. */
        suspend fun projectionEvent(owner: String): SignedNostrEvent {
            val now = System.currentTimeMillis() / 1000
            val body = ContactProjectionV2(GRANT, SignetContactsRepository.REQUESTED, ProjectionFrontier(1, 1, now, "3".repeat(32)),
                now, now + 3600, listOf(contact("4", KIN, ProjectedTier.KIN), contact("5", KITH, ProjectedTier.KITH)))
            val sealed = sealVaultPayload(buildProjection(body), { peer, text -> rail.nip44Encrypt(peer, text) }, owner)!!
            val template = projectionEventTemplate(rail.pubkeyHex, GRANT, now, sealed)
            return rail.sign(UnsignedEvent(template.kind, template.createdAt, template.tags, template.content)).toContacts()
        }
    }

    @Test fun `the code stays on screen when My Signet's first projection arrives before it is typed in`() = runTest {
        val owner = KeyGen.randomSigner()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        signers.useSignet(owner, "bunker://x?relay=wss://relay.example")
        lateinit var repo: SignetContactsRepository
        val io = ackRelay(owner.pubkeyHex, SignetContactsRepository.REQUESTED) { repo.current().pairingLink }
        repo = SignetContactsRepository(signers, ContactsCache(FakeKeyValueStore(), FakeKeyVault()), io, this) { testScheduler.currentTime }
        repo.beginPairing("wss://relay.example")
        advanceUntilIdle()
        val code = repo.current().pairingCode
        assertNotNull(code)

        // Coming back from My Signet refreshes (ContactsPanel's ON_RESUME).
        repo.refresh()
        assertEquals(code, repo.current().pairingCode, "the rider has not typed the code in yet")
        assertNotNull(repo.current().contacts.projection, "the projection itself still loads")

        repo.confirmCodeEntered()
        assertNull(repo.current().pairingCode)
        assertEquals(setOf(KIN, KITH), contactsAsFriends(repo.current(), owner.pubkeyHex).map { it.pubkey }.toSet())
    }

    @Test fun `an approval without the Friends grants says what to tick instead of that My Signet did not answer`() = runTest {
        val owner = KeyGen.randomSigner()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        signers.useSignet(owner, "bunker://x?relay=wss://relay.example")
        lateinit var repo: SignetContactsRepository
        // My Signet ticks only the first box unless the rider ticks more.
        val io = ackRelay(owner.pubkeyHex, listOf(Capability.READ_DIRECTORY)) { repo.current().pairingLink }
        repo = SignetContactsRepository(signers, ContactsCache(FakeKeyValueStore(), FakeKeyVault()), io, this) { testScheduler.currentTime }
        repo.beginPairing("wss://relay.example")
        advanceUntilIdle()
        val error = repo.current().error
        assertNotNull(error)
        assertTrue(error.contains("tick"), "got: $error")
        assertTrue(error.contains("Kin/Kith labels") && error.contains("blocks"), "got: $error")
        assertNull(repo.current().pairingCode)
    }

    @Test fun `a My Signet that goes quiet for a moment still gets the code shown`() = runTest {
        val owner = KeyGen.randomSigner()
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        var decrypts = 0
        // The first decrypt times out, as it did on the OnePlus when a pending
        // approval in My Signet had just marked it unreachable.
        val flaky = object : Signer by owner {
            override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
                decrypts += 1
                if (decrypts == 1) throw Nip46Timeout("the signer did not answer 'nip44_decrypt'")
                return owner.nip44Decrypt(peerPubkey, ciphertext)
            }
        }
        signers.useSignet(flaky, "bunker://x?relay=wss://relay.example")
        var nudges = 0
        lateinit var repo: SignetContactsRepository
        val io = ackRelay(owner.pubkeyHex, SignetContactsRepository.REQUESTED) { repo.current().pairingLink }
        repo = SignetContactsRepository(
            signers, ContactsCache(FakeKeyValueStore(), FakeKeyVault()), io, this,
            reconnectSignet = { nudges += 1; signers.attachSession(flaky) },
        ) { testScheduler.currentTime }
        repo.beginPairing("wss://relay.example")
        advanceUntilIdle()
        assertNull(repo.current().error)
        assertNotNull(repo.current().pairingCode)
        assertEquals(1, nudges)
        assertEquals(2, decrypts)
    }
}
