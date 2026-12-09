package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * NIP-01's canonical serialisation, character by character.
 *
 * The event id is a hash of this string, so a client that escapes one
 * character differently computes a different id for the same event and every
 * signature on it fails. The short forms are the seven NIP-01 lists; every
 * other control character is `\u00XX` in lower-case hex, exactly as
 * `JSON.stringify` writes it; everything else -- `/`, DEL, U+2028 -- goes
 * through verbatim.
 */
class CanonicalEscapingTest {

    private fun contentOf(text: String): String {
        val serialised = Events.canonicalSerialisation("ab", 1, 1, emptyList(), text)
        val prefix = "[0,\"ab\",1,1,[],\""
        check(serialised.startsWith(prefix) && serialised.endsWith("\"]")) { serialised }
        return serialised.removePrefix(prefix).removeSuffix("\"]")
    }

    @Test
    fun `the seven NIP-01 characters use their short forms`() {
        assertEquals("\\n", contentOf("\n"))
        assertEquals("\\\"", contentOf("\""))
        assertEquals("\\\\", contentOf("\\"))
        assertEquals("\\r", contentOf("\r"))
        assertEquals("\\t", contentOf("\t"))
        assertEquals("\\b", contentOf("\b"))
        assertEquals("\\f", contentOf("\u000c"))
    }

    @Test
    fun `every other control character is a lower-case unicode escape`() {
        val short = setOf(0x08, 0x09, 0x0a, 0x0c, 0x0d)
        for (code in 0x00..0x1f) {
            if (code in short) continue
            assertEquals("\\u%04x".format(code), contentOf(code.toChar().toString()), "U+%04X".format(code))
        }
    }

    @Test
    fun `nothing else is escaped`() {
        val verbatim = "/\u007f  é☃🛹<>&'"
        assertEquals(verbatim, contentOf(verbatim))
    }
}
