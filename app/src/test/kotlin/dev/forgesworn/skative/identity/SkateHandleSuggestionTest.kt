package dev.forgesworn.skative.identity

import dev.forgesworn.skative.net.FirstQueryResult
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkateHandleSuggestionTest {
    private val signer = KeyGen.randomSigner()
    private val now = 1_000_000L
    private fun profile(content: String, at: Long = 1, by: dev.forgesworn.skative.protocol.LocalSigner = signer) =
        runBlocking { by.sign(UnsignedEvent(kind = 0, createdAt = at, content = content)) }

    private val testKid = profile("""{"name":"TestKid","display_name":"TestKid"}""")

    /** A pool whose answers are scripted: [ready] per awaitReady call, [answers] per query. */
    private class Script(val ready: List<Boolean>, val answers: List<FirstQueryResult>) {
        var readyCalls = 0
        var queries = 0
        val readyTimeouts = mutableListOf<Long>()
        suspend fun awaitReady(timeout: Long): Boolean { readyTimeouts += timeout; return ready.getOrElse(readyCalls++) { ready.last() } }
        suspend fun query(timeout: Long, accept: (NostrEvent) -> Boolean): FirstQueryResult {
            val answer = answers.getOrElse(queries++) { answers.last() }
            // The lookup's own filter is applied to what a relay returns.
            return answer.copy(event = answer.event?.takeIf(accept))
        }
    }
    private fun found(event: NostrEvent) = FirstQueryResult(event, "wss://relay.trotters.cc", listOf("wss://relay.trotters.cc", "wss://nos.lol"))
    private val none = FirstQueryResult(null, null, listOf("wss://nos.lol"))

    private suspend fun lookup(script: Script, cache: OwnProfileCache? = null, log: MutableList<String> = mutableListOf()) =
        lookupProfileForHandle(signer.pubkeyHex, cache, script::awaitReady, script::query, now, log = { log += it })

    @Test fun `the persona's name wins over the public profile, which is used otherwise`() {
        assertEquals("TestKid", suggestedSkateHandle(testKid, null, now))
        assertEquals("Blake", suggestedSkateHandle(testKid, "  Blake ", now))
        assertEquals("Blake", suggestedSkateHandle(null, "Blake", now))
        assertEquals("TestKid", suggestedSkateHandle(testKid, "   ", now))
        assertEquals("Only name", suggestedSkateHandle(profile("""{"name":"Only name"}"""), null, now))
        assertNull(suggestedSkateHandle(null, null, now))
        assertNull(suggestedSkateHandle(profile("{}"), null, now))
    }

    @Test fun `a late name fills an untouched box and never one the rider has typed in`() {
        assertEquals("TestKid", handleAfterSuggestion("", typed = false, suggestion = "TestKid"))
        assertEquals("Blake", handleAfterSuggestion("Blake", typed = true, suggestion = "TestKid"))
        assertEquals("", handleAfterSuggestion("", typed = true, suggestion = "TestKid"), "cleared by the rider is still typed")
        assertEquals("", handleAfterSuggestion("", typed = false, suggestion = null))
        assertEquals("", handleAfterSuggestion("", typed = false, suggestion = "  "))
    }

    @Test fun `a pool that is not ready at first is waited for longer and asked again`() = runTest {
        val script = Script(ready = listOf(false, false, true), answers = listOf(found(testKid)))
        val log = mutableListOf<String>()
        assertEquals(testKid, lookup(script, log = log))
        assertEquals(3, script.readyCalls)
        assertEquals(1, script.queries)
        assertTrue(script.readyTimeouts[1] > script.readyTimeouts[0], "later waits are longer")
        assertTrue(log.any { it.contains("pool ready: false") } && log.any { it.contains("pool ready: true") })
    }

    @Test fun `a round that finds nothing asks again, since more relays may have connected`() = runTest {
        val script = Script(ready = listOf(true), answers = listOf(none, found(testKid)))
        assertEquals(testKid, lookup(script))
        assertEquals(2, script.queries)
    }

    @Test fun `it gives up after its attempts with nothing, and returns the cached profile if there was one`() = runTest {
        val empty = Script(ready = listOf(false), answers = listOf(none))
        assertNull(lookup(empty))
        assertEquals(HandleLookupSchedule().attempts, empty.readyCalls)

        val cache = OwnProfileCache.inMemory().also { it.offer(profile("""{"about":"no name"}""", at = 5), now) }
        assertEquals(cache.newest(signer.pubkeyHex, now), lookup(Script(listOf(true), listOf(none)), cache))
    }

    @Test fun `a cached profile with a name ends the lookup without touching the relays`() = runTest {
        val cache = OwnProfileCache.inMemory().also { it.offer(testKid, now) }
        val script = Script(ready = listOf(true), answers = listOf(none))
        assertEquals(testKid, lookup(script, cache))
        assertEquals(0, script.readyCalls)
        assertEquals(0, script.queries)
    }

    @Test fun `a found profile is cached for the next lookup`() = runTest {
        val cache = OwnProfileCache.inMemory()
        lookup(Script(listOf(true), listOf(found(testKid))), cache)
        assertEquals(testKid, cache.newest(signer.pubkeyHex, now))
    }

    @Test fun `only the rider's own verified kind 0 is accepted`() = runTest {
        val other = profile("""{"name":"Someone else"}""", by = KeyGen.randomSigner())
        val wrongKind = signer.sign(UnsignedEvent(kind = 1, createdAt = 1, content = """{"name":"x"}"""))
        val notObject = profile("[]")
        val future = profile("""{"name":"Future"}""", at = now + 301)
        for (bad in listOf(other, wrongKind, notObject, future, testKid.copy(createdAt = 99))) {
            assertNull(lookup(Script(listOf(true), listOf(found(bad)))), bad.toString())
        }
    }

    @Test fun `the log says whether a name was present and never what it was`() = runTest {
        val log = mutableListOf<String>()
        lookup(Script(listOf(true), listOf(found(testKid))), log = log)
        assertTrue(log.any { it.contains("name present: true") })
        assertTrue(log.any { it.contains("relay.trotters.cc") })
        assertFalse(log.any { it.contains("TestKid") }, log.toString())
        assertFalse(log.any { it.contains(signer.pubkeyHex) })
    }

    @Test fun `the name stored with a Sign in with Signet login is what the handle step offers`() {
        val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val persona = KeyGen.randomSigner()
        signers.useSignet(persona, bunkerUri = "bunker://${persona.pubkeyHex}?relay=wss://relay.test", personaName = "TestKid")

        val name = personaNameFor(signers.signetConnection.value, signers.activePubkey.value)
        assertEquals("TestKid", name)
        // Over a public profile with another name: the persona's name wins.
        assertEquals("TestKid", suggestedSkateHandle(profile("""{"name":"public"}""", by = persona), name, now))

        signers.disconnect()
        assertNull(personaNameFor(signers.signetConnection.value, signers.activePubkey.value))
    }

    @Test fun `a stored name for another identity is never offered`() {
        val connection = SignetConnection("bunker://x", remotePubkey = "a".repeat(64), personaName = "TestKid")
        assertNull(personaNameFor(connection, "c".repeat(64)))
        assertEquals("TestKid", personaNameFor(connection, "A".repeat(64)))
        assertNull(personaNameFor(connection, null))
    }
}
