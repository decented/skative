package dev.forgesworn.skative.core

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the paste-a-link fetch refuses to read: the rider's own network. */
class PrivateAddressTest {

    private fun v4(text: String): InetAddress = InetAddress.getByAddress(text.split('.').map { it.toInt().toByte() }.toByteArray())

    private fun v6(text: String): InetAddress {
        // A literal, so no DNS is involved; getByName on an address literal never resolves.
        return InetAddress.getByName(text)
    }

    @Test
    fun `private ranges are private`() {
        listOf(
            "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254", "192.168.0.1", "192.168.1.254",
            "127.0.0.1", "127.1.2.3", "169.254.169.254", "0.0.0.0", "100.64.0.1", "100.127.255.255",
            "224.0.0.1", "255.255.255.255",
        ).forEach { assertTrue(PrivateAddress.isPrivate(v4(it)), it) }
    }

    @Test
    fun `the edges of the ranges are public`() {
        listOf(
            "172.15.255.255", "172.32.0.1", "192.167.1.1", "192.169.0.1", "11.0.0.1", "9.255.255.255",
            "100.63.255.255", "100.128.0.1", "169.253.1.1", "8.8.8.8", "93.184.216.34", "1.1.1.1", "223.255.255.255",
        ).forEach { assertFalse(PrivateAddress.isPrivate(v4(it)), it) }
    }

    @Test
    fun `ipv6 loopback, unique local and link-local are private`() {
        listOf("::1", "::", "fc00::1", "fd12:3456:789a::1", "fdff:ffff::1", "fe80::1", "febf::1", "fec0::1", "ff02::1")
            .forEach { assertTrue(PrivateAddress.isPrivate(v6(it)), it) }
    }

    @Test
    fun `an ipv4 address in an ipv6 coat is judged as the ipv4 address`() {
        val mappedPrivate = InetAddress.getByAddress(ByteArray(10) + byteArrayOf(-1, -1, 10, 0, 0, 5))
        val mappedPublic = InetAddress.getByAddress(ByteArray(10) + byteArrayOf(-1, -1, 8, 8, 8, 8))
        assertTrue(PrivateAddress.isPrivate(mappedPrivate))
        assertFalse(PrivateAddress.isPrivate(mappedPublic))
        // The same thing at the byte level, in case the JDK keeps the v6 form.
        val v6Form = java.net.Inet6Address.getByAddress(null, ByteArray(10) + byteArrayOf(-1, -1, 127, 0, 0, 1), -1)
        assertTrue(PrivateAddress.isPrivate(v6Form))
    }

    @Test
    fun `documentation, benchmarking and protocol ranges are not the internet`() {
        listOf("192.0.0.1", "192.0.2.7", "198.18.0.1", "198.19.255.255", "198.51.100.9", "203.0.113.200")
            .forEach { assertTrue(PrivateAddress.isPrivate(v4(it)), it) }
        listOf("192.0.3.1", "198.17.255.255", "198.20.0.1", "198.51.101.1", "203.0.114.1")
            .forEach { assertFalse(PrivateAddress.isPrivate(v4(it)), it) }
    }

    @Test
    fun `nat64 and 6to4 are judged by the ipv4 address inside`() {
        // 64:ff9b::c0a8:101 is 192.168.1.1 behind a NAT64 prefix.
        assertTrue(PrivateAddress.isPrivate(v6("64:ff9b::c0a8:101")))
        assertTrue(PrivateAddress.isPrivate(v6("64:ff9b::a00:1")))
        assertFalse(PrivateAddress.isPrivate(v6("64:ff9b::808:808")))
        // 2002:c0a8:101:: is 192.168.1.1 in 6to4.
        assertTrue(PrivateAddress.isPrivate(v6("2002:c0a8:101::1")))
        assertTrue(PrivateAddress.isPrivate(v6("2002:7f00:1::1")))
        assertFalse(PrivateAddress.isPrivate(v6("2002:808:808::1")))
    }

    @Test
    fun `public ipv6 is public`() {
        listOf("2001:4860:4860::8888", "2606:4700:4700::1111", "2a00:1450:4009::65").forEach {
            assertFalse(PrivateAddress.isPrivate(v6(it)), it)
        }
    }

    @Test
    fun `a host is checked after it resolves`() {
        val table = mapOf(
            "event.example" to listOf(v4("93.184.216.34")),
            "printer.example" to listOf(v4("10.0.0.5")),
            "mixed.example" to listOf(v4("93.184.216.34"), v4("192.168.1.1")),
            "localhost" to listOf(v4("127.0.0.1"), v6("::1")),
            "empty.example" to emptyList(),
        )
        val resolver: (String) -> List<InetAddress> = { host -> table[host] ?: throw java.net.UnknownHostException(host) }
        assertTrue(PrivateAddress.isPublicHost("event.example", resolver))
        assertFalse(PrivateAddress.isPublicHost("printer.example", resolver))
        // A name with any private address is refused: rebinding tricks need only one.
        assertFalse(PrivateAddress.isPublicHost("mixed.example", resolver))
        assertFalse(PrivateAddress.isPublicHost("localhost", resolver))
        assertFalse(PrivateAddress.isPublicHost("empty.example", resolver))
        assertFalse(PrivateAddress.isPublicHost("nowhere.example", resolver))
    }

    @Test
    fun `public addresses are handed back for the caller to connect to`() {
        val resolver: (String) -> List<InetAddress> = { listOf(v4("93.184.216.34")) }
        assertEquals(listOf(v4("93.184.216.34")), PrivateAddress.publicAddresses("event.example", resolver))
        assertNull(PrivateAddress.publicAddresses("x", { listOf(v4("10.1.1.1")) }))
        assertNotNull(PrivateAddress.publicAddresses("x", resolver))
    }
}
