package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip59Test {

    private val alice = KeyGen.randomSigner()
    private val bob = KeyGen.randomSigner()
    private val mallory = KeyGen.randomSigner()

    private val rumor = UnsignedEvent(
        kind = 30580,
        createdAt = 1_700_000_000,
        tags = listOf(listOf("d", "claim-1"), listOf("trick", "kickflip")),
        content = "landed it",
    )

    @Test
    fun `a wrap round trips and names its sender`() = runTest {
        val wrap = Nip59.wrap(rumor, alice, bob.pubkeyHex)

        assertEquals(Nip59.WRAP_KIND, wrap.kind)
        assertEquals(bob.pubkeyHex, Nip59.recipientOf(wrap))
        assertTrue(wrap.verify())
        // The wrap is signed by neither party: that is the point of it.
        assertNotEquals(alice.pubkeyHex, wrap.pubkey)
        assertNotEquals(bob.pubkeyHex, wrap.pubkey)

        val (opened, sender) = Nip59.unwrap(wrap, bob)
        assertEquals(rumor, opened)
        assertEquals(alice.pubkeyHex, sender)
    }

    @Test
    fun `nobody but the recipient can open a wrap`() = runTest {
        val wrap = Nip59.wrap(rumor, alice, bob.pubkeyHex)
        assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap, mallory) }
        assertNull(Nip59.unwrapOrNull(wrap, mallory))
        // Not even the sender, who no longer holds the ephemeral key.
        assertNull(Nip59.unwrapOrNull(wrap, alice))
    }

    @Test
    fun `the wrap carries nothing of the rumor in the clear`() = runTest {
        val wrap = Nip59.wrap(rumor, alice, bob.pubkeyHex)
        assertTrue(!wrap.content.contains("kickflip"))
        assertTrue(!wrap.content.contains("claim-1"))
        assertTrue(!wrap.toCompactJson().contains(alice.pubkeyHex))
        assertEquals(listOf(listOf("p", bob.pubkeyHex)), wrap.tags)
    }

    @Test
    fun `seal and wrap are backdated independently and the rumor is not`() = runTest {
        val now = 1_700_000_000L
        val wrap = Nip59.wrap(rumor, alice, bob.pubkeyHex, nowSeconds = now)

        assertTrue(wrap.createdAt <= now)
        assertTrue(wrap.createdAt >= now - Nip59.BACKDATE_WINDOW_SECONDS)

        val sealJson = bob.nip44Decrypt(wrap.pubkey, wrap.content)
        val seal = NostrEvent.fromJson(Json.parseToJsonElement(sealJson).jsonObject)
        assertEquals(Nip59.SEAL_KIND, seal.kind)
        assertEquals(alice.pubkeyHex, seal.pubkey)
        assertEquals(emptyList(), seal.tags)
        assertTrue(seal.createdAt <= now)
        assertTrue(seal.createdAt >= now - Nip59.BACKDATE_WINDOW_SECONDS)

        val (opened, _) = Nip59.unwrap(wrap, bob)
        assertEquals(1_700_000_000, opened.createdAt)
    }

    @Test
    fun `backdating actually varies across wraps`() = runTest {
        val stamps = List(24) { Nip59.wrap(rumor, alice, bob.pubkeyHex, nowSeconds = 1_700_000_000).createdAt }
        assertTrue(stamps.toSet().size > 1, "every wrap was stamped identically")
    }

    @Test
    fun `a rumor re-sealed by someone who did not write it is rejected`() = runTest {
        // Mallory takes Alice's rumor and seals it herself, trying to make Bob
        // believe Alice sent it to him.
        val forgedRumorJson = rumor.toRumorJson(alice.pubkeyHex).toString()
        val sealContent = mallory.nip44Encrypt(bob.pubkeyHex, forgedRumorJson)
        val seal = mallory.sign(UnsignedEvent(kind = Nip59.SEAL_KIND, createdAt = 1_700_000_000, content = sealContent))
        val ephemeral = KeyGen.randomSigner()
        val wrap = ephemeral.sign(
            UnsignedEvent(
                kind = Nip59.WRAP_KIND,
                createdAt = 1_700_000_000,
                tags = listOf(listOf("p", bob.pubkeyHex)),
                content = ephemeral.nip44Encrypt(bob.pubkeyHex, seal.toCompactJson()),
            ),
        )

        val failure = assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap, bob) }
        assertTrue(failure.message!!.contains("author"))
    }

    @Test
    fun `a seal carrying tags is rejected`() = runTest {
        val sealContent = alice.nip44Encrypt(bob.pubkeyHex, rumor.toRumorJson(alice.pubkeyHex).toString())
        val seal = alice.sign(
            UnsignedEvent(
                kind = Nip59.SEAL_KIND,
                createdAt = 1_700_000_000,
                tags = listOf(listOf("p", bob.pubkeyHex)),
                content = sealContent,
            ),
        )
        val ephemeral = KeyGen.randomSigner()
        val wrap = ephemeral.sign(
            UnsignedEvent(
                kind = Nip59.WRAP_KIND,
                createdAt = 1_700_000_000,
                tags = listOf(listOf("p", bob.pubkeyHex)),
                content = ephemeral.nip44Encrypt(bob.pubkeyHex, seal.toCompactJson()),
            ),
        )
        assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap, bob) }
    }

    @Test
    fun `a tampered wrap is rejected`() = runTest {
        val wrap = Nip59.wrap(rumor, alice, bob.pubkeyHex)
        assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap.copy(createdAt = wrap.createdAt + 1), bob) }
        assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap.copy(kind = 1), bob) }
    }

    @Test
    fun `a wrap whose content is not an event is rejected`() = runTest {
        val ephemeral = KeyGen.randomSigner()
        val wrap = ephemeral.sign(
            UnsignedEvent(
                kind = Nip59.WRAP_KIND,
                createdAt = 1_700_000_000,
                tags = listOf(listOf("p", bob.pubkeyHex)),
                content = ephemeral.nip44Encrypt(bob.pubkeyHex, "just a string"),
            ),
        )
        assertFailsWith<Nip59Exception> { Nip59.unwrap(wrap, bob) }
    }

    @Test
    fun `a wrap survives a trip through a relay`() = runTest {
        val relay = InMemoryRelay()
        val sender = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }
        val recipientClient = RelayClient(relay.newTransport(), backgroundScope).also { it.connect() }

        val received = mutableListOf<NostrEvent>()
        val eose = kotlinx.coroutines.CompletableDeferred<Unit>()
        recipientClient.subscribe(
            Filter(kinds = listOf(Nip59.WRAP_KIND), tags = mapOf("p" to listOf(bob.pubkeyHex))),
            onEose = { eose.complete(Unit) },
        ) { received.add(it) }
        kotlinx.coroutines.withTimeoutOrNull(1_000) { eose.await() }

        sender.publish(Nip59.wrap(rumor, alice, bob.pubkeyHex))

        assertEquals(1, received.size)
        val (opened, from) = Nip59.unwrap(received.single(), bob)
        assertEquals(rumor, opened)
        assertEquals(alice.pubkeyHex, from)
    }
}
