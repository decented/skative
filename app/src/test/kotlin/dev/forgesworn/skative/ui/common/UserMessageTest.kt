package dev.forgesworn.skative.ui.common

import dev.forgesworn.skative.ui.events.withScheme
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a rider is allowed to read when something fails, and what a typed web address becomes. */
class UserMessageTest {

    private val fallback = "Couldn't delete the clip. Try again."

    @Test
    fun `a plain message is kept`() {
        assertEquals("You are logged out.", IllegalStateException("You are logged out.").userMessage(fallback))
    }

    @Test
    fun `no message gets the fallback`() {
        assertEquals(fallback, IllegalStateException().userMessage(fallback))
        assertEquals(fallback, IllegalStateException("   ").userMessage(fallback))
    }

    @Test
    fun `a class name or library text gets the fallback`() {
        assertEquals(fallback, IOException("java.net.SocketTimeoutException: timeout").userMessage(fallback))
        assertEquals(fallback, IOException("kotlinx.coroutines.JobCancellationException").userMessage(fallback))
        assertEquals(fallback, IOException("SocketTimeoutException").userMessage(fallback))
        assertEquals(fallback, IOException("Unexpected Exception while sending").userMessage(fallback))
        assertEquals(fallback, IOException("dev.forgesworn.skative.social.Thing: nope").userMessage(fallback))
    }

    @Test
    fun `a stored error is mapped the same way`() {
        assertEquals("Signet did not answer.", "Signet did not answer.".userMessage(fallback))
        assertEquals(fallback, "java.net.SocketTimeoutException: timeout".userMessage(fallback))
        val none: String? = null
        assertEquals(fallback, none.userMessage(fallback))
    }

    @Test
    fun `a web address gets https only when it has no scheme`() {
        assertEquals("https://example.com", withScheme("example.com"))
        assertEquals("https://example.com/a?b=1", withScheme("  example.com/a?b=1 "))
        assertEquals("https://example.com", withScheme("https://example.com"))
        assertEquals("http://example.com", withScheme("http://example.com"))
        assertEquals("mailto:coach@example.com", withScheme("mailto:coach@example.com"))
        assertEquals("MAILTO:coach@example.com", withScheme("MAILTO:coach@example.com"))
        assertEquals("TEL:01234567", withScheme("TEL:01234567"))
        assertEquals("nostr:npub1abc", withScheme("nostr:npub1abc"))
        assertEquals("https://example.com:8080/x", withScheme("example.com:8080/x"))
        assertEquals("https://localhost:3000", withScheme("localhost:3000"))
    }
}
