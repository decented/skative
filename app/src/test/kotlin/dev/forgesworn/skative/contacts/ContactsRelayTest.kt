package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.NostrFilter
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ContactsRelayTest {
    @Test fun `unrelated valid signed events cannot bury a projection and invalid signatures are refused`() = runTest {
        val rail = KeyGen.randomSigner(); val outsider = KeyGen.randomSigner()
        val real = rail.sign(UnsignedEvent(30078, 100, listOf(listOf("d", "wanted")), "projection"))
        val unrelated = outsider.sign(UnsignedEvent(30078, 999999, listOf(listOf("d", "wanted")), "unrelated"))
        val wrongTag = rail.sign(UnsignedEvent(30078, 999998, listOf(listOf("d", "other")), "unrelated"))
        val forged = real.copy(createdAt = 999997, content = "forged")
        val requested = mutableListOf<String>()
        var closed = 0
        val pool = ContactsRelayPool(backgroundScope) { url ->
            requested += url
            object : RelayTransport {
                private val incomingFrames = Channel<String>(Channel.UNLIMITED)
                override val incoming = incomingFrames.receiveAsFlow()
                override suspend fun connect() {}
                override suspend fun close() { closed++; incomingFrames.close() }
                override suspend fun send(text: String) {
                    val req = parseClientMessage(text) as? ClientMessage.Req ?: return
                    listOf(unrelated, wrongTag, forged, real).forEach {
                        incomingFrames.send(RelayMessage.Event(req.subscriptionId, it).encode())
                    }
                    incomingFrames.send(RelayMessage.Eose(req.subscriptionId).encode())
                }
            }
        }
        val filter = NostrFilter(kinds = listOf(30078), authors = listOf(rail.pubkeyHex), tags = mapOf("#d" to listOf("wanted")))
        val fetched = pool.io().fetchNewest(filter, listOf("wss://grant.example/"), rail.pubkeyHex)
        assertEquals(real.id, fetched?.id)
        assertEquals(listOf("wss://grant.example/"), requested)
        assertEquals(1, closed)
        assertTrue(filter.copy(authors = listOf(rail.pubkeyHex.take(12))).matchesContact(real))
        assertFalse(filter.copy(since = 101).matchesContact(real))
        assertFalse(filter.copy(until = 99).matchesContact(real))
    }
}
