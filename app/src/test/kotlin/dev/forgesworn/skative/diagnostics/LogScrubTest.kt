package dev.forgesworn.skative.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals

class LogScrubTest {

    @Test fun `redacts key material, private links and fragments`() {
        val key = "a".repeat(64)
        val input = "NSEC1abc $key file:///private/clip.mp4 nostrconnect://signer?secret=test https://example.org/#token"
        assertEquals("<key> <key> <uri> <uri> https://example.org/", LogScrub.scrub(input))
    }

    @Test fun `an IPv4 address becomes a placeholder`() {
        assertEquals("<ip>", LogScrub.scrub("192.168.1.7"))
        assertEquals("Failed to connect to /<ip>:443", LogScrub.scrub("Failed to connect to /10.0.0.5:443"))
    }

    @Test fun `every address in an OkHttp style message is scrubbed`() {
        assertEquals(
            "failed to connect to relay.example/<ip> (port 443) from /<ip> (port 54321) after 10000ms",
            LogScrub.scrub(
                "failed to connect to relay.example/203.0.113.9 (port 443) from /192.168.1.7 (port 54321) after 10000ms",
            ),
        )
    }

    @Test fun `an IPv6 address becomes a placeholder`() {
        assertEquals("<ip>", LogScrub.scrub("2001:db8:85a3:0:0:8a2e:370:7334"))
        assertEquals("<ip>", LogScrub.scrub("2001:db8::1"))
        assertEquals("<ip>", LogScrub.scrub("::1"))
        assertEquals("<ip>", LogScrub.scrub("fe80::1%wlan0"))
        assertEquals("<ip>", LogScrub.scrub("::ffff:192.0.2.1"))
    }

    @Test fun `a bracketed IPv6 address with a port is scrubbed and the port kept`() {
        assertEquals("connect to <ip>:443 failed", LogScrub.scrub("connect to [2001:db8::1]:443 failed"))
        assertEquals("<ip>", LogScrub.scrub("[::1]"))
    }

    @Test fun `an address followed by punctuation is still scrubbed`() {
        assertEquals("Failed to connect to <ip>: timeout", LogScrub.scrub("Failed to connect to 2001:db8::1: timeout"))
        assertEquals("host is <ip>.", LogScrub.scrub("host is 2001:db8::1."))
        assertEquals("(<ip>)", LogScrub.scrub("(10.1.2.3)"))
    }

    @Test fun `nothing else is altered`() {
        for (text in listOf(
            "",
            "relay.trotters.cc",
            "wss://relay.damus.io/",
            "Connection reset",
            "OkHttp 4.12.0",
            "at 12:30:45 the relay said no",
            "1.2.3.4.5",
            "999.1.1.1",
            "version 1.2.3",
            "port:8080 and key:value",
            "CLOSED auth-required: restricted: kind 1059",
            "abcd:ef01",
            "deadbeef",
        )) {
            assertEquals(text, LogScrub.scrub(text), text)
        }
    }

    @Test fun `scrubbing twice changes nothing more`() {
        val once = LogScrub.scrub("from /192.168.1.7 to [2001:db8::1]:443")
        assertEquals(once, LogScrub.scrub(once))
    }

    @Test fun `an unbracketed IPv6 address with a port is scrubbed and the port kept`() {
        assertEquals(
            "Failed to connect to relay.damus.io/<ip>:443",
            LogScrub.scrub("Failed to connect to relay.damus.io/2a00:23c8:1a2b:3c01:4d5e:6f70:8192:a3b4:443"),
        )
        assertEquals(
            "Failed to connect to relay.damus.io/<ip>:443",
            LogScrub.scrub("Failed to connect to relay.damus.io/2606:4700:3030:0:0:0:ac43:a1b2:443"),
        )
        assertEquals("<ip>:5555", LogScrub.scrub("2001:db8:0:0:0:0:0:1:5555"))
    }

    @Test fun `an IPv6 address right after a word and a colon is scrubbed`() {
        assertEquals("ipv6:<ip> end", LogScrub.scrub("ipv6:2001:db8::1 end"))
        assertEquals("addr:<ip>", LogScrub.scrub("addr:fe80::1"))
        assertEquals("peer=<ip>", LogScrub.scrub("peer=2001:db8::1"))
        assertEquals("(<ip>)", LogScrub.scrub("(2001:db8::1)"))
        assertEquals("a/<ip>/b", LogScrub.scrub("a/2001:db8::1/b"))
    }

    @Test fun `credentials in a URL are stripped`() {
        assertEquals("wss://relay.example/path", LogScrub.scrub("wss://user:pw@relay.example/path"))
        assertEquals("wss://relay.example", LogScrub.scrub("wss://token@relay.example"))
        assertEquals("connect to relay.example failed", LogScrub.scrub("connect to user:s3cret@relay.example failed"))
    }

    @Test fun `a query string is stripped`() {
        assertEquals("relay wss://relay.example/ is not connected", LogScrub.scrub("relay wss://relay.example/?token=abc&x=1 is not connected"))
        assertEquals("wss://relay.example/path", LogScrub.scrub("wss://relay.example/path?auth=a:b::c"))
    }

    @Test fun `a question mark that is not a query stays`() {
        assertEquals("Why? Because.", LogScrub.scrub("Why? Because."))
    }

    @Test fun `a credentialed URL with an address loses both`() {
        assertEquals("wss://<ip>:7777/", LogScrub.scrub("wss://u:p@10.0.0.5:7777/?k=v"))
    }
}
