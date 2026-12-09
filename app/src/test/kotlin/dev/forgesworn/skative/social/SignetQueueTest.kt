package dev.forgesworn.skative.social

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.NotLoggedIn
import dev.forgesworn.skative.identity.QuietSigner
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The send queue waiting for My Signet (decisions v0.2 §45), through the real
 * publisher, Room and a relay: a job queued while Signet is quiet goes when
 * it answers, as the rider who queued it, and never as anybody else.
 */
class SignetQueueTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val relay = FakeRelayServer("wss://relay.example")

    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf(relay.url),
        transportFactory = { relay.newTransport() },
    )

    private val session = QuietSigner()

    private val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(session, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private fun publisher(
        relayPool: RelayPool = pool,
        ownProfiles: dev.forgesworn.skative.identity.OwnProfileCache = dev.forgesworn.skative.identity.OwnProfileCache.inMemory(),
        now: () -> Long = System::currentTimeMillis,
    ): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = relayPool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("signet-queue-test"),
            now = now,
            ownProfiles = ownProfiles,
        )
    }

    private fun processor(publisher: Publisher) = OutboxProcessor(
        RoomOutboxStore(db),
        activePubkey = { signers.activePubkey.value },
        signerReachable = { signers.signetReachable.value },
    ) { job, progress -> publisher.run(job, progress) }

    /** My Signet goes quiet: the next thing it is asked times out, as a real session does. */
    private suspend fun signetGoesQuiet() {
        session.quiet = true
        runCatching { signers.requireSigner().sign(UnsignedEvent(kind = 1, createdAt = 1)) }
        check(!signers.signetReachable.value)
    }

    @Test
    fun `a profile published while My Signet is quiet goes out when it answers`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        signetGoesQuiet()

        publisher.publishProfile("""{"name":"Rider"}""")
        val processor = processor(publisher)
        repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS + 1) { processor.runPending() }

        assertTrue(relay.events().none { it.kind == 0 }, "nothing is signed while My Signet is quiet")
        val waiting = db.outboxDao().runnable().single()
        assertEquals(OutboxJobType.PUBLISH_PROFILE.name, waiting.type)
        assertEquals(0, waiting.attempts, "waiting for My Signet is not an attempt")
        assertEquals(session.pubkeyHex.lowercase(), waiting.pubkey, "the job records who queued it")

        session.quiet = false
        signers.attachSession(session)
        assertEquals(1, processor.runPending())

        val profile = relay.events().single { it.kind == 0 }
        assertEquals(session.pubkeyHex, profile.pubkey)
        assertEquals("""{"name":"Rider"}""", profile.content)
    }

    @Test
    fun `a job queued as one rider waits while another is logged in, and goes when they are back`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishProfile("""{"name":"First"}""")

        val somebodyElse = QuietSigner()
        signers.useSignet(somebodyElse, bunkerUri = "bunker://${somebodyElse.pubkeyHex}?relay=wss://relay.test")
        processor(publisher).runPending()

        assertTrue(relay.events().none { it.kind == 0 }, "never signed as whoever happens to be logged in")
        assertEquals(0, db.outboxDao().runnable().single().attempts)

        signers.useSignet(session, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
        processor(publisher).runPending()

        assertEquals(session.pubkeyHex, relay.events().single { it.kind == 0 }.pubkey)
    }

    @Test
    fun `nothing can be queued while logged out`() = runBlocking {
        signers.disconnect()

        assertFailsWith<NotLoggedIn> { publisher().publishProfile("{}") }
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `a login that changes while a job waits for a relay does not sign it`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishProfile("""{"name":"First"}""")
        val somebodyElse = QuietSigner()
        // The container's runner, with the rider switching logins during its
        // wait for a relay: after the processor looked, before anything signed.
        val processor = OutboxProcessor(
            RoomOutboxStore(db),
            activePubkey = { signers.activePubkey.value },
            signerReachable = { signers.signetReachable.value },
        ) { job, progress ->
            signers.useSignet(somebodyElse, bunkerUri = "bunker://${somebodyElse.pubkeyHex}?relay=wss://relay.test")
            signers.checkSignsAs(job)
            publisher.run(job, progress)
        }

        processor.runPending()

        assertTrue(relay.events().none { it.kind == 0 }, "never signed as whoever logged in during the wait")
        val waiting = db.outboxDao().runnable().single()
        assertEquals(0, waiting.attempts, "waiting for its own rider is not an attempt")
        assertEquals(0, waiting.signerTimeouts)
    }

    @Test
    fun `a queued handle uses the latest metadata rather than the profile at onboarding`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = 1, content = """{"name":"Before","about":"Old bio"}""")))
        signetGoesQuiet()
        publisher.publishSkateHandle("After")
        session.quiet = false
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = 2, content = """{"name":"Before","picture":"new-photo","about":"New bio","custom":{"v":3},"nip05":"new@example.com"}""")))
        signers.attachSession(session)
        processor(publisher).runPending()
        val published = relay.events().maxBy { it.createdAt }
        val fields = kotlinx.serialization.json.Json.parseToJsonElement(published.content).jsonObject
        assertEquals("After", fields["name"]!!.jsonPrimitive.content)
        assertEquals("After", fields["display_name"]!!.jsonPrimitive.content)
        assertEquals("new-photo", fields["picture"]!!.jsonPrimitive.content)
        assertEquals("New bio", fields["about"]!!.jsonPrimitive.content)
        assertEquals("new@example.com", fields["nip05"]!!.jsonPrimitive.content)
        assertEquals("{\"v\":3}", fields["custom"].toString())
    }

    @Test
    fun `one unreachable relay with the others empty holds a profile edit and says which`() = runBlocking {
        val partialPool = RelayPool(scope, listOf(relay.url, "wss://unavailable.example"), transportFactory = {
            if (it == relay.url) relay.newTransport() else dev.forgesworn.skative.net.DeadTransport()
        })
        assertTrue(partialPool.awaitReady())
        val publisher = publisher(partialPool)
        publisher.publishSkateHandle("Rider")
        processor(publisher).runPending()

        assertTrue(relay.events().none { it.kind == 0 }, "the unreachable relay may be the only one holding the profile")
        val waiting = db.outboxDao().runnable().single()
        assertEquals(0, waiting.attempts)
        val reason = "Waiting to check your existing profile on unavailable.example"
        assertEquals(reason, waiting.lastError)
        assertEquals(
            reason,
            db.outboxDao().observeProfileWaitReason(session.pubkeyHex.lowercase()).first(),
            "the Identity screen's line",
        )
    }

    @Test
    fun `a profile only on the relays dated past the clock waits for the phone's clock`() = runBlocking {
        val now = 2_000_000_000_000L
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = now / 1000 + 3_600, content = """{"name":"Future","about":"Bio"}""")))
        pool.awaitReady()
        val publisher = publisher(now = { now })
        publisher.publishSkateHandle("Blake")

        processor(publisher).runPending()

        assertEquals(1, relay.events().count { it.kind == 0 }, "nothing merged onto {} over it")
        val waiting = db.outboxDao().runnable().single()
        assertEquals(0, waiting.attempts)
        assertEquals("Waiting for your phone's clock", waiting.lastError)
    }

    @Test
    fun `a partial lookup that finds a kind 0 merges onto it`() = runBlocking {
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = 1, content = """{"name":"Before","about":"Bio"}""")))
        val slowPool = RelayPool(scope, listOf(relay.url, "wss://silent.example"), transportFactory = {
            if (it == relay.url) relay.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(slowPool.awaitReady())
        val publisher = publisher(slowPool)
        publisher.publishSkateHandle("Blake")
        assertEquals(1, processor(publisher).runPending())
        val fields = kotlinx.serialization.json.Json.parseToJsonElement(
            relay.events().maxBy { it.createdAt }.content).jsonObject
        assertEquals("Blake", fields["name"]!!.jsonPrimitive.content)
        assertEquals("Bio", fields["about"]!!.jsonPrimitive.content, "merged into what the answering relay had")
    }

    /** Two relays, one answering from [answering] and one that never sends EOSE. */
    private fun slowPool(answering: dev.forgesworn.skative.net.FakeRelayServer) =
        RelayPool(scope, listOf(answering.url, "wss://silent.example"), transportFactory = {
            if (it == answering.url) answering.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })

    @Test
    fun `no relay answering holds a profile edit without spending an attempt`() = runBlocking {
        val silentPool = RelayPool(scope, listOf("wss://silent.example"), transportFactory = {
            dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(silentPool.awaitReady())
        val publisher = publisher(silentPool)
        publisher.publishSkateHandle("Rider")
        processor(publisher).runPending()
        assertTrue(relay.events().none { it.kind == 0 })
        assertEquals(0, db.outboxDao().runnable().single().attempts)
        assertTrue(signers.signetReachable.value, "a profile fetch failure must not blame My Signet")
    }

    @Test
    fun `a legacy profile job preserves metadata updated since the job was queued`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        val id = publisher.publishSkateHandle("After")
        val queued = db.outboxDao().runnable().single()
        assertEquals(id, queued.id)
        val legacy = kotlinx.serialization.json.buildJsonObject {
            put("content", """{"name":"After","display_name":"After","picture":"stale-photo","about":"Stale bio"}""")
        }.toString()
        db.outboxDao().upsert(queued.copy(payload = legacy))
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = 1, content = """{"picture":"new-photo","about":"New bio"}""")))
        processor(publisher).runPending()
        val fields = kotlinx.serialization.json.Json.parseToJsonElement(relay.events().maxBy { it.createdAt }.content).jsonObject
        assertEquals("After", fields["name"]!!.jsonPrimitive.content)
        assertEquals("new-photo", fields["picture"]!!.jsonPrimitive.content)
        assertEquals("New bio", fields["about"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a profile edit cannot queue as a different rider after its screen was tapped`() = runBlocking {
        val originalOwner = session.pubkeyHex
        signers.useSignet(QuietSigner(), bunkerUri = "bunker://other")
        assertFailsWith<NotLoggedIn> { publisher().publishSkateHandle("Original", expectedOwner = originalOwner) }
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    @Test
    fun `back-to-back profile edits supersede each other and preserve the first edits`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishSkateHandle("Rider")
        processor(publisher).runPending()
        val first = relay.events().single { it.kind == 0 }
        publisher.publishProfile("""{"nip05":"rider@example.com"}""")
        processor(publisher).runPending()
        val second = relay.events().maxBy { it.createdAt }
        assertTrue(second.createdAt > first.createdAt)
        val fields = kotlinx.serialization.json.Json.parseToJsonElement(second.content).jsonObject
        assertEquals("Rider", fields["name"]!!.jsonPrimitive.content)
        assertEquals("rider@example.com", fields["nip05"]!!.jsonPrimitive.content)
    }

    /**
     * The device sequence of 2026-10-01: an edit My Signet kept leaving
     * unanswered spent an attempt, went to the back of the queue behind a
     * newer edit, and ran last -- publishing the old name over the new one.
     */
    @Test
    fun `a profile edit that spent an attempt never lands over a newer edit`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        // My Signet reads as reachable, as it did on the phone, but leaves
        // every request unanswered.
        val processor = OutboxProcessor(
            RoomOutboxStore(db),
            activePubkey = { signers.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }
        session.quiet = true
        publisher.publishSkateHandle("BlakeX")
        repeat(OutboxProcessor.TIMEOUTS_PER_ATTEMPT - 1) { processor.runPending() }
        publisher.publishProfile("""{"nip05":"blake@example.com"}""")
        publisher.publishSkateHandle("Blake")
        processor.runPending()
        assertTrue(relay.events().none { it.kind == 0 })

        session.quiet = false
        signers.attachSession(session)
        repeat(3) { processor.runPending() }

        val newest = relay.events().filter { it.kind == 0 }.maxBy { it.createdAt }
        val fields = kotlinx.serialization.json.Json.parseToJsonElement(newest.content).jsonObject
        assertEquals("Blake", fields["display_name"]!!.jsonPrimitive.content, "the newest edit is the one that stays")
        assertEquals("Blake", fields["name"]!!.jsonPrimitive.content)
        assertEquals("blake@example.com", fields["nip05"]!!.jsonPrimitive.content, "an older edit to another field is kept")
        assertTrue(db.outboxDao().runnable().isEmpty())
    }

    private fun fieldsOf(event: dev.forgesworn.skative.protocol.NostrEvent) =
        kotlinx.serialization.json.Json.parseToJsonElement(event.content).jsonObject

    private fun newestProfile(server: FakeRelayServer) = server.events().filter { it.kind == 0 }.maxBy { it.createdAt }

    @Test
    fun `a FAILED older edit and a newer edit, the newer one wins`() = runBlocking {
        val publisher = publisher()
        pool.awaitReady()
        val olderId = publisher.publishProfile("""{"name":"BlakeX","about":"Bio"}""")
        val older = db.outboxDao().byId(olderId)!!
        db.outboxDao().upsert(older.copy(state = OutboxState.FAILED.name, attempts = OutboxProcessor.DEFAULT_MAX_ATTEMPTS))
        publisher.publishSkateHandle("Blake")
        val processor = processor(publisher)
        processor.runPending()
        // Retry on the old row, as the rider might: it was folded into the newer edit.
        processor.retry(olderId)
        processor.runPending()

        assertEquals(1, relay.events().count { it.kind == 0 }, "the older edit is never sent on its own")
        val fields = fieldsOf(newestProfile(relay))
        assertEquals("Blake", fields["name"]!!.jsonPrimitive.content)
        assertEquals("Bio", fields["about"]!!.jsonPrimitive.content, "its other fields went out with the newer edit")
        assertEquals(null, db.outboxDao().byId(olderId))
    }

    @Test
    fun `a clock that moves backwards does not let an older edit win`() = runBlocking {
        var clock = 2_000_000_000_000L
        val publisher = publisher(now = { clock })
        pool.awaitReady()
        // Queued before the clock jumps back, then a newer edit after it.
        publisher.publishProfile("""{"name":"BlakeX","nip05":"blake@example.com"}""")
        clock -= 600_000
        publisher.publishSkateHandle("Blake")
        processor(publisher).runPending()
        val first = newestProfile(relay)
        assertEquals("Blake", fieldsOf(first)["name"]!!.jsonPrimitive.content)
        assertEquals("blake@example.com", fieldsOf(first)["nip05"]!!.jsonPrimitive.content)

        // Sent, then the clock goes back again before the next edit.
        clock -= 60_000
        publisher.publishSkateHandle("Blake2")
        processor(publisher).runPending()
        val second = newestProfile(relay)
        assertTrue(second.createdAt > first.createdAt, "a later edit always sorts later on the relays")
        assertEquals("Blake2", fieldsOf(second)["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a fresh install merges onto the profile the handle step saw`() = runBlocking {
        val cache = dev.forgesworn.skative.identity.OwnProfileCache.inMemory()
        relay.seed(session.sign(UnsignedEvent(kind = 0, createdAt = 10, content = """{"name":"Old","about":"Bio","picture":"pic"}""")))
        // The handle step's read, on a pool where the profile's relay answered.
        pool.awaitReady()
        assertEquals("Old", fieldsOf(dev.forgesworn.skative.identity.lookupPublicProfile(pool, session.pubkeyHex, cache).event!!)["name"]!!.jsonPrimitive.content)
        // Now that relay is slow and the one that answers holds nothing.
        val empty = FakeRelayServer("wss://empty.example")
        val partial = RelayPool(scope, listOf(empty.url, relay.url), transportFactory = {
            if (it == empty.url) empty.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(partial.awaitReady())
        val publisher = publisher(partial, cache)
        publisher.publishSkateHandle("Blake")

        assertEquals(1, processor(publisher).runPending())

        val fields = fieldsOf(newestProfile(empty))
        assertEquals("Blake", fields["name"]!!.jsonPrimitive.content)
        assertEquals("Bio", fields["about"]!!.jsonPrimitive.content)
        assertEquals("pic", fields["picture"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an edit one relay took survives that relay going quiet`() = runBlocking {
        val cache = dev.forgesworn.skative.identity.OwnProfileCache.inMemory()
        val x = FakeRelayServer("wss://x.example")
        val y = FakeRelayServer("wss://y.example")
        val v1 = session.sign(UnsignedEvent(kind = 0, createdAt = 10, content = """{"name":"Old","about":"Old bio"}"""))
        x.seed(v1)
        y.seed(v1)
        // Edit A: Y is down, only X takes it.
        val firstPool = RelayPool(scope, listOf(x.url, y.url), transportFactory = {
            if (it == x.url) x.newTransport() else dev.forgesworn.skative.net.DeadTransport()
        })
        assertTrue(firstPool.awaitReady())
        val first = publisher(firstPool, cache)
        first.publishProfile("""{"about":"New bio"}""")
        assertEquals(1, processor(first).runPending())
        assertEquals("New bio", fieldsOf(newestProfile(x))["about"]!!.jsonPrimitive.content)

        // Edit B: X has gone quiet, Y answers with the older copy.
        val secondPool = RelayPool(scope, listOf(x.url, y.url), transportFactory = {
            if (it == y.url) y.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(secondPool.awaitReady())
        val second = publisher(secondPool, cache)
        second.publishSkateHandle("Blake")
        assertEquals(1, processor(second).runPending())

        val fields = fieldsOf(newestProfile(y))
        assertEquals("Blake", fields["name"]!!.jsonPrimitive.content)
        assertEquals("New bio", fields["about"]!!.jsonPrimitive.content, "edit A is not reverted to Y's older copy")
    }

    @Test
    fun `a brand-new identity starts from nothing when every reachable relay is empty`() = runBlocking {
        val other = FakeRelayServer("wss://other.example")
        val both = RelayPool(scope, listOf(relay.url, other.url), transportFactory = {
            if (it == relay.url) relay.newTransport() else other.newTransport()
        })
        assertTrue(both.awaitReady())
        val publisher = publisher(both)
        publisher.publishSkateHandle("Blake")

        assertEquals(1, processor(publisher).runPending())

        assertEquals("""{"name":"Blake","display_name":"Blake"}""", relay.events().single { it.kind == 0 }.content)
    }

    @Test
    fun `one slow relay with the others empty holds a profile edit without spending an attempt`() = runBlocking {
        val partial = RelayPool(scope, listOf(relay.url, "wss://silent.example"), transportFactory = {
            if (it == relay.url) relay.newTransport() else dev.forgesworn.skative.net.SilentTransport()
        })
        assertTrue(partial.awaitReady())
        val publisher = publisher(partial)
        publisher.publishSkateHandle("Blake")

        processor(publisher).runPending()

        assertTrue(relay.events().none { it.kind == 0 }, "the slow relay may hold a profile; {} would wipe it")
        assertEquals(0, db.outboxDao().runnable().single().attempts)
        assertEquals("Waiting to check your existing profile on silent.example", db.outboxDao().runnable().single().lastError)
    }
}
