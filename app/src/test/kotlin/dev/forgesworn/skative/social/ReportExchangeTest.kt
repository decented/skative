package dev.forgesworn.skative.social

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.SecondLook
import dev.forgesworn.skative.protocol.SkativeKinds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Abuse reports between real identities (report abuse v1a): a private report
 * crosses the gift wrap to the item's author, its withdrawal flips the row,
 * the author's second-look request reaches the reporter, and a second look the
 * reporter never asked for is dropped. A public report comes back through
 * `refreshOnce` with the kind 1984 filter.
 *
 * The publisher really runs its jobs against a fake relay, so the wraps are
 * the ones it builds; each phone's [FeedSync] opens what the relay holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ReportExchangeTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val phones = mutableListOf<Phone>()

    /** One clock for every phone, in milliseconds. */
    private var clock = 1_790_000_000_000L

    private lateinit var ada: Phone
    private lateinit var bo: Phone
    private lateinit var cy: Phone

    private inner class Phone {
        val db: SkativeDatabase = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java,
        ).allowMainThreadQueries().build()
        val signers: SignerProvider = loggedInSigners()
        val pubkey get() = signers.requirePubkey().lowercase()
        val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(ApplicationProvider.getApplicationContext<Application>()),
            settings = NetworkSettings(ApplicationProvider.getApplicationContext<Application>()),
            cacheDir = ApplicationProvider.getApplicationContext<Application>().cacheDir.resolve("report-exchange-test"),
            now = { clock },
        )
        val reports = ReportsRepository(db, signers, publisher, now = { clock })
        val inbox = ReportInbox(db, friends, now = { clock })
        val feed = FeedSync(db = db, friends = friends, signers = signers, pool = pool, now = { clock }, reports = inbox)
        private val seen = mutableSetOf<String>()

        init {
            phones += this
        }

        suspend fun flush() {
            pool.awaitReady()
            OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
                publisher.run(job, progress)
            }.runPending()
        }

        suspend fun refresh() {
            pool.awaitReady()
            feed.refreshOnce()
        }

        suspend fun receive() {
            relay.events()
                .filter { it.kind == SkativeKinds.GIFT_WRAP && it.tags.any { t -> t[0] == "p" && t[1] == pubkey } }
                .filter { seen.add(it.id) }
                .forEach { feed.receiveGiftWrap(it) }
        }

        suspend fun report(
            author: Phone,
            address: String? = null,
            eventId: String? = null,
            type: ReportType = ReportType.HARASSMENT,
            note: String = "",
        ) = assertIs<ReportResult.Queued>(publisher.publishReport(ReportTarget(author.pubkey, address, eventId), type, note))

        suspend fun seenRows() = db.reportSeenDao().all(pubkey)
    }

    @Before
    fun open() {
        ada = Phone()
        bo = Phone()
        cy = Phone()
    }

    @After
    fun close() {
        phones.forEach { it.db.close() }
        scope.cancel()
    }

    /** A clip of Bo's that reached Ada in a gift wrap: not public. */
    private suspend fun friendsClipOfBo(on: Phone): String {
        val address = "30580:${bo.pubkey}:clip-1"
        on.db.remoteClaimDao().upsert(
            RemoteClaimEntity(
                address = address, authorPubkey = bo.pubkey, claimId = "clip-1", eventId = null, eventJson = "{}",
                sport = "skate", trickId = "ollie", contextId = null, modifierIds = "", label = null, performed = null,
                caption = "", visibility = "friends", clipHash = null, clipUrl = null, imageUrl = null, contentHash = "h",
                contentKeyHex = null, chunkSize = null, createdAt = 1, receivedAt = 1,
            ),
        )
        return address
    }

    @Test
    fun `a private report arrives at the author, and its withdrawal flips the row`() = runBlocking<Unit> {
        val address = friendsClipOfBo(ada)
        val q = ada.report(bo, address = address, type = ReportType.HARASSMENT, note = "he was mean")
        assertTrue(q.isPrivate)
        ada.flush()
        assertTrue(relay.events().none { it.kind == 1984 }, "nothing public")

        bo.receive()

        val row = bo.seenRows().single()
        assertEquals("${ada.pubkey}:${q.reportId}", row.id)
        assertEquals(ada.pubkey, row.reporterPubkey)
        assertEquals(bo.pubkey, row.authorPubkey)
        assertEquals(address, row.itemKey)
        assertEquals("other", row.nipType)
        assertEquals("harassment", row.skativeType)
        assertEquals(true, row.isPrivate)
        assertEquals(false, row.withdrawn)
        assertEquals("he was mean", row.note)
        assertNotNull(bo.db.seenPubkeyDao().firstSeen(ada.pubkey), "the reporter is noted as seen")

        // The reported rider's own page: the live report on their clip.
        assertEquals(1, bo.reports.observeAbout(address).first().size)

        clock += 60_000
        ada.reports.withdraw(q.reportId)
        ada.flush()
        bo.receive()

        val after = bo.seenRows().single()
        assertEquals(true, after.withdrawn, "the same report, withdrawn")
        assertTrue(bo.reports.observeAbout(address).first().isEmpty(), "and it drops off the clip's page")
    }

    @Test
    fun `an edit crosses the wrap as the same report with the new type`() = runBlocking<Unit> {
        val address = friendsClipOfBo(ada)
        ada.report(bo, address = address, type = ReportType.SPAM)
        ada.flush()
        bo.receive()
        clock += 60_000
        val edited = ada.report(bo, address = address, type = ReportType.NUDITY, note = "actually")
        assertTrue(edited.edited)
        ada.flush()
        bo.receive()

        val row = bo.seenRows().single()
        assertEquals("nudity", row.nipType)
        assertEquals("actually", row.note)
    }

    @Test
    fun `a private report that names somebody else is dropped`() = runBlocking<Unit> {
        val address = "30580:${bo.pubkey}:clip-1"
        // Cy wraps to Ada a report whose `p` is Bo: it is not about Ada, so Ada keeps nothing.
        val rumor = dev.forgesworn.skative.protocol.PrivateReport(id = "r1", authorPubkey = bo.pubkey, address = address, type = ReportType.NUDITY)
            .toUnsigned(clock / 1000)
        ada.feed.receiveGiftWrap(Nip59.wrap(rumor, cy.signers.requireSigner(), ada.pubkey, clock / 1000))

        assertTrue(ada.seenRows().isEmpty())
        assertNull(ada.db.seenPubkeyDao().firstSeen(cy.pubkey), "and the sender is not noted")
    }

    @Test
    fun `one stranger cannot fill the table`() = runBlocking<Unit> {
        repeat(ReportInbox.MAX_PER_REPORTER + 5) { i ->
            val rumor = dev.forgesworn.skative.protocol.PrivateReport(id = "r$i", authorPubkey = ada.pubkey, eventId = "%064x".format(i + 1), type = ReportType.SPAM)
                .toUnsigned(clock / 1000)
            ada.feed.receiveGiftWrap(Nip59.wrap(rumor, cy.signers.requireSigner(), ada.pubkey, clock / 1000))
        }

        assertEquals(ReportInbox.MAX_PER_REPORTER, ada.seenRows().size)
    }

    @Test
    fun `a second look the author asks for reaches the reporter and sets secondLookAt`() = runBlocking<Unit> {
        val address = friendsClipOfBo(ada)
        val q = ada.report(bo, address = address)
        ada.flush()
        bo.receive()
        val seenId = bo.seenRows().single().id
        assertNull(ada.db.myReportDao().byId(q.reportId)!!.secondLookAt)

        clock += 60_000
        assertTrue(bo.reports.askSecondLook(seenId, "that was a joke, I swear"))
        bo.flush()
        ada.receive()

        assertEquals(clock, ada.db.myReportDao().byId(q.reportId)!!.secondLookAt)
    }

    @Test
    fun `a second look the reporter did not ask for is dropped`() = runBlocking<Unit> {
        val address = friendsClipOfBo(ada)
        val q = ada.report(bo, address = address)

        // Cy asks Ada to look again at Bo's clip: Ada reported Bo, not Cy.
        suspend fun send(from: Phone, to: Phone, ask: SecondLook) {
            val wrap = Nip59.wrap(ask.toUnsigned(clock / 1000), from.signers.requireSigner(), to.pubkey, clock / 1000)
            to.feed.receiveGiftWrap(wrap)
        }
        send(cy, ada, SecondLook(id = q.reportId, address = address))
        assertNull(ada.db.myReportDao().byId(q.reportId)!!.secondLookAt, "right id, wrong sender")

        // Bo asks about an item Ada never reported.
        send(bo, ada, SecondLook(id = "30580:${bo.pubkey}:other-clip", address = "30580:${bo.pubkey}:other-clip"))
        assertNull(ada.db.myReportDao().byId(q.reportId)!!.secondLookAt, "a different item")

        // Cy asks Bo for a second look about something Bo never reported.
        send(cy, bo, SecondLook(id = "nope", address = address))
        assertTrue(bo.db.myReportDao().observeBy(bo.pubkey).first().isEmpty())

        // And Bo asking about Ada's actual report works, by the item alone (a public report has no shared id).
        send(bo, ada, SecondLook(id = address, address = address))
        assertNotNull(ada.db.myReportDao().byId(q.reportId)!!.secondLookAt)
    }

    @Test
    fun `a public report is found by the author through refreshOnce, and a stranger is noted as seen`() = runBlocking<Unit> {
        // Bo's clip is public: it is in Ada's public feed.
        ada.db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = "e".repeat(64), kind = 21, authorPubkey = bo.pubkey, createdAt = 1, title = "t", videoUrl = null,
                imageUrl = null, dim = null, durationSeconds = null, claimAddress = "30580:${bo.pubkey}:clip-9",
            ),
        )
        val q = ada.report(bo, eventId = "e".repeat(64), type = ReportType.VIOLENCE)
        assertEquals(false, q.isPrivate)
        ada.flush()
        assertEquals(1, relay.events().count { it.kind == 1984 })

        bo.refresh()

        val row = bo.seenRows().single()
        assertEquals(false, row.isPrivate)
        assertEquals("30580:${bo.pubkey}:clip-9", row.itemKey, "filed under the claim address")
        assertEquals("violence", row.skativeType)
        assertEquals(ada.pubkey, row.reporterPubkey)
        assertNotNull(bo.db.seenPubkeyDao().firstSeen(ada.pubkey))

        // Cy is not the author, a friend, or the author of anything cached: Cy's view of the same report is dropped.
        cy.refresh()
        assertTrue(cy.seenRows().isEmpty())

        // And the reporter never reads their own report back as somebody else's.
        ada.refresh()
        assertTrue(ada.seenRows().none { it.id == relay.events().single { e -> e.kind == 1984 }.id })
    }

    @Test
    fun `a friend's signed public claim is stored as public with its u18 tag`() = runBlocking<Unit> {
        ada.db.friendDao().upsert(
            dev.forgesworn.skative.data.db.FriendEntity(pubkey = bo.pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null),
        )
        val claim = dev.forgesworn.skative.protocol.SkativeClaim(
            id = "pub-1", sport = "skate", trick = "ollie", context = "flat", modifiers = emptyList(), label = "Ollie",
            performed = "2026-09-20", caption = "", visibility = dev.forgesworn.skative.protocol.Visibility.PUBLIC,
            clipHash = "c".repeat(64), urls = listOf("https://example.test/c"), image = null, contentWarningU18 = true,
        )
        relay.seed(bo.signers.requireSigner().sign(claim.toUnsigned(clock / 1000 - 10)))

        ada.refresh()

        val row = assertNotNull(ada.db.remoteClaimDao().byAddress("30580:${bo.pubkey}:pub-1"))
        assertTrue(row.arrivedPublic, "it came as a signed public 30580")
        assertTrue(row.contentWarningU18)
        assertNotNull(row.eventId)
        assertNotNull(ada.db.seenPubkeyDao().firstSeen(bo.pubkey), "the author is noted as seen")
    }

    private suspend fun publicClipOfBoOn(phone: Phone) {
        phone.db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = "e".repeat(64), kind = 21, authorPubkey = bo.pubkey, createdAt = clock / 1000 - 100, title = "t", videoUrl = null,
                imageUrl = null, dim = null, durationSeconds = null, claimAddress = "30580:${bo.pubkey}:clip-9",
            ),
        )
    }

    @Test
    fun `a public report withdrawal reaches the author`() = runBlocking<Unit> {
        publicClipOfBoOn(ada)
        val q = ada.report(bo, eventId = "e".repeat(64), type = ReportType.VIOLENCE)
        ada.flush()
        bo.refresh()
        val stored = bo.seenRows().single()
        assertEquals(false, stored.withdrawn)
        // The reporter is a friend of Bo's, so the line lists them.
        bo.db.friendDao().upsert(
            dev.forgesworn.skative.data.db.FriendEntity(pubkey = ada.pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null),
        )
        val address = "30580:${bo.pubkey}:clip-9"
        assertEquals(1, bo.reports.observeAbout(address).first().size)

        clock += 60_000
        ada.reports.withdraw(q.reportId)
        ada.flush()
        assertEquals(1, relay.events().count { it.kind == 5 }, "Ada's kind 5 is on the relay")
        bo.refresh()

        assertEquals(true, bo.seenRows().single().withdrawn, "the same row, withdrawn")
        assertTrue(bo.reports.observeAbout(address).first().isEmpty(), "and it drops off the clip's page")

        // A second pull does not revive it.
        bo.refresh()
        assertEquals(true, bo.seenRows().single().withdrawn)
    }

    @Test
    fun `a fetched public claim is stored as public`() = runBlocking<Unit> {
        val claim = dev.forgesworn.skative.protocol.SkativeClaim(
            id = "pub-2", sport = "skate", trick = "ollie", context = "flat", modifiers = emptyList(), label = "Ollie",
            performed = "2026-09-20", caption = "", visibility = dev.forgesworn.skative.protocol.Visibility.PUBLIC,
            clipHash = "c".repeat(64), urls = listOf("https://example.test/c"), image = null,
        )
        relay.seed(bo.signers.requireSigner().sign(claim.toUnsigned(clock / 1000 - 10)))
        ada.pool.awaitReady()

        assertTrue(ada.feed.fetchPublicClaim("30580:${bo.pubkey}:pub-2"))

        assertTrue(assertNotNull(ada.db.remoteClaimDao().byAddress("30580:${bo.pubkey}:pub-2")).arrivedPublic)
    }

    @Test
    fun `a new public author after start has reports heard`() = runBlocking<Unit> {
        ada.pool.awaitReady()
        // Cy's public report of Bo's clip is already on the relay; Ada has never heard of Bo.
        relay.seed(
            cy.signers.requireSigner().sign(
                dev.forgesworn.skative.protocol.Nip56Report(
                    pubkey = bo.pubkey, eventId = "e".repeat(64), type = ReportType.SPAM,
                ).toUnsigned(clock / 1000 - 10),
            ),
        )
        ada.feed.start(scope)
        assertTrue(ada.seenRows().isEmpty())

        // Bo's clip turns up in the Everyone feed after start.
        publicClipOfBoOn(ada)

        withTimeout(10_000) {
            while (ada.seenRows().isEmpty()) kotlinx.coroutines.delay(50)
        }
        assertEquals(cy.pubkey, ada.seenRows().single().reporterPubkey)
        ada.feed.stop()
    }
}
