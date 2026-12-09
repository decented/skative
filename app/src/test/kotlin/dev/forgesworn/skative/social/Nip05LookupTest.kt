package dev.forgesworn.skative.social

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class Nip05LookupTest {

    private val pubkey = "b0".repeat(32)

    private fun lookup(document: String?, record: MutableList<String> = mutableListOf()) =
        Nip05Lookup { url -> record.add(url); document }

    @Test
    fun `resolves an identifier to the pubkey its domain publishes`() = runBlocking {
        val urls = mutableListOf<String>()
        val result = lookup("""{"names":{"rider":"$pubkey"}}""", urls).resolve("rider@example.com")

        val resolved = assertIs<Nip05Result.Resolved>(result)
        assertEquals(pubkey, resolved.pubkey)
        assertEquals("rider@example.com", resolved.identifier)
        assertEquals("https://example.com/.well-known/nostr.json?name=rider", urls.single())
    }

    @Test
    fun `picks up the relay hints the document publishes for that key`() = runBlocking {
        val document = """{"names":{"rider":"$pubkey"},"relays":{"$pubkey":["wss://one","wss://two"]}}"""
        val result = lookup(document).resolve("rider@example.com")

        assertEquals(listOf("wss://one", "wss://two"), assertIs<Nip05Result.Resolved>(result).relays)
    }

    @Test
    fun `a document that does not name the identifier is not found`(): Unit = runBlocking {
        val result = lookup("""{"names":{"someone-else":"$pubkey"}}""").resolve("rider@example.com")
        assertIs<Nip05Result.NotFound>(result)
    }

    @Test
    fun `a malformed identifier is rejected without a network call`(): Unit = runBlocking {
        val urls = mutableListOf<String>()
        val result = lookup("""{"names":{"rider":"$pubkey"}}""", urls).resolve("not an address")

        assertIs<Nip05Result.Malformed>(result)
        assertEquals(emptyList(), urls)
    }

    @Test
    fun `an unreachable domain is reported as unreachable, not as not found`(): Unit = runBlocking {
        val result = Nip05Lookup { null }.resolve("rider@example.com")
        assertIs<Nip05Result.Unreachable>(result)
    }

    @Test
    fun `a bare domain resolves through the underscore name`() = runBlocking {
        val urls = mutableListOf<String>()
        val result = lookup("""{"names":{"_":"$pubkey"}}""", urls).resolve("example.com")

        assertEquals(pubkey, assertIs<Nip05Result.Resolved>(result).pubkey)
        assertEquals("https://example.com/.well-known/nostr.json?name=_", urls.single())
    }

    @Test
    fun `pinning accepts a first sighting and refuses a changed key`() {
        assertEquals(TofuVerdict.FIRST_USE, Tofu.check(pinnedPubkey = null, resolved = pubkey))
        assertEquals(TofuVerdict.MATCHES, Tofu.check(pinnedPubkey = pubkey, resolved = pubkey))
        assertEquals(TofuVerdict.CHANGED, Tofu.check(pinnedPubkey = "c0".repeat(32), resolved = pubkey))
        assertNull(Tofu.pinnedKeyOrNull(""))
    }
}
