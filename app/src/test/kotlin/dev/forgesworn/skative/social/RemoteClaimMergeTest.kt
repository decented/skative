package dev.forgesworn.skative.social

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The same claim arrives from three relays and, for a Friends claim, once more
 * inside a gift wrap carrying its content key. Which copy wins, and what
 * survives the loser.
 */
class RemoteClaimMergeTest {

    @Test
    fun `the newest copy of an addressable claim wins`() {
        assertTrue(RemoteClaimMerge.replaces(existingCreatedAt = null, incomingCreatedAt = 10))
        assertTrue(RemoteClaimMerge.replaces(existingCreatedAt = 10, incomingCreatedAt = 11))
        // A re-delivery of the same copy is not an edit, but writing it again
        // is harmless and keeps the received-at fresh.
        assertTrue(RemoteClaimMerge.replaces(existingCreatedAt = 10, incomingCreatedAt = 10))
        assertFalse(RemoteClaimMerge.replaces(existingCreatedAt = 11, incomingCreatedAt = 10))
    }

    @Test
    fun `a public copy of a Friends claim never takes its key away`() {
        // The public 30580 carries no key. Letting it overwrite the one the
        // gift wrap delivered would make the friend's clip undecryptable, with
        // nothing on screen to say why.
        assertEquals("abcd", RemoteClaimMerge.keyToKeep(existing = "abcd", incoming = null))
        assertEquals("beef", RemoteClaimMerge.keyToKeep(existing = "abcd", incoming = "beef"))
        assertEquals("beef", RemoteClaimMerge.keyToKeep(existing = null, incoming = "beef"))
        assertEquals(null, RemoteClaimMerge.keyToKeep(existing = null, incoming = null))
    }

    @Test
    fun `a key arriving late is taken even when its copy is older`() {
        // The wrap is stamped before the public claim it belongs to, and can
        // arrive after it from a slower relay. The claim body does not change,
        // but the key has to land.
        assertTrue(RemoteClaimMerge.carriesNewKey(existingKey = null, incomingKey = "abcd"))
        assertFalse(RemoteClaimMerge.carriesNewKey(existingKey = "abcd", incomingKey = "abcd"))
        assertFalse(RemoteClaimMerge.carriesNewKey(existingKey = "abcd", incomingKey = null))
    }
}
