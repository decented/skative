package dev.forgesworn.skative.net

import kotlin.test.Test
import kotlin.test.assertEquals

class RelayUrlTest {

    @Test fun `the host is read from a relay URL`() {
        assertEquals("relay.trotters.cc", RelayPool.relayHost("wss://relay.trotters.cc"))
        assertEquals("nos.lol", RelayPool.relayHost("wss://nos.lol/"))
        assertEquals("relay.example", RelayPool.relayHost("wss://relay.example:7777/path?x=1"))
        assertEquals("relay.example", RelayPool.relayHost("wss://user:pw@relay.example/"))
        assertEquals("[::1]", RelayPool.relayHost("ws://[::1]:7777"))
    }

    @Test fun `a URL with no scheme still yields its host`() {
        assertEquals("relay.example", RelayPool.relayHost("relay.example/x"))
    }

    @Test fun `a trailing slash or a different case in scheme and host is the same relay`() {
        val expected = "wss://relay.trotters.cc"
        assertEquals(expected, RelayPool.normaliseRelayUrl("wss://relay.trotters.cc/"))
        assertEquals(expected, RelayPool.normaliseRelayUrl("WSS://Relay.Trotters.CC"))
        assertEquals(expected, RelayPool.normaliseRelayUrl("  wss://relay.trotters.cc//  "))
    }

    @Test fun `a path keeps its case and loses only its trailing slash`() {
        assertEquals("wss://relay.example/Inbox", RelayPool.normaliseRelayUrl("WSS://RELAY.example/Inbox/"))
        assertEquals("wss://relay.example:7777", RelayPool.normaliseRelayUrl("wss://Relay.Example:7777/"))
    }

    @Test fun `a URL with no scheme is only trimmed and lowercased`() {
        assertEquals("relay.example", RelayPool.normaliseRelayUrl("Relay.Example/"))
    }

    @Test fun `normalising twice changes nothing more`() {
        val once = RelayPool.normaliseRelayUrl("WSS://Relay.Example/Path/")
        assertEquals(once, RelayPool.normaliseRelayUrl(once))
    }
}
