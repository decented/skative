package dev.forgesworn.skative.diagnostics

/**
 * Removes known sensitive values from diagnostics, including IP addresses,
 * URL credentials, pairing links, local media URIs and key material.
 *
 * An OkHttp or socket exception message can carry this phone's own address
 * ("failed to connect to relay/203.0.113.9 (port 443) from /192.168.1.7"),
 * and one that echoes a relay URL can carry a `user:pw@` or a `?token=`. A
 * log line a rider pastes into a bug report must carry none of them.
 *
 * Every IPv4 and IPv6 address (bracketed, with a zone, with an IPv4 tail,
 * with or without a `:port` after it, and wherever it sits in the text)
 * becomes `<ip>`. A port after an address is kept: it names nobody. Where
 * the text is ambiguous the scrubber errs towards removing too much. Anything
 * that is not an address -- a clock time, a version number, a hostname -- is
 * left exactly as it was.
 */
object LogScrub {

    private const val PLACEHOLDER = "<ip>"

    /** `user:pw@` and `user@`, with or without a scheme in front. */
    private val USERINFO = Regex("""(?<![^\s/@])[^\s/@:]+:[^\s/@]*@|(?<=://)[^\s/@]*@""")

    private val PRIVATE_URI = Regex("""(?i)(?:bunker|nostrconnect|content|file)://\S+""")

    // A 32-byte hex value could be a public id or a secret. Redact either.
    private val KEY = Regex("""(?i)nsec1[a-z0-9]+|[a-f0-9]{64,}""")

    /** `?token=...` after something that is not a space: a URL's query, not a question. */
    private val QUERY = Regex("""(?<=\S)[?#]\S+""")

    private val BRACKETED = Regex("""\[([0-9A-Fa-f:.]+)(?:%[A-Za-z0-9_.~-]+)?]""")
    private val HEX_RUN = Regex("""[0-9A-Fa-f:.]+(?:%[A-Za-z0-9_.~-]+)?""")
    private val IPV4 = Regex("""(?<![0-9.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?!\.?[0-9])""")

    /** Longer than any address plus a port; a run past this is not worth the search. */
    private const val MAX_RUN = 80

    fun scrub(text: String): String {
        if (text.isEmpty()) return text
        var out = PRIVATE_URI.replace(text, "<uri>")
        out = USERINFO.replace(out, "")
        out = QUERY.replace(out, "")
        out = KEY.replace(out, "<key>")
        out = BRACKETED.replace(out) { m -> if (isIpv6(m.groupValues[1])) PLACEHOLDER else m.value }
        val beforeRuns = out
        out = HEX_RUN.replace(beforeRuns) { m ->
            val first = m.range.first
            scrubRun(m.value, startsAtBoundary = first == 0 || !beforeRuns[first - 1].isLetterOrDigit())
        }
        out = IPV4.replace(out) { m -> if (isIpv4(m.value)) PLACEHOLDER else m.value }
        return out
    }

    /**
     * Replaces every IPv6 address found inside [run], a maximal stretch of hex
     * digits, colons and dots (with a trailing `%zone`). Any stretch between
     * two colons may be an address, so one glued to a word (`ipv6:2001:db8::1`)
     * or followed by a port (`...:a3b4:443`) is still found: the earliest start
     * and the longest end that parse as IPv6 win, and what is left over,
     * a port or a full stop, stays.
     */
    private fun scrubRun(run: String, startsAtBoundary: Boolean): String {
        val zone = run.indexOf('%')
        val base = if (zone >= 0) run.substring(0, zone) else run
        if (base.count { it == ':' } < 2 || base.length > MAX_RUN) return run
        val out = StringBuilder()
        var pos = 0
        while (pos < base.length) {
            var found = false
            for (start in pos until base.length) {
                val allowed = if (start == 0) startsAtBoundary else base[start] == ':' || base[start - 1] == ':'
                if (!allowed) continue
                var end = base.length
                while (end > start) {
                    if (isIpv6(base.substring(start, end))) {
                        out.append(base, pos, start).append(PLACEHOLDER)
                        // The zone belongs to an address that runs to the end of the run.
                        pos = if (end == base.length && zone >= 0) run.length else end
                        found = true
                        break
                    }
                    end--
                }
                if (found) break
            }
            if (!found) break
        }
        if (pos < run.length) out.append(run, pos, run.length)
        return out.toString()
    }

    private fun isIpv4(text: String): Boolean {
        val parts = text.split('.')
        return parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
    }

    private fun isIpv6(text: String): Boolean {
        if (text.count { it == ':' } < 2 || ":::" in text) return false
        // A lone colon at either end is punctuation or a port, not part of the address.
        if ((text.startsWith(":") && !text.startsWith("::")) || (text.endsWith(":") && !text.endsWith("::"))) return false
        var groups = text
        if ('.' in text) {
            // An IPv4 tail stands for the last two groups.
            val tail = text.substringAfterLast(':')
            if (!isIpv4(tail)) return false
            groups = text.substring(0, text.length - tail.length) + "0:0"
        }
        val doubled = groups.windowed(2).count { it == "::" }
        if (doubled > 1) return false
        val parts = groups.split(':')
        val hex = parts.filter { it.isNotEmpty() }
        if (hex.any { it.length > 4 || !it.all(::isHexDigit) }) return false
        return if (doubled == 1) hex.size <= 7 else parts.size == 8 && hex.size == 8
    }

    private fun isHexDigit(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}
