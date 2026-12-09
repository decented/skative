package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.PublicFriendName
import dev.forgesworn.skative.protocol.Nip19
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class FriendDisplayNameTest {
    private val key = "0123456789abcdef".repeat(4)
    private val friend = Friend(key, "Sam", addedAt = 1, source = FriendSource.SIGNET, signetName = "Jo from Signet")

    @Test fun `private then Signet then public then identifier is the display order`() {
        assertEquals("My riding mate", friend.copy(localName = " My riding mate ").displayName)
        assertEquals("Jo from Signet", friend.copy(localName = "   ").displayName)
        assertEquals("Sam", friend.copy(signetName = key.take(12) + "…").displayName)
        assertEquals("sam@example.com", friend.copy(signetName = "", name = " ", nip05 = "sam@example.com").displayName)
        assertEquals(shortIdentifier(key), friend.copy(signetName = null, name = null).displayName)
    }

    @Test fun `generated identifiers are placeholders while normal names and intentional labels remain`() {
        listOf(key, key.take(12), key.take(12) + "…", key.take(8) + "...", Nip19.encodeNpub(key),
            Nip19.encodeNpub(key).take(14) + "…", shortIdentifier(key), "abcdef987654…").forEach { assertNull(meaningfulName(it, key)) }
        assertNull(meaningfulName(" ", key))
        assertEquals("Ace", meaningfulName(" Ace ", key))
        assertEquals(key.take(12), friend.copy(localName = key.take(12)).displayName)
    }

    @Test fun `neither private local nor Signet names can enter wire attribution`() {
        assertEquals("Sam", friend.copy(localName = "Secret nickname").wireName)
        assertEquals(shortIdentifier(key), friend.copy(name = null, localName = "Secret nickname").wireName)
        val enriched = enrichFriends(listOf(friend.copy(localName = "Secret nickname")), mapOf(key to PublicFriendName("Public handle", null))).single()
        assertEquals("Secret nickname", enriched.displayName)
        assertEquals("Public handle", enriched.wireName)
        assertEquals("Jo from Signet", enriched.signetName)
    }

    @Test fun `fallback distinguishes shared prefixes and lookup ignores key case`() {
        val samePrefix = key.dropLast(1) + "0"
        assertNotEquals(shortIdentifier(key), shortIdentifier(samePrefix))
        assertEquals("Jo from Signet", displayNameFor(key.uppercase(), listOf(friend)))
        assertEquals(shortIdentifier(samePrefix), displayNameFor(samePrefix, emptyList()))
    }
}
