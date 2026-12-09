package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip56Report
import dev.forgesworn.skative.protocol.PrivateReport
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ReportInbox] on its own: what it stores, and what it refuses, withdraws or files. */
class ReportInboxTest : RoomTest() {

    private var clock = 1_790_000_000_000L
    private val me = KeyGen.randomSigner()
    private val reporter = KeyGen.randomSigner()
    private val other = KeyGen.randomSigner()
    private val owner get() = me.pubkeyHex.lowercase()
    private val sender get() = reporter.pubkeyHex.lowercase()

    private fun inbox() = ReportInbox(db, FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())), now = { clock })

    private fun rumor(report: PrivateReport, at: Long): UnsignedEvent = report.toUnsigned(at)

    private fun privateReport(withdrawn: Boolean, address: String? = "30580:$owner:clip-1", to: String = owner) =
        PrivateReport(id = "r1", authorPubkey = to, address = address, type = ReportType.HARASSMENT, withdrawn = withdrawn)

    @Test
    fun `newest wins on the senders own times`() = runBlocking {
        val inbox = inbox()
        // A sender whose clock runs a day ahead: both rumors are in our future.
        val ahead = clock / 1000 + 86_400
        val withdrawal = rumor(privateReport(withdrawn = true), ahead + 60)
        val active = rumor(privateReport(withdrawn = false), ahead)

        // After a reinstall they come back in either order, at different times.
        assertEquals(ReportInbox.Outcome.STORED, inbox.onPrivateReport(withdrawal, sender, owner))
        clock += 3_600_000
        assertEquals(ReportInbox.Outcome.DUPLICATE, inbox.onPrivateReport(active, sender, owner), "older than what we hold")

        val row = db.reportSeenDao().all(owner).single()
        assertTrue(row.withdrawn, "still withdrawn")
        assertEquals(ahead + 60, row.createdAt, "the sender's own time is what is stored")
    }

    @Test
    fun `a report naming another author's claim is dropped`() = runBlocking {
        val inbox = inbox()
        val someoneElse = other.pubkeyHex.lowercase()
        // Private: p is me, a is somebody else's claim.
        val bad = rumor(privateReport(withdrawn = false, address = "30580:$someoneElse:clip-1"), clock / 1000 - 10)
        assertEquals(ReportInbox.Outcome.INVALID, inbox.onPrivateReport(bad, sender, owner))
        assertTrue(db.reportSeenDao().all(owner).isEmpty())

        // Public: p is me, a names another author's claim.
        val event = reporter.sign(
            Nip56Report(pubkey = owner, type = ReportType.SPAM, address = "30580:$someoneElse:clip-1").toUnsigned(clock / 1000 - 10),
        )
        assertEquals(ReportInbox.Outcome.INVALID, inbox.onPublicReport(event, owner))
        assertTrue(db.reportSeenDao().all(owner).isEmpty())

        // The author's own address is fine.
        val good = reporter.sign(
            Nip56Report(pubkey = owner, type = ReportType.SPAM, address = "30580:$owner:clip-1").toUnsigned(clock / 1000 - 5),
        )
        assertEquals(ReportInbox.Outcome.STORED, inbox.onPublicReport(good, owner))
    }

    @Test
    fun `an event id of another author's item is not filed under its address`() = runBlocking {
        val inbox = inbox()
        val strangerAddress = "30580:${other.pubkeyHex.lowercase()}:clip-1"
        val eventId = "c".repeat(64)
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = eventId, kind = 21, authorPubkey = other.pubkeyHex.lowercase(), createdAt = 1, title = "t", videoUrl = null,
                imageUrl = null, dim = null, durationSeconds = null, claimAddress = strangerAddress,
            ),
        )
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = "d".repeat(64), kind = 21, authorPubkey = owner, createdAt = 1, title = "t", videoUrl = null,
                imageUrl = null, dim = null, durationSeconds = null,
            ),
        )
        val event = reporter.sign(Nip56Report(pubkey = owner, eventId = eventId, type = ReportType.SPAM).toUnsigned(clock / 1000 - 10))
        assertEquals(ReportInbox.Outcome.STORED, inbox.onPublicReport(event, owner))
        assertEquals(eventId, db.reportSeenDao().all(owner).single().itemKey, "kept by event id, not the stranger's address")
    }

    private suspend fun publicReportRow(): ReportSeenEntity {
        val event = reporter.sign(Nip56Report(pubkey = owner, type = ReportType.HARASSMENT, address = "30580:$owner:clip-1").toUnsigned(clock / 1000 - 10))
        assertEquals(ReportInbox.Outcome.STORED, inbox().onPublicReport(event, owner))
        return assertNotNull(db.reportSeenDao().byId(owner, event.id))
    }

    private suspend fun deletion(by: dev.forgesworn.skative.protocol.LocalSigner, vararg ids: String) =
        by.sign(
            UnsignedEvent(
                kind = 5, createdAt = clock / 1000, tags = ids.map { listOf("e", it) } + listOf(listOf("k", "1984")),
                content = "Withdrawn",
            ),
        )

    @Test
    fun `the reporter's kind 5 withdraws their public report`() = runBlocking {
        val inbox = inbox()
        val row = publicReportRow()
        db.publicFeedDao().upsert(
            PublicFeedEntity(
                id = "d".repeat(64), kind = 21, authorPubkey = owner, createdAt = 1, title = "t", videoUrl = null,
                imageUrl = null, dim = null, durationSeconds = null,
            ),
        )

        // Somebody else's deletion naming the event does nothing.
        assertEquals(ReportInbox.Outcome.DUPLICATE, inbox.onDeletion(deletion(other, row.id), owner))
        assertEquals(false, db.reportSeenDao().byId(owner, row.id)!!.withdrawn)

        // The reporter's does.
        assertEquals(ReportInbox.Outcome.STORED, inbox.onDeletion(deletion(reporter, row.id), owner))
        assertTrue(db.reportSeenDao().byId(owner, row.id)!!.withdrawn)

        // A re-delivery of the report itself finds the row and does not revive it.
        val again = reporter.sign(Nip56Report(pubkey = owner, type = ReportType.HARASSMENT, address = "30580:$owner:clip-1").toUnsigned(clock / 1000 - 10))
        assertEquals(row.id, again.id)
        assertEquals(ReportInbox.Outcome.DUPLICATE, inbox.onPublicReport(again, owner))
        assertTrue(db.reportSeenDao().byId(owner, row.id)!!.withdrawn)
        assertNull(db.reportSeenDao().publicReporters(owner).firstOrNull(), "a withdrawn report's reporter is no longer listened for")
    }

    @Test
    fun `a kind 5 never withdraws a private report`() = runBlocking {
        val inbox = inbox()
        inbox.onPrivateReport(rumor(privateReport(withdrawn = false), clock / 1000 - 10), sender, owner)
        val row = db.reportSeenDao().all(owner).single()
        inbox.onDeletion(deletion(reporter, row.id, "f".repeat(64)), owner)
        assertEquals(false, db.reportSeenDao().byId(owner, row.id)!!.withdrawn)
    }

    @Test
    fun `the sweep drops a report received over 90 days ago`() = runBlocking {
        val inbox = inbox()
        val farFuture = clock / 1000 + 10L * 365 * 86_400
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "x", owner = owner, reporterPubkey = sender, authorPubkey = owner, itemKey = null, nipType = "other",
                skativeType = null, isPrivate = true, withdrawn = false, note = "", createdAt = farFuture,
                receivedAt = clock - 91L * 86_400_000,
            ),
        )
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = "y", owner = owner, reporterPubkey = sender, authorPubkey = owner, itemKey = null, nipType = "other",
                skativeType = null, isPrivate = true, withdrawn = false, note = "", createdAt = clock / 1000, receivedAt = clock,
            ),
        )
        inbox.sweep()
        assertEquals(listOf("y"), db.reportSeenDao().all(owner).map { it.id })
    }
}
