package dev.forgesworn.skative.social

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.MyReportEntity
import dev.forgesworn.skative.data.db.OutboxEntity
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.RelayTransport
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.TutorialWorked
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reports a rider has made, and taking them back (§35 session 7).
 *
 * A report used to be an outbox job and nothing else, so nothing named the
 * kind 1984 it published and there was nothing for a NIP-09 deletion to point
 * at. These run the real [Publisher] jobs against a fake relay so what is
 * asserted is what a relay would have been sent.
 */
class ReportsTest : RoomTest() {

    private val author = KeyGen.randomSigner()
    private val target = author.pubkeyHex.lowercase()
    private val targetEvent = "e".repeat(64)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.test")
    private val signers = loggedInSigners()
    private val me get() = signers.requirePubkey().lowercase()

    /** The publisher's clock, in milliseconds; a test moves it to stand in for a retry minutes later. */
    private var clock = 1_790_000_000_000L

    /** Whether the reporter is a dependant, as a test sets it by hand. */
    private var dependant = false

    /** When set, the reporter's answer comes from a real status reader instead, as the container's does. */
    private var dependantFrom: (suspend () -> Boolean)? = null

    /** Whether My Signet's word has been asked for since sign-in (Q1): a public report job waits for it. */
    private var stageKnown = true

    /** The phone's record of new-report send times (the daily limit), shared by every rider on it. */
    private val quota = InMemoryReportQuota()

    /** Runs [duringPublish] when the pool hands the relay an EVENT, i.e. while a job is in flight. */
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

    private fun publisher(): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("reports-test"),
            now = { clock },
            reporterIsDependant = { dependantFrom?.invoke() ?: dependant },
            reporterStageKnown = { stageKnown },
            reportQuota = quota,
        )
    }

    private class Fixture(val publisher: Publisher, val reports: ReportsRepository)

    private fun fixture(): Fixture {
        runBlocking { publicItem() }
        val publisher = publisher()
        return Fixture(publisher, ReportsRepository(db, signers, publisher, now = { clock }))
    }

    /** A public-feed row for [targetEvent], so a report of it is a public one. */
    private suspend fun publicItem(claimAddress: String? = null) {
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = targetEvent, kind = 21, authorPubkey = target, createdAt = 1, title = "t",
                videoUrl = null, imageUrl = null, dim = null, durationSeconds = null, claimAddress = claimAddress,
            ),
        )
    }

    private suspend fun Publisher.report(
        type: ReportType = ReportType.SPAM,
        note: String = "",
        pubkey: String = target,
        address: String? = null,
        eventId: String? = targetEvent,
    ): ReportResult = publishReport(ReportTarget(pubkey, address, eventId), type, note)

    private suspend fun Publisher.reportJob(
        type: ReportType = ReportType.SPAM,
        note: String = "",
        eventId: String? = targetEvent,
    ): String = (report(type, note, eventId = eventId) as ReportResult.Queued).jobId

    @Test fun `parts require signed public provenance for an open report`() = runBlocking<Unit> {
        val address = dev.forgesworn.skative.protocol.SkativePart.address(target, "part-1")
        val hash = "a".repeat(64)
        val wire = dev.forgesworn.skative.protocol.SkativePart("part-1", "Part", "skate", dev.forgesworn.skative.protocol.Visibility.FRIENDS,
            dev.forgesworn.skative.protocol.Nip71Video.Imeta("https://blossom.test/$hash", "video/mp4", hash, durationSeconds = 120.0),
            listOf(dev.forgesworn.skative.protocol.PartChapter(0, 5000, "Ollie", "skate", "ollie")),
            key = dev.forgesworn.skative.protocol.ClipCrypto.ClipKey(hash, "b".repeat(64)))
        val intake = PartIngest(db, null) { clock }
        assertTrue(intake.receive(wire.toUnsigned(100), target))
        val publisher = publisher(); val targetItem = ReportTarget(target, address, null)
        assertTrue(publisher.previewReport(targetItem).isPrivate)
        val public = wire.copy(visibility = dev.forgesworn.skative.protocol.Visibility.PUBLIC, key = null)
        val event = author.sign(public.toUnsigned(101))
        assertTrue(intake.receive(public.toUnsigned(101), target, event.id, event.toCompactJson()))
        assertFalse(publisher.previewReport(targetItem).isPrivate)
        val queued = assertIs<ReportResult.Queued>(publisher.publishReport(targetItem, ReportType.HARASSMENT, ""))
        assertFalse(queued.isPrivate)
        assertEquals(event.id, db.myReportDao().byId(queued.reportId)?.targetEventId)
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private suspend fun runJob(publisher: Publisher, jobId: String) {
        publisher.run(db.outboxDao().byId(jobId)!!.toJob()) {}
    }

    private suspend fun runQueued(publisher: Publisher, type: OutboxJobType) {
        db.outboxDao().runnable().filter { it.type == type.name }.forEach { runJob(publisher, it.id) }
    }

    @Test
    fun `a report writes a row at once, and its job sends it and records the event id`() = runBlocking {
        val f = fixture()
        pool.awaitReady()

        val jobId = f.publisher.reportJob(note = "buying followers")

        val queued = db.myReportDao().observeBy(me).first().single()
        assertEquals(target, queued.targetPubkey)
        assertEquals(targetEvent, queued.targetEventId)
        assertEquals("spam", queued.type)
        assertEquals("buying followers", queued.note)
        assertNull(queued.eventId, "nothing has gone out yet")

        runJob(f.publisher, jobId)

        val sent = relay.events().single()
        assertEquals(1984, sent.kind)
        assertEquals(sent.id, db.myReportDao().byId(queued.id)?.eventId)
    }

    @Test
    fun `withdrawing a sent report deletes the row and queues a kind 5 naming the event and its kind`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        runJob(f.publisher, f.publisher.reportJob())
        val row = db.myReportDao().observeBy(me).first().single()
        val sentId = relay.events().single().id

        f.reports.withdraw(row.id)

        assertNull(db.myReportDao().byId(row.id))
        val job = db.outboxDao().runnable().single { it.type == OutboxJobType.UNPUBLISH_REPORT.name }
        runJob(f.publisher, job.id)
        val deletion = relay.events().single { it.kind == 5 }
        assertTrue(listOf("e", sentId) in deletion.tags, "names the report's event id: ${deletion.tags}")
        assertTrue(listOf("k", "1984") in deletion.tags, "and its kind: ${deletion.tags}")
        assertEquals("Withdrawn from Skative", deletion.content)
    }

    @Test
    fun `a deletion no relay took is not finished, so it is tried again`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        runJob(f.publisher, f.publisher.reportJob(ReportType.OTHER, eventId = null))
        f.reports.withdraw(db.myReportDao().observeBy(me).first().single().id)
        relay.rejectPublishes = "blocked: no"

        val job = db.outboxDao().runnable().single { it.type == OutboxJobType.UNPUBLISH_REPORT.name }
        val outcome = runCatching { runJob(f.publisher, job.id) }

        assertTrue(outcome.isFailure, "a NIP-09 that reached nobody has withdrawn nothing")
    }

    @Test
    fun `withdrawing before the job runs means nothing is published`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val jobId = f.publisher.reportJob()
        val row = db.myReportDao().observeBy(me).first().single()

        f.reports.withdraw(row.id)
        runJob(f.publisher, jobId)

        assertTrue(relay.events().isEmpty(), "the report never went out: ${relay.events()}")
        assertTrue(
            db.outboxDao().runnable().none { it.type == OutboxJobType.UNPUBLISH_REPORT.name },
            "and there is nothing to withdraw",
        )
    }

    @Test
    fun `a row withdrawn while its job is in flight gets a kind 5 for the event just published`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val jobId = f.publisher.reportJob()
        val row = db.myReportDao().observeBy(me).first().single()
        duringPublish = { f.reports.withdraw(row.id) }

        runJob(f.publisher, jobId)
        duringPublish = null

        val sentId = relay.events().single { it.kind == 1984 }.id
        assertNull(db.myReportDao().byId(row.id), "the withdrawal stands")
        runQueued(f.publisher, OutboxJobType.UNPUBLISH_REPORT)
        val deletion = relay.events().single { it.kind == 5 }
        assertTrue(listOf("e", sentId) in deletion.tags, "takes down the report that did go out: ${deletion.tags}")
    }

    @Test
    fun `a job queued by an older build, with no report id, publishes as before`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val jobId = "legacy-job"
        db.outboxDao().upsert(
            OutboxEntity(
                id = jobId,
                type = OutboxJobType.PUBLISH_REPORT.name,
                claimId = null,
                payload = """{"pubkey":"$target","type":"spam","note":""}""",
                state = OutboxState.PENDING.name,
                attempts = 0,
                lastError = null,
                progress = 0,
                createdAt = 1,
                updatedAt = 1,
                pubkey = me,
            ),
        )

        runJob(f.publisher, jobId)

        assertEquals(1984, relay.events().single().kind)
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty())
    }

    @Test
    fun `another rider's reports are not listed`() = runBlocking {
        val f = fixture()
        db.myReportDao().upsert(
            MyReportEntity(
                id = "theirs",
                authorPubkey = "d".repeat(64),
                targetPubkey = target,
                type = "spam",
                note = "",
                createdAt = 1,
            ),
        )
        f.publisher.reportJob(ReportType.OTHER, eventId = null)

        val listed = f.reports.observeMine().first()

        assertEquals(1, listed.size)
        assertEquals(me, listed.single().authorPubkey)
        assertTrue(db.myReportDao().byId("theirs") != null, "theirs is still there, just not shown")
    }

    /**
     * Attempt one reaches a relay whose OK never comes back, so the job fails
     * and runs again. The second attempt has to be the same event, or two
     * reports are on the wire and only one is ever recorded and withdrawable.
     */
    @Test
    fun `a retried report is the same event, so it is only on the wire once`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val jobId = f.publisher.reportJob()
        val row = db.myReportDao().observeBy(me).first().single()
        clock = row.createdAt

        runJob(f.publisher, jobId)
        clock += 90_000
        runJob(f.publisher, jobId)

        val ids = relay.events().filter { it.kind == 1984 }.map { it.id }.toSet()
        assertEquals(1, ids.size, "both attempts signed one event: $ids")
        assertEquals(ids.single(), db.myReportDao().byId(row.id)?.eventId)
    }

    @Test
    fun `withdrawing somebody else's report does nothing`() = runBlocking {
        val f = fixture()
        val theirs = MyReportEntity(
            id = "theirs",
            authorPubkey = "d".repeat(64),
            targetPubkey = target,
            type = "spam",
            note = "",
            createdAt = 1,
            eventId = "f".repeat(64),
        )
        db.myReportDao().upsert(theirs)

        f.reports.withdraw("theirs")

        assertEquals(theirs, db.myReportDao().byId("theirs"), "the row is untouched")
        assertTrue(db.outboxDao().runnable().isEmpty(), "and nothing is queued")
    }

    /**
     * The send's id write-back and Withdraw race. Whichever lands first, the
     * report ends with exactly one outcome: no deletion queued when nothing
     * was recorded as sent, or one kind 5 when the event is out.
     */
    @Test
    fun `a withdraw racing the send's write-back always ends with exactly one kind 5`() = runBlocking {
        val f = fixture()
        val sent = "a".repeat(64)
        repeat(150) { i ->
            val id = "race-$i"
            db.myReportDao().upsert(
                MyReportEntity(
                    id = id,
                    authorPubkey = me,
                    targetPubkey = target,
                    type = "spam",
                    note = "",
                    createdAt = 1,
                ),
            )
            val withdraw = async(Dispatchers.Default) { f.reports.withdraw(id) }
            val recorded = async(Dispatchers.Default) { f.publisher.recordReportSent(id, sent) }
            withdraw.await()
            recorded.await()

            assertNull(db.myReportDao().byId(id), "the withdrawal stands")
            val deletions = db.outboxDao().runnable().count {
                it.type == OutboxJobType.UNPUBLISH_REPORT.name && "\"$id\"" in it.payload
            }
            assertEquals(1, deletions, "round $i: the sent event is taken down exactly once")
        }
    }

    // ---- report abuse v1a: public or private, the item, edits, limits ----------------

    private val address get() = "30580:$target:clip-1"

    private fun wrapsTo(pubkey: String) =
        relay.events().filter { it.kind == SkativeKinds.GIFT_WRAP && it.tags.any { t -> t[0] == "p" && t[1] == pubkey } }

    @Test
    fun `an adult's report of a public item is a 1984 naming address, event and author`() = runBlocking {
        val f = fixture()
        db.publicFeedDao().upsert(db.publicFeedDao().byId(targetEvent)!!.copy(claimAddress = address))
        pool.awaitReady()

        val queued = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, eventId = targetEvent))
        assertEquals(false, queued.isPrivate)
        runJob(f.publisher, queued.jobId)

        val sent = relay.events().single()
        assertEquals(1984, sent.kind)
        assertTrue(listOf("a", address, "other") in sent.tags, "names the claim: ${sent.tags}")
        assertTrue(listOf("e", targetEvent, "other") in sent.tags, "and the event: ${sent.tags}")
        assertTrue(listOf("p", target, "other") in sent.tags)
        assertTrue(listOf("l", "harassment", "skative-type") in sent.tags, "and the label: ${sent.tags}")
        val row = db.myReportDao().byId(queued.reportId)!!
        assertEquals(address, row.targetAddress)
        assertEquals("harassment", row.type)
        assertEquals("harassment", row.skativeType)
        assertEquals(false, row.isPrivate)
    }

    @Test
    fun `a non-public item or a dependant's report is a private wrap, never a 1984`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        // An item nothing public says exists (a friend's gift-wrapped clip, by address).
        val friendsAddress = "30580:$target:friends-clip"
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY, "hm", address = friendsAddress, eventId = null))
        assertEquals(true, first.isPrivate)
        runJob(f.publisher, first.jobId)

        // A dependant reporting a public item: still private.
        dependant = true
        val second = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM))
        assertEquals(true, second.isPrivate)
        runJob(f.publisher, second.jobId)

        assertTrue(relay.events().none { it.kind == 1984 }, "nothing public: ${relay.events().map { it.kind }}")
        assertEquals(2, wrapsTo(target).size, "both went to the author, wrapped")
        assertEquals(friendsAddress, db.myReportDao().byId(first.reportId)!!.targetAddress)
        assertTrue(db.myReportDao().byId(first.reportId)!!.isPrivate)
    }

    @Test
    fun `a known dependant whose guardian's newer record is unreadable still reports privately`() = runBlocking {
        val f = fixture()
        db.publicFeedDao().upsert(db.publicFeedDao().byId(targetEvent)!!.copy(claimAddress = address))
        pool.awaitReady()
        val guardian = KeyGen.randomSigner()
        val child = dev.forgesworn.skative.data.childPairedTo(guardian)
        val sync = dev.forgesworn.skative.data.SignetStatusSync(
            child,
            dev.forgesworn.skative.data.StatusTestRelays(),
            dev.forgesworn.skative.data.StatusTestCache(),
        )
        sync.refreshOnce()
        sync.ingest(dev.forgesworn.skative.data.guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 100), child.transportSigner)
        sync.ingest(
            dev.forgesworn.skative.data.guardianStatus(guardian, child.transportPubkey, "full-control", createdAt = 200, version = 99),
            child.transportSigner,
        )
        dependantFrom = { sync.isDependantNow() }

        val queued = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, eventId = targetEvent))
        assertEquals(true, queued.isPrivate, "the unreadable record is not an adult's")
        runJob(f.publisher, queued.jobId)
        assertTrue(relay.events().none { it.kind == 1984 }, "nothing public: ${relay.events().map { it.kind }}")
        assertEquals(1, wrapsTo(target).size, "the author alone is told, wrapped")
    }

    @Test
    fun `a stranger's row naming a friends-only claim keeps a report private`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val friendsAddress = "30580:$target:friends-clip"
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))
        // A cached NIP-71 by someone else whose `a` tag names the author's private claim (an old row,
        // from before the mapping dropped foreign addresses).
        val stranger = KeyGen.randomSigner().pubkeyHex.lowercase()
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = "d".repeat(64), kind = 21, authorPubkey = stranger, createdAt = 5, title = "t",
                videoUrl = null, imageUrl = null, dim = null, durationSeconds = null, claimAddress = friendsAddress,
            ),
        )

        val queued = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, address = friendsAddress, eventId = null))
        assertEquals(true, queued.isPrivate, "no public 1984 for a private claim")
        assertEquals(ReportPreview(isPrivate = true, needsItem = false), f.publisher.previewReport(ReportTarget(target, friendsAddress, null)))
        runJob(f.publisher, queued.jobId)
        assertTrue(relay.events().none { it.kind == 1984 }, "nothing public: ${relay.events().map { it.kind }}")
        assertEquals(1, wrapsTo(target).size)
        assertNull(db.myReportDao().byId(queued.reportId)!!.targetEventId, "and the stranger's event id is not named")
    }

    @Test
    fun `an address of another author is treated as absent`() = runBlocking {
        val f = fixture()
        val someoneElse = KeyGen.randomSigner().pubkeyHex.lowercase()
        // Reporting the public event (author = target) with an address that is someone else's: the address is dropped.
        val queued = assertIs<ReportResult.Queued>(f.publisher.report(address = "30580:$someoneElse:clip-1", eventId = targetEvent))
        val row = db.myReportDao().byId(queued.reportId)!!
        assertNull(row.targetAddress)
        assertEquals(targetEvent, row.targetEventId)
    }

    @Test
    fun `a public report waits for the stage, then a dependant's turns private`() = runBlocking {
        val f = fixture()
        db.publicFeedDao().upsert(db.publicFeedDao().byId(targetEvent)!!.copy(claimAddress = address))
        pool.awaitReady()
        // A fresh install: its null stage reads as an adult, so the tap queues a public report.
        stageKnown = false
        val queued = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, "mean", eventId = targetEvent))
        assertEquals(false, queued.isPrivate)

        // The job runs before My Signet has been asked: it must wait (fail, to be retried), sending nothing.
        assertTrue(runCatching { runJob(f.publisher, queued.jobId) }.isFailure)
        assertTrue(relay.events().isEmpty(), "nothing sent while the stage is unknown: ${relay.events().map { it.kind }}")
        assertNull(db.myReportDao().byId(queued.reportId)!!.eventId)

        // The record lands: the rider is a dependant. The same job now sends the private report instead.
        stageKnown = true
        dependant = true
        runJob(f.publisher, queued.jobId)
        assertTrue(relay.events().none { it.kind == 1984 }, "no public 1984: ${relay.events().map { it.kind }}")
        val row = db.myReportDao().byId(queued.reportId)!!
        assertTrue(row.isPrivate)
        assertNull(row.eventId)
        assertTrue(db.reportSeenDao().byId(me, "$me:${queued.reportId}")!!.isPrivate, "and its own seen row")
        runQueued(f.publisher, OutboxJobType.PUBLISH_PRIVATE_REPORT)
        assertEquals(1, wrapsTo(target).size, "the author alone is told, wrapped")
    }

    @Test
    fun `a public report goes out once the stage is known`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        stageKnown = false
        val jobId = f.publisher.reportJob(ReportType.SPAM)
        assertTrue(runCatching { runJob(f.publisher, jobId) }.isFailure)
        stageKnown = true
        runJob(f.publisher, jobId)
        assertEquals(1, relay.events().count { it.kind == 1984 })
    }

    @Test
    fun `a public report held for the stage costs the outbox no attempts`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        stageKnown = false
        val jobId = f.publisher.reportJob(ReportType.SPAM)
        val store = RoomOutboxStore(db)
        val processor = OutboxProcessor(store, activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
            f.publisher.run(job, progress)
        }

        // Far more polls than the outbox has attempts (five): each puts the job straight back, unspent. A pass runs
        // each runnable job once, so the wait is paced by the poll, never a spin.
        repeat(8) {
            assertEquals(0, processor.runPending())
            val held = store.byId(jobId)!!
            assertEquals(OutboxState.PENDING, held.state)
            assertEquals(0, held.attempts, "a wait for My Signet's word is not an attempt")
        }
        assertTrue(relay.events().isEmpty(), "and nothing is sent meanwhile")

        stageKnown = true
        assertEquals(1, processor.runPending())
        assertEquals(OutboxState.DONE, store.byId(jobId)!!.state)
        assertEquals(1, relay.events().count { it.kind == 1984 })
    }

    @Test
    fun `a dependant's queued account-only report is dropped`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val queued = assertIs<ReportResult.Queued>(f.publisher.report(eventId = null))
        assertEquals(false, queued.isPrivate)
        dependant = true

        runJob(f.publisher, queued.jobId)

        assertTrue(relay.events().isEmpty())
        assertNull(db.myReportDao().byId(queued.reportId), "no private form for an account report: the row is gone")
        assertNull(db.reportSeenDao().byId(me, "$me:${queued.reportId}"))
    }

    @Test
    fun `an edit racing a public send takes the old event down`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM))
        var edited: ReportResult.Queued? = null
        duringPublish = {
            duringPublish = null
            clock += 60_000
            edited = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT))
        }

        runJob(f.publisher, first.jobId)

        val oldEvent = relay.events().single { it.kind == 1984 }.id
        assertNull(db.myReportDao().byId(first.reportId)!!.eventId, "the old event is not recorded on the edited row")
        val deletion = db.outboxDao().runnable().single { it.type == OutboxJobType.UNPUBLISH_REPORT.name }
        assertTrue(oldEvent in deletion.payload, "the old event is withdrawn: ${deletion.payload}")

        runJob(f.publisher, edited!!.jobId)
        val newEvent = relay.events().last { it.kind == 1984 }.id
        assertNotEquals(oldEvent, newEvent)
        assertEquals(newEvent, db.myReportDao().byId(first.reportId)!!.eventId)
    }

    @Test
    fun `a superseded private send is skipped`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val friendsAddress = "30580:$target:friends-clip"
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY, address = friendsAddress, eventId = null))
        clock += 60_000
        assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, address = friendsAddress, eventId = null))

        runJob(f.publisher, first.jobId)
        assertTrue(wrapsTo(target).isEmpty(), "the superseded private job sends nothing")
        runQueued(f.publisher, OutboxJobType.PUBLISH_PRIVATE_REPORT)
        assertEquals(1, wrapsTo(target).size, "the edit's job does")
    }

    @Test
    fun `a signed public remote claim reports publicly, a wrapped one privately`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val publicAddress = "30580:$target:public-clip"
        val wrappedAddress = "30580:$target:wrapped-clip"
        db.remoteClaimDao().upsert(remoteClaim(publicAddress, arrivedPublic = true, eventId = "b".repeat(64)))
        db.remoteClaimDao().upsert(remoteClaim(wrappedAddress, arrivedPublic = false))

        val a = assertIs<ReportResult.Queued>(f.publisher.report(address = publicAddress, eventId = null))
        val b = assertIs<ReportResult.Queued>(f.publisher.report(address = wrappedAddress, eventId = null))

        assertEquals(false, a.isPrivate)
        assertEquals(true, b.isPrivate)
        assertEquals("b".repeat(64), db.myReportDao().byId(a.reportId)!!.targetEventId, "the signed event id is carried")
    }

    @Test
    fun `the preview says what publishing would do, so the sheet can tell the rider`() = runBlocking {
        val f = fixture()
        db.publicFeedDao().upsert(db.publicFeedDao().byId(targetEvent)!!.copy(claimAddress = address))
        val friendsAddress = "30580:$target:friends-clip"
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))

        // An adult, a public item: public. A wrapped friend's clip: private.
        assertEquals(ReportPreview(isPrivate = false, needsItem = false), f.publisher.previewReport(ReportTarget(target, address, targetEvent)))
        assertEquals(ReportPreview(isPrivate = true, needsItem = false), f.publisher.previewReport(ReportTarget(target, friendsAddress, null)))
        // An account with no item can be public (an adult) ...
        assertEquals(ReportPreview(isPrivate = false, needsItem = false), f.publisher.previewReport(ReportTarget(target)))
        // ... but a dependant's is always private, so with no item it is refused.
        dependant = true
        assertEquals(ReportPreview(isPrivate = true, needsItem = false), f.publisher.previewReport(ReportTarget(target, address, targetEvent)))
        assertEquals(ReportPreview(isPrivate = true, needsItem = true), f.publisher.previewReport(ReportTarget(target)))
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty(), "previewing writes nothing")
    }

    @Test
    fun `a private preview cannot silently become a public report and reconfirmation queues it`() = runBlocking {
        val f = fixture()
        val friendsAddress = "30580:$target:friends-clip"
        val reportTarget = ReportTarget(target, friendsAddress)
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))
        val reviewed = f.publisher.previewReport(reportTarget)
        assertTrue(reviewed.isPrivate)
        val jobsBefore = db.outboxDao().runnable()
        val quotaBefore = quota.count(clock - 24L * 3600 * 1000)

        // A signed public copy arrives while the rider is reading the sheet.
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = true, eventId = "b".repeat(64)))
        assertEquals(
            ReportResult.AudienceChanged,
            f.publisher.publishReport(reportTarget, ReportType.HARASSMENT, "reviewed as private", expectedPreview = reviewed),
        )
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty(), "no saved report")
        assertTrue(db.reportSeenDao().all(me).isEmpty(), "no local filter effects")
        assertEquals(jobsBefore, db.outboxDao().runnable(), "no queued send or retraction")
        assertEquals(quotaBefore, quota.count(clock - 24L * 3600 * 1000), "no quota spent")

        val refreshed = f.publisher.previewReport(reportTarget)
        assertFalse(refreshed.isPrivate)
        // Only a second explicit send after reviewing the new audience succeeds.
        val queued = assertIs<ReportResult.Queued>(
            f.publisher.publishReport(reportTarget, ReportType.HARASSMENT, "reviewed as public", expectedPreview = refreshed),
        )
        assertFalse(queued.isPrivate)
        assertEquals(OutboxJobType.PUBLISH_REPORT.name, db.outboxDao().byId(queued.jobId)!!.type)
        assertEquals(quotaBefore + 1, quota.count(clock - 24L * 3600 * 1000))
        assertEquals("reviewed as public", db.myReportDao().byId(queued.reportId)!!.note)
    }

    @Test
    fun `a changed audience refuses an edit without replacing or retracting the existing report`() = runBlocking {
        val f = fixture()
        val friendsAddress = "30580:$target:friends-clip"
        val reportTarget = ReportTarget(target, friendsAddress)
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = false))
        val reviewed = f.publisher.previewReport(reportTarget)
        val original = assertIs<ReportResult.Queued>(
            f.publisher.publishReport(reportTarget, ReportType.SPAM, "original", expectedPreview = reviewed),
        )
        val rowBefore = db.myReportDao().byId(original.reportId)
        val seenBefore = db.reportSeenDao().all(me)
        val jobsBefore = db.outboxDao().runnable()
        val quotaBefore = quota.count(clock - 24L * 3600 * 1000)
        db.remoteClaimDao().upsert(remoteClaim(friendsAddress, arrivedPublic = true, eventId = "b".repeat(64)))

        assertEquals(
            ReportResult.AudienceChanged,
            f.publisher.publishReport(reportTarget, ReportType.HARASSMENT, "edited", expectedPreview = reviewed),
        )
        assertEquals(rowBefore, db.myReportDao().byId(original.reportId))
        assertEquals(seenBefore, db.reportSeenDao().all(me))
        assertEquals(jobsBefore, db.outboxDao().runnable(), "no private withdrawal or replacement queued")
        assertEquals(quotaBefore, quota.count(clock - 24L * 3600 * 1000))
    }

    @Test
    fun `a newly supervised reporter must review the changed private audience`() = runBlocking {
        val f = fixture()
        val reportTarget = ReportTarget(target, eventId = targetEvent)
        val reviewed = f.publisher.previewReport(reportTarget)
        assertFalse(reviewed.isPrivate)
        val jobsBefore = db.outboxDao().runnable()
        dependant = true

        assertEquals(
            ReportResult.AudienceChanged,
            f.publisher.publishReport(reportTarget, ReportType.SPAM, "", expectedPreview = reviewed),
        )
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty())
        assertTrue(db.reportSeenDao().all(me).isEmpty())
        assertEquals(jobsBefore, db.outboxDao().runnable())
        assertEquals(0, quota.count(clock - 24L * 3600 * 1000))

        val refreshed = f.publisher.previewReport(reportTarget)
        assertTrue(refreshed.isPrivate)
        val queued = assertIs<ReportResult.Queued>(
            f.publisher.publishReport(reportTarget, ReportType.SPAM, "", expectedPreview = refreshed),
        )
        assertTrue(queued.isPrivate)
        assertEquals(OutboxJobType.PUBLISH_PRIVATE_REPORT.name, db.outboxDao().byId(queued.jobId)!!.type)
        assertEquals(1, quota.count(clock - 24L * 3600 * 1000))
    }

    @Test
    fun `a dependant's account report with no item is refused`() = runBlocking {
        val f = fixture()
        dependant = true

        assertEquals(ReportResult.NeedsItem, f.publisher.report(eventId = null))
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty())
    }

    @Test
    fun `a report writes the rider's own reports_seen row at once`() = runBlocking {
        val f = fixture()
        val q = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY))

        val seen = db.reportSeenDao().byId(me, "$me:${q.reportId}")!!
        assertEquals(me, seen.reporterPubkey)
        assertEquals(target, seen.authorPubkey)
        assertEquals(targetEvent, seen.itemKey)
        assertEquals("nudity", seen.nipType)
        assertEquals(false, seen.withdrawn)

        f.reports.withdraw(q.reportId)
        assertNull(db.reportSeenDao().byId(me, "$me:${q.reportId}"))
    }

    @Test
    fun `a second report on the same item edits the first and takes the sent one down`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, "one"))
        runJob(f.publisher, first.jobId)
        val firstEvent = relay.events().single { it.kind == 1984 }.id

        clock += 5_000
        val second = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY, "two"))

        assertEquals(first.reportId, second.reportId, "the same report, edited")
        assertEquals(true, second.edited)
        val rows = db.myReportDao().observeBy(me).first()
        assertEquals(1, rows.size)
        assertEquals("nudity", rows.single().type)
        assertEquals("two", rows.single().note)
        assertNull(rows.single().eventId, "the edit has not gone out yet")
        assertEquals("nudity", db.reportSeenDao().byId(me, "$me:${first.reportId}")!!.nipType)

        runQueued(f.publisher, OutboxJobType.UNPUBLISH_REPORT)
        runJob(f.publisher, second.jobId)
        val deletion = relay.events().single { it.kind == 5 }
        assertTrue(listOf("e", firstEvent) in deletion.tags, "the superseded event is withdrawn: ${deletion.tags}")
        val secondEvent = relay.events().last { it.kind == 1984 }
        assertNotEquals(firstEvent, secondEvent.id)
        assertEquals(secondEvent.id, db.myReportDao().byId(first.reportId)!!.eventId)
    }

    @Test
    fun `an edit made before the first send leaves only the edit to send`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM))
        clock += 5_000
        val second = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY))

        runJob(f.publisher, first.jobId)
        runJob(f.publisher, second.jobId)

        val sent = relay.events().filter { it.kind == 1984 }
        assertEquals(1, sent.size, "the stale job sent nothing: ${sent.map { it.tags }}")
        assertTrue(sent.single().tags.any { it == listOf("e", targetEvent, "nudity") })
    }

    @Test
    fun `the eleventh new report in a day is refused across riders, an edit is not new`() = runBlocking {
        val f = fixture()
        // Ten new reports today from this phone (another rider's, say).
        repeat(10) { i -> quota.record(clock - 1_000L * i) }

        val refused = f.publisher.report(ReportType.SPAM)
        assertEquals(ReportResult.DailyLimit(10), refused)
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty(), "nothing was written")

        // A day later the oldest have aged out.
        clock += 24L * 3600 * 1000 - 5_000
        val ok = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM))
        // And editing a row is not a new report: still allowed at the limit.
        repeat(3) { quota.record(clock) }
        assertEquals(ReportResult.DailyLimit(10), f.publisher.report(ReportType.SPAM, eventId = "%064x".format(999)))
        val edited = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY))
        assertEquals(ok.reportId, edited.reportId)
    }

    @Test
    fun `withdrawing gives no quota back, an edit spends none`() = runBlocking {
        val f = fixture()
        // Report and withdraw ten times: every one was a new report, so the eleventh is refused.
        repeat(10) { i ->
            val q = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, eventId = "%064x".format(i + 1)))
            f.reports.withdraw(q.reportId)
        }
        assertTrue(db.myReportDao().observeBy(me).first().isEmpty(), "every row was deleted")
        assertEquals(ReportResult.DailyLimit(10), f.publisher.report(ReportType.SPAM, eventId = "%064x".format(99)))

        // Editing an old report in a later day is not a new one: it takes no quota.
        clock += 2L * 24 * 3600 * 1000
        val first = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, eventId = "%064x".format(1)))
        repeat(9) { i -> assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, eventId = "%064x".format(i + 2))) }
        repeat(5) {
            clock += 1_000
            assertEquals(first.reportId, assertIs<ReportResult.Queued>(f.publisher.report(ReportType.NUDITY, eventId = "%064x".format(1))).reportId)
        }
        assertEquals(ReportResult.DailyLimit(10), f.publisher.report(ReportType.SPAM, eventId = "%064x".format(500)))
    }

    @Test
    fun `a dependant cannot ask for a second look`() = runBlocking {
        val f = fixture()
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "${"b".repeat(64)}:r1", owner = me, reporterPubkey = "b".repeat(64), authorPubkey = me,
                itemKey = "30580:$me:clip", nipType = "other", skativeType = null, isPrivate = true, withdrawn = false,
                note = "", createdAt = 1, receivedAt = 1,
            ),
        )
        val asDependant = ReportsRepository(db, signers, f.publisher, now = { clock }, isDependant = { true })
        assertFalse(asDependant.askSecondLook("${"b".repeat(64)}:r1", "hi"))
        assertTrue(db.outboxDao().runnable().none { it.type == OutboxJobType.PUBLISH_SECOND_LOOK.name })
        assertTrue(f.reports.askSecondLook("${"b".repeat(64)}:r1", "hi"), "an adult can")
    }

    @Test
    fun `a second look at a tutorial names its address`() = runBlocking {
        val f = fixture()
        val address = TutorialWorked.address(me, "t1")
        val reporter = "b".repeat(64)
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "$reporter:r1", owner = me, reporterPubkey = reporter, authorPubkey = me,
                itemKey = address, nipType = "other", skativeType = null, isPrivate = true, withdrawn = false,
                note = "", createdAt = 1, receivedAt = 1,
            ),
        )

        assertTrue(f.reports.askSecondLook("$reporter:r1", "it is a trick tip"))

        val job = db.outboxDao().runnable().single { it.type == OutboxJobType.PUBLISH_SECOND_LOOK.name }
        val payload = Json.parseToJsonElement(job.payload).jsonObject
        assertEquals(address, payload["address"]?.jsonPrimitive?.content)
        assertEquals(reporter, payload["to"]?.jsonPrimitive?.content)
        assertEquals("r1", payload["id"]?.jsonPrimitive?.content, "the reporter's own report id")
    }

    @Test
    fun `a fourth report of one author in a week is flagged, and still allowed`() = runBlocking {
        val f = fixture()
        repeat(3) { i ->
            assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, eventId = "%064x".format(i + 1)))
            assertEquals(i + 1 >= 3, f.reports.reportedALot(target), "after ${i + 1} reports")
        }
        assertEquals(3, f.reports.reportsAboutInWeek(target))
        assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM, eventId = "%064x".format(4)))
        // A week later it has gone.
        clock += 8L * 24 * 3600 * 1000
        assertEquals(false, f.reports.reportedALot(target))
    }

    @Test
    fun `withdrawing a private report sends the same id as withdrawn, and no kind 5`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        dependant = true
        val q = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.HARASSMENT, "mean"))
        runJob(f.publisher, q.jobId)
        val before = wrapsTo(target).single()

        clock += 5_000
        f.reports.withdraw(q.reportId)

        assertNull(db.myReportDao().byId(q.reportId))
        assertTrue(db.outboxDao().runnable().none { it.type == OutboxJobType.UNPUBLISH_REPORT.name }, "a private report has no NIP-09")
        val job = db.outboxDao().runnable().single { it.type == OutboxJobType.PUBLISH_PRIVATE_REPORT.name && "withdrawn\":\"true" in it.payload }
        assertTrue("\"withdrawn\":\"true\"" in job.payload && q.reportId in job.payload, job.payload)
        runJob(f.publisher, job.id)
        assertEquals(2, wrapsTo(target).size, "the withdrawal is a second wrap to the author")
        assertNotEquals(before.id, wrapsTo(target).last().id)
        assertTrue(relay.events().none { it.kind == 5 })
    }

    @Test
    fun `a private report withdrawn before it went sends no report`() = runBlocking {
        val f = fixture()
        pool.awaitReady()
        dependant = true
        val q = assertIs<ReportResult.Queued>(f.publisher.report(ReportType.SPAM))

        f.reports.withdraw(q.reportId)
        runJob(f.publisher, q.jobId)

        assertTrue(wrapsTo(target).isEmpty(), "the report itself never went")
    }

    private fun remoteClaim(address: String, arrivedPublic: Boolean, eventId: String? = null) = RemoteClaimEntity(
        address = address, authorPubkey = target, claimId = address.substringAfterLast(':'), eventId = eventId,
        eventJson = "{}", sport = "skate", trickId = "ollie", contextId = null, modifierIds = "", label = null,
        performed = null, caption = "", visibility = "friends", clipHash = null, clipUrl = null, imageUrl = null,
        contentHash = "h", contentKeyHex = null, chunkSize = null, createdAt = 1, receivedAt = 1,
        arrivedPublic = arrivedPublic,
    )
}
