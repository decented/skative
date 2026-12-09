package dev.forgesworn.skative.data

import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.db.*
import dev.forgesworn.skative.identity.*
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.*
import dev.forgesworn.skative.protocol.*
import dev.forgesworn.skative.social.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class PublicPartsTest : RoomTest() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = FakeRelayServer("wss://parts.test")
    private val pool = RelayPool(scope, listOf(server.url), transportFactory = { server.newTransport() })
    private val signers = loggedInSigners()
    private val author = KeyGen.randomSigner()
    private val other = KeyGen.randomSigner()
    private var clock = 1_800_000_000_000L
    private val context get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val feed by lazy {
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val publisher = Publisher(db, ScrapbookRepository(db), friends, signers, pool, media = MediaStorage(context),
            settings = NetworkSettings(context), blossom = BlossomClient(), cacheDir = context.cacheDir)
        val mutes = MuteRepository(db, signers, pool, FeedPreferences(context), publisher)
        EveryoneFeedSync(db, StatusRelays.of(pool), mutes, now = { clock })
    }
    private fun part() = SkativePart("p1", "Part", "skate", Visibility.PUBLIC,
        Nip71Video.Imeta("https://blossom.test/${"a".repeat(64)}", "video/mp4", "a".repeat(64), durationSeconds = 120.0),
        listOf(PartChapter(1000, 6000, "Ollie", "skate", "ollie")), notForU18 = true)
    private suspend fun video(at: Long) = author.sign(part().publicVideo(author.pubkeyHex, at))
    private suspend fun deletion(at: Long, signer: Signer = author, target: String = SkativePart.address(author.pubkeyHex, "p1")) =
        signer.sign(UnsignedEvent(5, at, listOf(listOf("a", target)), ""))
    @AfterTest fun cleanup() { scope.cancel() }

    @Test fun `standalone part keeps chapters U18 and report coordinate`() = runBlocking<Unit> {
        val event = video(clock / 1000)
        assertTrue(feed.ingest(event)); val row = assertNotNull(db.publicFeedDao().byId(event.id))
        assertTrue(row.contentWarningU18); assertNotNull(row.partChapters)
        assertEquals(SkativePart.address(author.pubkeyHex, "p1"), ReportItems.key(row))
        assertEquals(part().chapters, SkativePart.decodeChapters(row.partChapters, author.pubkeyHex))
    }

    @Test fun `opening one public clip follows its ID and respects mutes and withdrawals`() = runBlocking<Unit> {
        val event = video(clock / 1000)
        feed.ingest(event)
        assertEquals(event.id, feed.observeClip(event.id, emptySet()).first().single().id)
        assertTrue(feed.observeClip(event.id, setOf(author.pubkeyHex)).first().isEmpty())
        feed.ingest(video(clock / 1000 + 1))
        assertTrue(feed.observeClip(event.id, emptySet()).first().isEmpty())
    }

    @Test fun `author-only part deletion blocks replay but newer part returns`() = runBlocking<Unit> {
        val at = clock / 1000; val first = video(at)
        assertTrue(feed.ingest(first))
        feed.ingest(deletion(at + 1, other)); assertNotNull(db.publicFeedDao().byId(first.id))
        feed.ingest(deletion(at + 1)); assertNull(db.publicFeedDao().byId(first.id)); assertFalse(feed.ingest(first))
        assertTrue(feed.ingest(video(at + 2))); assertFalse(feed.ingest(first))
    }

    @Test fun `kind5 acts on own part video IDs and leaves unrelated claims alone`() = runBlocking<Unit> {
        val at = clock / 1000; val event = video(at); feed.ingest(event)
        val claim = author.sign(SkativeClaim("c1", "skate", "ollie", visibility = Visibility.PUBLIC,
            urls = listOf("https://blossom.test/source")).toUnsigned(at))
        assertTrue(feed.ingest(claim))
        feed.ingest(other.sign(UnsignedEvent(5, at + 1, listOf(listOf("e", event.id)), "")))
        assertNotNull(db.publicFeedDao().byId(event.id))
        feed.ingest(author.sign(UnsignedEvent(5, at + 1, listOf(listOf("e", event.id), listOf("e", claim.id), listOf("a", "30580:${author.pubkeyHex}:c1")), "")))
        assertNull(db.publicFeedDao().byId(event.id)); assertNotNull(db.publicFeedDao().byId(claim.id))
    }

    @Test fun `new NIP71 revision replaces older video without duplicate rows`() = runBlocking<Unit> {
        val at = clock / 1000; val first = video(at); val second = video(at + 1)
        assertTrue(feed.ingest(first)); assertTrue(feed.ingest(second)); assertNull(db.publicFeedDao().byId(first.id))
        assertNotNull(db.publicFeedDao().byId(second.id)); assertFalse(feed.ingest(first))
    }

    @Test fun `only cached part authors get deletion subscription and live delete removes row`() = runBlocking<Unit> {
        assertTrue(pool.awaitReady(5000)); val at = clock / 1000; val first = video(at)
        feed.ingest(first); feed.start(scope)
        withTimeout(5000) { while (server.reqs().flatten().none { it.kinds == listOf(5) }) delay(10) }
        val filter = server.reqs().flatten().first { it.kinds == listOf(5) }
        assertEquals(listOf(author.pubkeyHex), filter.authors); assertNull(filter.since); assertEquals(500, filter.limit)
        server.inject(deletion(at + 1))
        withTimeout(5000) { while (db.publicFeedDao().byId(first.id) != null) delay(10) }
        feed.stop()
    }
}
