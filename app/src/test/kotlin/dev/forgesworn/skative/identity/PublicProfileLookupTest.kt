package dev.forgesworn.skative.identity

import dev.forgesworn.skative.net.PoolQueryResult
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublicProfileLookupTest {
    @Test
    fun `partial results can prefill a name but cannot authorize a replacement`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = signer.sign(UnsignedEvent(kind = 0, createdAt = 1, content = "{}"))
        val result = profileLookup(PoolQueryResult(listOf(event), false), signer.pubkeyHex)
        assertEquals(event, result.event)
        assertFalse(result.complete)
        assertTrue(profileLookup(PoolQueryResult(emptyList(), true), signer.pubkeyHex).complete)
        assertFalse(profileLookup(PoolQueryResult(emptyList(), false), signer.pubkeyHex).complete)
        assertTrue(
            profileLookup(PoolQueryResult(listOf(event), complete = false, answered = true), signer.pubkeyHex).complete,
            "with a profile found, one relay that finished answering is enough",
        )
        assertFalse(
            profileLookup(PoolQueryResult(emptyList(), complete = false, answered = true), signer.pubkeyHex).complete,
            "with nothing found, a slow relay may hold the profile",
        )
        assertTrue(
            profileLookup(PoolQueryResult(emptyList(), complete = true, answered = true), signer.pubkeyHex).complete,
            "every configured relay empty: no profile exists",
        )
    }

    @Test
    fun `only verified own profiles compete with deterministic same-second ordering`() = runTest {
        val signer = KeyGen.randomSigner()
        val first = signer.sign(UnsignedEvent(kind = 0, createdAt = 2, content = "{}"))
        val second = signer.sign(UnsignedEvent(kind = 0, createdAt = 2, content = "{\"name\":\"Other\"}"))
        val other = KeyGen.randomSigner().sign(UnsignedEvent(kind = 0, createdAt = 100, content = "{}"))
        val wrongKind = signer.sign(UnsignedEvent(kind = 1, createdAt = 100, content = "{}"))
        val forged = first.copy(createdAt = 100)
        val events = listOf(second, other, wrongKind, forged, first)
        assertEquals(listOf(first, second).minBy { it.id }, profileLookup(PoolQueryResult(events, true), signer.pubkeyHex).event)
    }

    @Test
    fun `a malformed newest signed profile holds the edit instead of falling back to an older copy`() = runTest {
        val signer = KeyGen.randomSigner()
        val old = signer.sign(UnsignedEvent(kind = 0, createdAt = 1, content = "{}"))
        val invalid = signer.sign(UnsignedEvent(kind = 0, createdAt = 2, content = "[]"))
        val result = profileLookup(PoolQueryResult(listOf(old, invalid), true), signer.pubkeyHex)
        assertNull(result.event)
        assertFalse(result.complete)
    }

    @Test
    fun `a kind 0 dated past the clock's leeway is never cached and never a base`() = runTest {
        val signer = KeyGen.randomSigner()
        val now = 1_000_000L
        val future = signer.sign(UnsignedEvent(kind = 0, createdAt = now + 301, content = """{"name":"Future"}"""))
        val cache = OwnProfileCache.inMemory()
        cache.offer(future, now)
        assertEquals(null, cache.newest(signer.pubkeyHex, now))

        val lookup = profileLookup(PoolQueryResult(listOf(future), complete = true, answered = true), signer.pubkeyHex, cache, now)
        assertEquals(null, lookup.event)
        assertFalse(lookup.complete, "a profile exists, so {} must not replace it")
        assertTrue(lookup.clockBehind)
        assertEquals(null, cache.newest(signer.pubkeyHex, now))
    }
}
