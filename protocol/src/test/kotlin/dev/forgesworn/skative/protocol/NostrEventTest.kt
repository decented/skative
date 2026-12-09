package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NostrEventTest {

    /**
     * A real, relay-published kind-1 event (id, pubkey and sig verbatim; see
     * https://github.com/rust-nostr/nostr, event/mod.rs test fixtures). Real
     * external data, not a self-consistency check against our own signer.
     */
    private val vectorJson =
        NostrEventTest::class.java.getResourceAsStream("/nip01-event-vector.json")!!
            .bufferedReader(Charsets.UTF_8)
            .readText()

    @Test
    fun `computes the correct id for a real relay event`() {
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        val computed = Events.eventId(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
        assertEquals(event.id, computed)
    }

    @Test
    fun `verifies the signature of a real relay event`() {
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        assertTrue(Events.verify(event))
    }

    @Test
    fun `rejects a tampered event`() {
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        val tampered = event.copy(content = event.content + " ")
        assertTrue(!Events.verify(tampered))
    }

    @Test
    fun `an event whose id is spelled in upper case is the same event`() {
        // Hex is compared case-insensitively everywhere else in this layer
        // (Hex.kt); this was the last `==` on it, and it failed a good event.
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        assertTrue(Events.verify(event.copy(id = event.id.uppercase())))
        assertTrue(!Events.verify(event.copy(id = "f".repeat(64))), "and a wrong id is still a wrong id")
    }

    @Test
    fun `parsing lower-cases the id and signature so one event is one row`() {
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        val shouted = event.toJson().toMutableMap().apply {
            put("id", kotlinx.serialization.json.JsonPrimitive(event.id.uppercase()))
            put("sig", kotlinx.serialization.json.JsonPrimitive(event.sig.uppercase()))
        }
        val parsed = NostrEvent.fromJson(kotlinx.serialization.json.JsonObject(shouted))
        assertEquals(event.id, parsed.id)
        assertEquals(event.sig, parsed.sig)
        assertTrue(Events.verify(parsed))
    }

    @Test
    fun `signs and verifies a fresh event round trip`() {
        val secretKey = Entropy.bytes(32)
        val event = Events.sign(
            secretKey = secretKey,
            kind = 1,
            createdAt = 1_700_000_000L,
            tags = listOf(listOf("t", "skative")),
            content = "first clip, landed it",
        )
        assertTrue(Events.verify(event))
        assertEquals(Schnorr.publicKeyHex(secretKey), event.pubkey)
    }

    @Test
    fun `tagValue finds the first matching tag`() {
        val event = NostrEvent.fromJson(Json.parseToJsonElement(vectorJson).jsonObject)
        assertEquals("joininbox", event.tagValue("t"))
        assertEquals("aac07d95089ce6adf08b9156d43c1a4ab594c6130b7dcb12ec199008c5819a2f", event.tagValue("p"))
    }
}
