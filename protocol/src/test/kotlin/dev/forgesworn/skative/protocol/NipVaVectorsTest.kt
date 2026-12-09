package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The published NIP-VA vectors from `nostr-attestations`, run against [NipVa].
 *
 * The vector events carry placeholder ids and signatures (`aaaa...`), so the
 * parser is fed the fields directly rather than through [NostrEvent.verify].
 * That is the point of the file: it pins the *tag* semantics, which is what a
 * second implementation gets wrong.
 */
class NipVaVectorsTest {

    private fun vectors(): List<JsonObject> {
        val text = checkNotNull(javaClass.getResourceAsStream("/nip-va-vectors.json")) {
            "nip-va-vectors.json is missing from the test resources"
        }.bufferedReader().readText()
        return Json.parseToJsonElement(text).jsonArray.map { it.jsonObject }
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content

    private fun JsonObject.longOrNull(key: String): Long? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long

    @Test
    fun `every published vector parses to the expected fields`() {
        val all = vectors()
        assertTrue(all.size >= 20, "expected the full vector file, got ${all.size}")

        for (vector in all) {
            val name = vector.getValue("name").jsonPrimitive.content
            val event = vector.getValue("event").jsonObject
            val expected = vector.getValue("expected").jsonObject

            val parsed = NipVa.parse(
                kind = event.getValue("kind").jsonPrimitive.int,
                pubkey = event.getValue("pubkey").jsonPrimitive.content,
                createdAt = event.getValue("created_at").jsonPrimitive.long,
                tags = tagsFromJson(event.getValue("tags").jsonArray),
                content = event.getValue("content").jsonPrimitive.content,
            )
            assertNotNull(parsed, "$name did not parse")

            assertEquals(expected.getValue("kind").jsonPrimitive.int, parsed.kind, "$name kind")
            assertEquals(expected.getValue("type").jsonPrimitive.content, parsed.type, "$name type")
            assertEquals(expected.getValue("pubkey").jsonPrimitive.content, parsed.pubkey, "$name pubkey")
            assertEquals(expected.getValue("createdAt").jsonPrimitive.long, parsed.createdAt, "$name createdAt")
            assertEquals(expected.stringOrNull("identifier"), parsed.identifier, "$name identifier")
            assertEquals(expected.stringOrNull("subject"), parsed.subject, "$name subject")
            assertEquals(expected.stringOrNull("assertionId"), parsed.assertionId, "$name assertionId")
            assertEquals(expected.stringOrNull("assertionAddress"), parsed.assertionAddress, "$name assertionAddress")
            assertEquals(expected.stringOrNull("assertionRelay"), parsed.assertionRelay, "$name assertionRelay")
            assertEquals(expected.stringOrNull("summary"), parsed.summary, "$name summary")
            assertEquals(expected.longOrNull("expiration"), parsed.expiration, "$name expiration")
            assertEquals(expected.longOrNull("validFrom"), parsed.validFrom, "$name validFrom")
            assertEquals(expected.longOrNull("validTo"), parsed.validTo, "$name validTo")
            assertEquals(expected.stringOrNull("request"), parsed.request, "$name request")
            assertEquals(expected.stringOrNull("schema"), parsed.schema, "$name schema")
            assertEquals(expected.longOrNull("occurredAt"), parsed.occurredAt, "$name occurredAt")
            assertEquals(expected.getValue("revoked").jsonPrimitive.boolean, parsed.revoked, "$name revoked")
            assertEquals(expected.stringOrNull("reason"), parsed.reason, "$name reason")
            assertEquals(expected.getValue("content").jsonPrimitive.content, parsed.content, "$name content")

            val valid = vector["valid"]?.jsonPrimitive?.boolean
            if (valid != null) {
                assertEquals(valid, parsed.isValid(), "$name validity")
            }
        }
    }

    @Test
    fun `the reserved type is the one the vectors mark invalid`() {
        val invalid = vectors().filter { it["valid"]?.jsonPrimitive?.boolean == false }
        assertEquals(listOf("reserved-type-assertion-invalid"), invalid.map { it.getValue("name").jsonPrimitive.content })
    }
}
