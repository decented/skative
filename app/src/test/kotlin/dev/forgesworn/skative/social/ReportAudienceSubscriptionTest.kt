package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.KeyGen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The kind 1984 backlog for a growing audience: a new public-feed author is asked about alone, with the 30-day
 * backlog, and the subscriptions already open are neither closed nor repeated.
 */
class ReportAudienceSubscriptionTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = FakeRelayServer("wss://relay.test")
    private val pool = RelayPool(scope = scope, initialRelays = listOf(server.url), transportFactory = { server.newTransport() })
    private val signers = loggedInSigners()
    private val me get() = signers.requirePubkey().lowercase()
    private val clock = 1_790_000_000_000L

    private val feed by lazy {
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        FeedSync(
            db = db, friends = friends, signers = signers, pool = pool, now = { clock },
            reports = ReportInbox(db, friends, now = { clock }),
        )
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun cacheAuthor(pubkey: String) {
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = pubkey.take(32) + pubkey.take(32), kind = 21, authorPubkey = pubkey, createdAt = clock / 1000, title = "t",
                videoUrl = null, imageUrl = null, dim = null, durationSeconds = null, claimAddress = null,
            ),
        )
    }

    /** The `#p` pubkeys of every kind 1984 filter this relay has been asked for, one list per REQ. */
    private fun reportReqs() = server.reqs()
        .filter { filters -> filters.any { it.kinds == listOf(FeedSync.PUBLIC_REPORT_KIND) } }
        .map { filters -> filters.flatMap { it.tags["p"].orEmpty() } to filters.first().since }

    private suspend fun awaitReportReqs(count: Int) = withTimeout(10_000) {
        while (reportReqs().size < count) delay(25)
        reportReqs()
    }

    @Test
    fun `a new author's backlog is asked for alone, and nothing open is closed`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        val first = awaitReportReqs(1).single()
        assertEquals(listOf(me), first.first, "at start: the rider")
        val since = clock / 1000 - FeedSync.REPORT_WINDOW_SECONDS
        assertEquals(since, first.second)
        val closedBefore = server.closes()

        val ada = KeyGen.randomSigner().pubkeyHex.lowercase()
        cacheAuthor(ada)
        val afterAda = awaitReportReqs(2)
        assertEquals(listOf(ada), afterAda[1].first, "only the new author, not the rider again")
        assertEquals(since, afterAda[1].second, "with the 30-day backlog")

        val bo = KeyGen.randomSigner().pubkeyHex.lowercase()
        cacheAuthor(bo)
        val afterBo = awaitReportReqs(3)
        assertEquals(listOf(bo), afterBo[2].first, "and the next one alone again")
        assertEquals(closedBefore, server.closes(), "the live subscriptions stay as they were")
    }

    @Test
    fun `stop closes the first subscription and every one added since`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        awaitReportReqs(1)
        cacheAuthor(KeyGen.randomSigner().pubkeyHex.lowercase())
        awaitReportReqs(2)
        val closedBefore = server.closes()
        feed.stop()
        // Two report subscriptions, plus the claim and wrap ones start opened as well.
        assertTrue(server.closes() >= closedBefore + 2, "closed ${server.closes() - closedBefore}")
        val reqsBefore = reportReqs().size
        cacheAuthor(KeyGen.randomSigner().pubkeyHex.lowercase())
        delay(FeedSync.REPORT_RESUBSCRIBE_DEBOUNCE_MS * 3)
        assertEquals(reqsBefore, reportReqs().size, "and the watcher is gone")
    }

    @Test
    fun `an audience that has not grown opens nothing`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        awaitReportReqs(1)
        val ada = KeyGen.randomSigner().pubkeyHex.lowercase()
        cacheAuthor(ada)
        awaitReportReqs(2)
        // Another row by the same author changes nothing the subscriptions cover.
        db.publicFeedDao().upsert(db.publicFeedDao().byId(ada.take(32) + ada.take(32))!!.copy(id = "f".repeat(64)))
        delay(FeedSync.REPORT_RESUBSCRIBE_DEBOUNCE_MS * 3)
        assertEquals(2, reportReqs().size)
    }

    @Test
    fun `past the cap one set over everyone replaces them`() = runBlocking {
        assertTrue(pool.awaitReady(5_000))
        feed.start(scope)
        awaitReportReqs(1)
        // Start holds one 1984 subscription; each new author adds one, until the cap.
        repeat(FeedSync.MAX_REPORT_SUBSCRIPTIONS - 1) { index ->
            cacheAuthor(KeyGen.randomSigner().pubkeyHex.lowercase())
            awaitReportReqs(index + 2)
        }
        val closedBefore = server.closes()
        cacheAuthor(KeyGen.randomSigner().pubkeyHex.lowercase())
        val all = awaitReportReqs(FeedSync.MAX_REPORT_SUBSCRIPTIONS + 1)
        val replacement = all.last()
        assertEquals(FeedSync.MAX_REPORT_SUBSCRIPTIONS + 1, replacement.first.size, "everyone, in one set")
        assertEquals(clock / 1000 - FeedSync.REPORT_RESUBSCRIBE_OVERLAP_SECONDS, replacement.second, "but not their backlog again")
        withTimeout(5_000) { while (server.closes() < closedBefore + FeedSync.MAX_REPORT_SUBSCRIPTIONS) delay(25) }
    }
}
