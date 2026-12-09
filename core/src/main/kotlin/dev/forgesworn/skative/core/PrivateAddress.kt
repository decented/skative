package dev.forgesworn.skative.core

import java.net.Inet6Address
import java.net.InetAddress

/**
 * Whether an address is somewhere the rider's own network lives, not the
 * internet (docs/plans/2026-10-05-paste-a-link-event.md, "Fetching").
 *
 * Pasting `http://192.168.1.1/` into Add event must not make the phone read
 * the router, so the fetch refuses any host that *resolves* to one of these --
 * checked after DNS, because a name is only a name and `printer.example` can
 * point at `10.0.0.5` as easily as a literal can.
 */
object PrivateAddress {

    /** True for anything the app must not fetch: private, loopback, link-local, unspecified, multicast or reserved. */
    fun isPrivate(address: InetAddress): Boolean {
        val bytes = address.address
        if (address is Inet6Address || bytes.size == 16) return isPrivateV6(bytes)
        return isPrivateV4(bytes)
    }

    /** The addresses a host resolves to, if every one of them is public; null when there are none or any is not. */
    fun publicAddresses(host: String, resolver: (String) -> List<InetAddress>): List<InetAddress>? {
        val addresses = runCatching { resolver(host) }.getOrNull().orEmpty()
        if (addresses.isEmpty() || addresses.any { isPrivate(it) }) return null
        return addresses
    }

    /** [publicAddresses] as a yes or no. `localhost` and its kin resolve to loopback, so they fall out of this too. */
    fun isPublicHost(host: String, resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): Boolean =
        publicAddresses(host, resolver) != null

    private fun isPrivateV4(b: ByteArray): Boolean {
        val a = b[0].toInt() and 0xFF
        val c = b[1].toInt() and 0xFF
        return when {
            a == 0 -> true // "this network", including 0.0.0.0
            a == 10 -> true
            a == 127 -> true
            a == 100 && c in 64..127 -> true // carrier-grade NAT, shared address space
            a == 169 && c == 254 -> true
            a == 172 && c in 16..31 -> true
            a == 192 && c == 168 -> true
            a == 192 && c == 0 && (b[2].toInt() and 0xFF) in 0..2 -> true // 192.0.0.0/24 and 192.0.2.0/24
            a == 198 && c in 18..19 -> true // benchmarking
            a == 198 && c == 51 && (b[2].toInt() and 0xFF) == 100 -> true // 198.51.100.0/24, documentation
            a == 203 && c == 0 && (b[2].toInt() and 0xFF) == 113 -> true // 203.0.113.0/24, documentation
            a >= 224 -> true // multicast and reserved
            else -> false
        }
    }

    private fun isPrivateV6(b: ByteArray): Boolean {
        if (b.size != 16) return true
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        // ::ffff:a.b.c.d is an IPv4 address in an IPv6 coat.
        val mapped = b.take(10).all { it.toInt() == 0 } && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
        if (mapped) return isPrivateV4(b.copyOfRange(12, 16))
        // 64:ff9b::/96 (NAT64) and 2002::/16 (6to4) carry an IPv4 address: on a
        // DNS64 network a name with only a 192.168.x A record is synthesised
        // into the first, and it is still the router.
        if (first == 0x00 && second == 0x64 && (b[2].toInt() and 0xFF) == 0xFF && (b[3].toInt() and 0xFF) == 0x9B &&
            b.copyOfRange(4, 12).all { it.toInt() == 0 }
        ) {
            return isPrivateV4(b.copyOfRange(12, 16))
        }
        if (first == 0x20 && second == 0x02) return isPrivateV4(b.copyOfRange(2, 6))
        // ::1 and :: (and the deprecated IPv4-compatible ::a.b.c.d, which nothing public uses).
        if (b.take(12).all { it.toInt() == 0 }) return true
        return when {
            (first and 0xFE) == 0xFC -> true // fc00::/7, unique local
            first == 0xFE && (second and 0xC0) == 0x80 -> true // fe80::/10, link-local
            first == 0xFE && (second and 0xC0) == 0xC0 -> true // fec0::/10, deprecated site-local
            first == 0xFF -> true // multicast
            else -> false
        }
    }
}
