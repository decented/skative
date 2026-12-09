package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.FriendSource
import dev.forgesworn.skative.social.enrichFriends
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PublicFriendProfilesTest {
    private fun friend(key: String) = Friend(key, null, addedAt = 1, source = FriendSource.SIGNET, signetName = key.take(12) + "…")

    @Test fun `signed public profiles enrich reactively and a private rename wins without entering the wire`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = signer.sign(UnsignedEvent(0, 1, content = """{"display_name":"Sam","nip05":"sam@example.com"}"""))
        val directory = MutableStateFlow("owner" to listOf(friend(signer.pubkeyHex)))
        var queries = 0
        val profiles = PublicFriendProfiles(OwnProfileCache.inMemory(), backgroundScope,
            MutableStateFlow(setOf("relay")), { queries++; listOf(event) }, { 100 })
        var projected = emptyList<Friend>()
        backgroundScope.launch { directory.combine(profiles.names) { (_, friends), names -> enrichFriends(friends, names) }
            .collect { projected = it } }
        profiles.start(directory)
        runCurrent()
        assertEquals("Sam", projected.single().displayName)
        directory.value = "owner" to listOf(friend(signer.pubkeyHex).copy(localName = "My mate"))
        runCurrent()
        assertEquals("My mate", projected.single().displayName)
        assertEquals("Sam", projected.single().wireName)
        assertEquals(1, queries)
        directory.value = "owner" to emptyList()
        runCurrent()
        assertTrue(profiles.names.value.isEmpty(), "revocation removes cached names from the visible directory")
    }

    @Test fun `foreign forged wrong-kind and future events never populate the public name cache`() = runTest {
        val signer = KeyGen.randomSigner()
        val valid = signer.sign(UnsignedEvent(0, 1, content = """{"name":"Sam"}"""))
        val other = KeyGen.randomSigner().sign(UnsignedEvent(0, 1, content = """{"name":"Foreign"}"""))
        val kind = signer.sign(UnsignedEvent(1, 1, content = """{"name":"Wrong kind"}"""))
        val future = signer.sign(UnsignedEvent(0, 401, content = """{"name":"Future"}"""))
        val profiles = PublicFriendProfiles(OwnProfileCache.inMemory(), backgroundScope, MutableStateFlow(setOf("relay")),
            { listOf(other, kind, future, valid.copy(content = """{"name":"Forged"}""")) }, { 100 })
        profiles.start(MutableStateFlow("owner" to listOf(friend(signer.pubkeyHex))))
        runCurrent()
        assertTrue(profiles.names.value.isEmpty())
    }

    @Test fun `untrusted profile field types are harmless and a placeholder display name yields the public handle`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = signer.sign(UnsignedEvent(0, 1, content = """{"display_name":"${signer.pubkeyHex}","name":"Sam","nip05":{}}"""))
        assertEquals(PublicFriendName("Sam", null), publicFriendName(event))
        assertEquals(null, publicFriendName(event.copy(content = """{"display_name":[],"name":{},"nip05":null}""")))
    }

    @Test fun `permission removal cancels outstanding lookup`() = runTest {
        val key = "a".repeat(64)
        val directory = MutableStateFlow("owner" to listOf(friend(key)))
        var querying = false
        var cancelled = false
        val profiles = PublicFriendProfiles(OwnProfileCache.inMemory(), backgroundScope, MutableStateFlow(setOf("relay")), {
            querying = true
            try { awaitCancellation() } finally { cancelled = true }
        }, { 100 })
        profiles.start(directory)
        runCurrent()
        assertTrue(querying)
        directory.value = "owner" to emptyList()
        runCurrent()
        assertTrue(cancelled)
        assertTrue(profiles.names.value.isEmpty())
    }

    @Test fun `owner switch cancels previous lookup and queries only the new authorised contacts`() = runTest {
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val directory = MutableStateFlow<Pair<String?, List<Friend>>>("first-owner" to listOf(friend(first)))
        val queried = mutableListOf<List<String>>()
        var firstCancelled = false
        val profiles = PublicFriendProfiles(OwnProfileCache.inMemory(), backgroundScope, MutableStateFlow(setOf("relay")), { keys ->
            queried += keys
            if (first in keys) {
                try { awaitCancellation() } finally { firstCancelled = true }
            } else emptyList()
        }, { 100 })
        profiles.start(directory)
        runCurrent()
        directory.value = "second-owner" to listOf(friend(second))
        runCurrent()
        assertTrue(firstCancelled)
        assertEquals(listOf(listOf(first), listOf(second)), queried)
        directory.value = null to emptyList()
        runCurrent()
        assertTrue(profiles.names.value.isEmpty())
    }

    @Test fun `missing names retry after cooldown with batch size bounded and no repeated request on rename`() = runTest {
        val relays = MutableStateFlow(setOf("relay-a"))
        var now = 100L
        val batchSizes = mutableListOf<Int>()
        val directory = MutableStateFlow("owner" to (1..101).map { friend(it.toString(16).padStart(64, '0')) })
        val profiles = PublicFriendProfiles(OwnProfileCache.inMemory(), backgroundScope, relays,
            { keys -> batchSizes += keys.size; emptyList() }, { now })
        profiles.start(directory)
        runCurrent()
        assertEquals(listOf(50, 50, 1), batchSizes)
        relays.value = setOf("relay-b")
        runCurrent()
        assertEquals(3, batchSizes.size)
        now += PublicFriendProfiles.RETRY_SECONDS
        relays.value = setOf("relay-a")
        runCurrent()
        assertEquals(6, batchSizes.size)
        assertFalse(batchSizes.any { it > PublicFriendProfiles.BATCH_SIZE })
    }
}
