package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip05Test {

    private val bobKey = "b0635d6a9851d3aed0cd6c495b282167acf761729078d975fc341b22650b07b9"
    private val aliceKey = "b0635d6a9851d3aed0cd6c495b282167acf761729078d975fc341b22650b07ff"

    private val document = """
        {
          "names": { "bob": "$bobKey", "_": "$aliceKey" },
          "relays": { "$bobKey": ["wss://relay.example.com", "wss://relay2.example.com"] }
        }
    """.trimIndent()

    @Test
    fun `an identifier parses into name and domain`() {
        val parsed = Nip05.parse("bob@example.com")
        assertEquals(Nip05Address("bob", "example.com"), parsed)
        assertEquals("bob@example.com", parsed!!.display())
    }

    @Test
    fun `a bare domain is the root identifier and displays as the domain`() {
        val parsed = Nip05.parse("example.com")
        assertEquals(Nip05Address("_", "example.com"), parsed)
        assertEquals("example.com", parsed!!.display())
        assertEquals(parsed, Nip05.parse("_@example.com"))
    }

    @Test
    fun `the well-known url is the one NIP-05 specifies`() {
        assertEquals(
            "https://example.com/.well-known/nostr.json?name=bob",
            Nip05.wellKnownUrl("bob@example.com"),
        )
        assertEquals(
            "https://example.com/.well-known/nostr.json?name=_",
            Nip05.wellKnownUrl("example.com"),
        )
    }

    @Test
    fun `case and surrounding space are forgiven`() {
        assertEquals(Nip05Address("bob", "example.com"), Nip05.parse("  Bob@Example.COM  "))
    }

    @Test
    fun `malformed identifiers parse to null`() {
        listOf(
            "",
            "   ",
            "@example.com",
            "bob@",
            "bob@localhost",
            "bob@exam ple.com",
            "bob bob@example.com",
            "bob@@example.com",
            "bob@-example.com",
            "bob@example-.com",
            "b".repeat(400) + "@example.com",
        ).forEach { assertNull(Nip05.parse(it), "expected null for '$it'") }
    }

    @Test
    fun `the document yields the pubkey for a name`() {
        assertEquals(bobKey, Nip05.pubkeyFrom(document, "bob"))
        assertEquals(aliceKey, Nip05.pubkeyFrom(document, "_"))
        assertEquals(bobKey, Nip05.pubkeyFor("bob@example.com", document))
        assertEquals(aliceKey, Nip05.pubkeyFor("example.com", document))
    }

    @Test
    fun `a name the document does not answer yields null`() {
        assertNull(Nip05.pubkeyFrom(document, "carol"))
        assertNull(Nip05.pubkeyFor("carol@example.com", document))
    }

    @Test
    fun `name lookup ignores case`() {
        assertEquals(bobKey, Nip05.pubkeyFrom("""{"names":{"Bob":"$bobKey"}}""", "bob"))
    }

    @Test
    fun `a document that answers with anything but hex is refused`() {
        listOf(
            """{"names":{"bob":"npub1qqqqq"}}""",
            """{"names":{"bob":"${bobKey.dropLast(1)}"}}""",
            """{"names":{"bob":""}}""",
            """{"names":{"bob":123}}""",
            """{"names":[]}""",
            """{}""",
            "not json",
            "",
        ).forEach { assertNull(Nip05.pubkeyFrom(it, "bob"), "expected null for $it") }
    }

    @Test
    fun `relay hints come back when present and are empty when not`() {
        assertEquals(
            listOf("wss://relay.example.com", "wss://relay2.example.com"),
            Nip05.relaysFor(document, bobKey),
        )
        assertEquals(emptyList(), Nip05.relaysFor(document, aliceKey))
        assertEquals(emptyList(), Nip05.relaysFor("""{"names":{}}""", bobKey))
        assertEquals(emptyList(), Nip05.relaysFor("not json", bobKey))
    }

    @Test
    fun `an oversized document is refused before it is parsed`() {
        val huge = """{"names":{"bob":"$bobKey"},"pad":"${"x".repeat(1_100_000)}"}"""
        assertNull(Nip05.pubkeyFrom(huge, "bob"))
        assertTrue(Nip05.relaysFor(huge, bobKey).isEmpty())
    }
}
