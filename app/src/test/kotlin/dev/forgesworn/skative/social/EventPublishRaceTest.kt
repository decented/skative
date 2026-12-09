package dev.forgesworn.skative.social

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.data.EventsRepository
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.EventEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlobDescriptor
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeKinds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The two jobs that wrote a whole row back after a slow step.
 *
 * An edit makes the rider's own event row something that changes while a
 * publish or an upload is in flight. Each job must therefore change only what
 * it owns on the row as it is *then*, never the row it read before the
 * network step.
 */
class EventPublishRaceTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.test")
    private val signers = loggedInSigners()
    private val me get() = signers.requirePubkey().lowercase()
    private val clock = 1_790_000_000_000L
    private val start = Instant.ofEpochSecond(1_791_000_000L)

    private var duringPublish: (suspend () -> Unit)? = null

    private class Hooked(
        private val inner: RelayTransport,
        private val before: suspend () -> Unit,
    ) : RelayTransport {
        override val incoming: Flow<String> = inner.incoming
        override suspend fun connect() = inner.connect()
        override suspend fun close() = inner.close()
        override suspend fun send(text: String) {
            if (text.startsWith("[\"EVENT\"")) before()
            inner.send(text)
        }
    }

    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf(relay.url),
        transportFactory = { Hooked(relay.newTransport()) { duringPublish?.invoke() } },
        reconnectDelayMillis = { 10 },
    )

    private class SlowBlossom(private val duringUpload: suspend () -> Unit) : BlossomClient() {
        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): BlobDescriptor {
            duringUpload()
            val hash = file.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
            return BlobDescriptor(url = "$server/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }
    }

    private class Fixture(val publisher: Publisher, val events: EventsRepository)

    private fun fixture(blossom: BlossomClient = BlossomClient()): Fixture {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, identity),
            signers = signers,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("event-race-test"),
            now = { clock },
        )
        return Fixture(publisher, EventsRepository(db = db, signers = signers, publisher = publisher, now = { clock }))
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private val address get() = "31923:$me:tuesday"

    private suspend fun seedOwn(title: String = "Tuesday jam"): EventEntity {
        val row = EventEntity(
            address = address,
            eventId = null,
            eventJson = "{}",
            authorPubkey = me,
            identifier = "tuesday",
            kind = SkativeKinds.EVENT_TIME,
            title = title,
            startText = start.epochSecond.toString(),
            endText = (start.epochSecond + 7200).toString(),
            startTzid = "Europe/London",
            endTzid = "Europe/London",
            startsAt = start.epochSecond,
            type = "jam",
            geohash = "gcpvj0du",
            createdAt = clock / 1000 - 1_000,
            receivedAt = clock / 1000 - 1_000,
            pending = true,
        )
        db.eventDao().upsert(row)
        return row
    }

    private fun edited(title: String) = SpotEvent(
        address = "",
        id = "",
        authorPubkey = "",
        title = title,
        whenIs = EventWhen.AtTimes(
            start = start,
            end = start.plusSeconds(7200),
            startZone = "Europe/London",
            endZone = "Europe/London",
        ),
        type = "jam",
        geohash = "gcpvj0du",
    )

    private suspend fun runJob(publisher: Publisher, jobId: String) {
        publisher.run(db.outboxDao().byId(jobId)!!.toJob()) {}
    }

    private fun NostrEvent.titled() = tags.first { it.firstOrNull() == "title" }[1]

    @Test
    fun `an edit saved while the publish is in flight is neither overwritten nor marked sent`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        seedOwn("First title")
        val jobId = f.publisher.publishEvent(address)
        duringPublish = { f.events.editEvent(address, edited("Second title")) }

        runJob(f.publisher, jobId)
        duringPublish = null

        val signed = relay.events().single()
        assertEquals("First title", signed.titled())
        val row = db.eventDao().byAddress(address)!!
        assertEquals("Second title", row.title, "the second edit is still what the row says")
        assertTrue(row.pending, "and it still has to go out")
        assertTrue(row.createdAt > signed.createdAt, "newer than what just went out")

        // Its own queued job sends it, and then it is done.
        db.outboxDao().runnable().filter { it.id != jobId }.forEach { runJob(f.publisher, it.id) }
        assertEquals("Second title", relay.events().last().titled())
        assertFalse(db.eventDao().byAddress(address)!!.pending)
    }

    @Test
    fun `a withdrawn event is left alone by the publish that finishes after it`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        seedOwn()
        val jobId = f.publisher.publishEvent(address)
        duringPublish = { db.eventDao().delete(address) }

        runJob(f.publisher, jobId)
        duringPublish = null

        assertEquals(null, db.eventDao().byAddress(address), "the row is not brought back")
    }

    @Test
    fun `an edit saved during the picture's upload survives, and the picture is on it`() = runBlocking {
        lateinit var f: Fixture
        var editedAt = 0L
        val blossom = SlowBlossom {
            f.events.editEvent(address, edited("Second title"))
            editedAt = db.eventDao().byAddress(address)!!.createdAt
        }
        f = fixture(blossom)
        pool.awaitReady()
        seedOwn("First title")
        val context = ApplicationProvider.getApplicationContext<Application>()
        val picture = File(context.cacheDir, "race-picture.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(600) { (it * 7).toByte() })
        }
        val jobId = f.publisher.uploadEventImage(address, picture.absolutePath)

        runJob(f.publisher, jobId)

        val row = db.eventDao().byAddress(address)!!
        assertEquals("Second title", row.title, "the edit made during the upload is not lost")
        assertTrue(row.image.orEmpty().isNotEmpty(), "and the picture is on the row")
        val sent = relay.events().single()
        assertEquals("Second title", sent.titled(), "the republish carries the edit, not the row read before it")
        assertTrue(sent.createdAt > editedAt, "strictly newer than the edit it follows: ${sent.createdAt} vs $editedAt")
    }

    @Test
    fun `an event withdrawn during the picture's upload is not brought back`() = runBlocking {
        lateinit var f: Fixture
        val blossom = SlowBlossom { db.eventDao().delete(address) }
        f = fixture(blossom)
        pool.awaitReady()
        seedOwn()
        val context = ApplicationProvider.getApplicationContext<Application>()
        val picture = File(context.cacheDir, "race-picture-2.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(500) { (it * 3).toByte() })
        }
        val jobId = f.publisher.uploadEventImage(address, picture.absolutePath)

        runJob(f.publisher, jobId)

        assertEquals(null, db.eventDao().byAddress(address))
        assertTrue(relay.events().isEmpty(), "and nothing is published for it")
    }
}
