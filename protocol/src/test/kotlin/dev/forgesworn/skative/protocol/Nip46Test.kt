package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip46Test {

    private val pubkey = "83f3b2ae6aa368e8275397b9c26cf550101d63ebaab900d19dd4a4429f5ad8f5"

    @Test
    fun `bunker uri from the NIP parses`() {
        val parsed = Nip46.parseBunkerUri(
            "bunker://$pubkey?relay=wss%3A%2F%2Frelay.trotters.cc&relay=wss%3A%2F%2Fnos.lol&secret=0s8j2djs",
        )
        assertNotNull(parsed)
        assertEquals(pubkey, parsed.remoteSignerPubkey)
        assertEquals(listOf("wss://relay.trotters.cc", "wss://nos.lol"), parsed.relays)
        assertEquals("0s8j2djs", parsed.secret)
    }

    @Test
    fun `a bunker uri without a secret is still valid`() {
        val parsed = Nip46.parseBunkerUri("bunker://$pubkey?relay=wss://relay.trotters.cc")
        assertNotNull(parsed)
        assertNull(parsed.secret)
    }

    @Test
    fun `bunker uri round trips through its own encoder`() {
        val uri = Nip46.BunkerUri(pubkey, listOf("wss://relay.trotters.cc"), "s3cr3t")
        assertEquals(uri, Nip46.parseBunkerUri(uri.toUri()))
    }

    @Test
    fun `malformed bunker uris return null`() {
        listOf(
            "",
            "bunker://",
            "bunker://not-hex?relay=wss://a",
            "bunker://$pubkey",
            "nostrconnect://$pubkey?relay=wss://a",
            "bunker://$pubkey?relay=",
            "bunker://" + pubkey + "?relay=wss://a&secret=" + "x".repeat(9000),
        ).forEach { assertNull(Nip46.parseBunkerUri(it), "expected null for $it") }
    }

    @Test
    fun `nostrconnect uri from the NIP parses`() {
        val parsed = Nip46.parseNostrConnectUri(
            "nostrconnect://$pubkey?relay=wss%3A%2F%2Frelay1.example.com" +
                "&perms=nip44_encrypt%2Cnip44_decrypt%2Csign_event%3A13%2Csign_event%3A14%2Csign_event%3A1059" +
                "&name=My+Client&secret=0s8j2djs&relay=wss%3A%2F%2Frelay2.example2.com",
        )
        assertNotNull(parsed)
        assertEquals(pubkey, parsed.clientPubkey)
        assertEquals(listOf("wss://relay1.example.com", "wss://relay2.example2.com"), parsed.relays)
        assertEquals("0s8j2djs", parsed.secret)
        assertEquals("My Client", parsed.name)
        assertEquals(
            listOf("nip44_encrypt", "nip44_decrypt", "sign_event:13", "sign_event:14", "sign_event:1059"),
            parsed.perms,
        )
    }

    @Test
    fun `nostrconnect uri built by Skative announces itself and round trips`() {
        val uri = Nip46.NostrConnectUri(
            clientPubkey = pubkey,
            relays = listOf("wss://relay.trotters.cc"),
            secret = "abc12345",
        )
        val text = uri.toUri()
        assertTrue(text.startsWith("nostrconnect://$pubkey?"))
        assertTrue(text.contains("name=Skative"))
        assertTrue(text.contains("sign_event%3A30580"))
        assertEquals(uri, Nip46.parseNostrConnectUri(text))
    }

    @Test
    fun `a nostrconnect uri without a secret is rejected`() {
        assertNull(Nip46.parseNostrConnectUri("nostrconnect://$pubkey?relay=wss://a&name=X"))
    }

    @Test
    fun `request and response envelopes round trip`() {
        val request = Nip46.Request("id1", Nip46.METHOD_SIGN_EVENT, listOf("""{"kind":1}"""))
        assertEquals("""{"id":"id1","method":"sign_event","params":["{\"kind\":1}"]}""", request.encode())
        assertEquals(request, Nip46.parseRequest(request.encode()))

        val ok = Nip46.Response("id1", result = "pong")
        assertEquals("""{"id":"id1","result":"pong"}""", ok.encode())
        assertEquals(ok, Nip46.parseResponse(ok.encode()))

        val error = Nip46.Response("id1", error = "user rejected")
        assertEquals("""{"id":"id1","error":"user rejected"}""", error.encode())
        assertEquals(error, Nip46.parseResponse(error.encode()))
    }

    @Test
    fun `an auth_url response is recognised`() {
        val response = Nip46.parseResponse("""{"id":"1","result":"auth_url","error":"https://signer.example/auth"}""")
        assertNotNull(response)
        assertTrue(response.isAuthChallenge)
        assertEquals("https://signer.example/auth", response.error)
    }

    @Test
    fun `malformed envelopes parse to null`() {
        listOf(
            "",
            "not json",
            "[]",
            """{"method":"ping","params":[]}""",
            """{"id":"1","params":[]}""",
            """{"id":"1","method":"ping"}""",
            """{"id":"1","method":"ping","params":{}}""",
        ).forEach { assertNull(Nip46.parseRequest(it), "expected null for $it") }

        listOf("", "not json", "[]", """{"result":"pong"}""")
            .forEach { assertNull(Nip46.parseResponse(it), "expected null for $it") }
    }

    @Test
    fun `an oversized envelope is refused before it is parsed`() {
        val huge = """{"id":"1","method":"ping","params":["${"x".repeat(300_000)}"]}"""
        assertNull(Nip46.parseRequest(huge))
    }

    @Test
    fun `sign_event params carry the four template fields`() {
        val unsigned = UnsignedEvent(kind = 30580, createdAt = 1_700_000_000, tags = listOf(listOf("d", "x")), content = "c")
        assertEquals("""{"kind":30580,"content":"c","tags":[["d","x"]],"created_at":1700000000}""", Nip46.signEventParam(unsigned))
    }

    @Test
    fun `a signed event that does not verify is refused`() {
        val signer = KeyGen.randomSigner()
        val event = signer.signBlocking(UnsignedEvent(kind = 1, createdAt = 1_700_000_000, content = "real"))
        assertNotNull(Nip46.parseSignedEvent(event.toCompactJson()))
        assertNull(Nip46.parseSignedEvent(event.copy(content = "forged").toCompactJson()))
        assertNull(Nip46.parseSignedEvent("not json"))
    }
}
