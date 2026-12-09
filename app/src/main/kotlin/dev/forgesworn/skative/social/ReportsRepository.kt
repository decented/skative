package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.data.db.MyReportEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * What a report is about (report abuse v1a, decision 4): the author, and the
 * item by its claim [address] and/or [eventId]. At least one of the two for a
 * report that can be private; with neither it is an account report, which can
 * only be public. For a friend's train use [ReportItems.key] (the clip's blob
 * hash) as [eventId].
 */
data class ReportTarget(
    val authorPubkey: String,
    val address: String? = null,
    val eventId: String? = null,
)

/**
 * What [Publisher.publishReport] would do with a report ([Publisher.previewReport]):
 * [isPrivate] means it goes to the author only; [needsItem] means it would be
 * refused ([ReportResult.NeedsItem]) because a private report has to name an item.
 */
data class ReportPreview(val isPrivate: Boolean, val needsItem: Boolean)

/** What [Publisher.publishReport] did with a report. */
sealed interface ReportResult {
    /** Queued. [edited] is true when it replaced the rider's earlier report on the same item (same [reportId]). */
    data class Queued(val reportId: String, val jobId: String, val isPrivate: Boolean, val edited: Boolean) : ReportResult

    /** Refused: the phone has made [limit] new reports in the last 24 hours. */
    data class DailyLimit(val limit: Int) : ReportResult

    /** Refused without effects: the audience differs from the preview the rider reviewed. */
    data object AudienceChanged : ReportResult

    /** Refused: a private report (a dependant's, or about a non-public item) has to name an item. */
    data object NeedsItem : ReportResult
}

/**
 * The send times of this phone's **new** reports, for the daily limit (report abuse v1a, decision 8). A list of
 * its own, not a count of `my_reports` rows: withdrawing a report deletes its row, and an edit restamps it, so
 * counting rows lets report-withdraw-report dodge the limit and makes an edit spend today's quota.
 * [dev.forgesworn.skative.data.FeedPreferences] is the production one (per phone, across riders).
 */
interface ReportQuota {
    /** How many new reports were sent at or after [sinceMs]. */
    suspend fun count(sinceMs: Long): Int

    /** Records one new report, sent at [atMs]. */
    suspend fun record(atMs: Long)
}

/** A [ReportQuota] that lives as long as the process: what a test of publishing uses. */
class InMemoryReportQuota : ReportQuota {
    private val times = java.util.concurrent.CopyOnWriteArrayList<Long>()
    override suspend fun count(sinceMs: Long): Int = times.count { it >= sinceMs }
    override suspend fun record(atMs: Long) {
        times.add(atMs)
    }
}

/**
 * The reports the rider has made, and taking them back (§35 session 7); the
 * reports made about them, and asking for a second look (report abuse v1a).
 *
 * Reports are written by [Publisher.publishReport]; this is the read side and
 * the withdrawal. Withdrawing never needs to find the outbox job: a report that
 * has not gone out yet is stopped by its send job finding the row gone. One
 * that has gone out publicly gets a NIP-09 naming the event id the send job
 * recorded; a private one gets the same report id gift-wrapped again with
 * status `withdrawn`.
 */
class ReportsRepository(
    private val db: SkativeDatabase,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Whether the rider is a dependant right now. A dependant cannot ask for a second look (M6). The container
     * reads [dev.forgesworn.skative.data.SignetStatusSync.isDependantNow], which fails closed.
     */
    private val isDependant: suspend () -> Boolean = { false },
) {

    /** The current rider's reports, newest first. Another login's are not shown. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeMine(): Flow<List<MyReportEntity>> = signers.activePubkey.flatMapLatest { pubkey ->
        if (pubkey == null) flowOf(emptyList()) else db.myReportDao().observeBy(pubkey.lowercase())
    }

    /**
     * The live reports others made about [itemKey] (the rider's own item), for
     * the clip page's "Reported as ..." line. Withdrawn ones are not listed.
     * See [ReportItems.key] for the key.
     *
     * **Unfiltered**: every sender, however new. The clip page lists
     * [ReportFilter.observeAbout] instead, which applies the stranger rule.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeAbout(itemKey: String): Flow<List<ReportSeenEntity>> = signers.activePubkey.flatMapLatest { pubkey ->
        if (pubkey == null) {
            flowOf(emptyList())
        } else {
            val me = pubkey.lowercase()
            // Only reports about the rider's own things, never the rider's reports of others.
            db.reportSeenDao().observeForItem(me, itemKey)
                .map { rows -> rows.filter { it.authorPubkey == me && it.reporterPubkey != me } }
        }
    }

    /**
     * Whether the rider has reported [authorPubkey] "a lot" this week: this
     * would be their [A_LOT_COUNT]th report (or more) about them in 7 days.
     * The report sheet warns first; sending is still allowed.
     */
    suspend fun reportedALot(authorPubkey: String): Boolean {
        val me = signers.requirePubkey().lowercase()
        return db.myReportDao().countAbout(me, authorPubkey.lowercase(), now() - WEEK_MS) >= A_LOT_COUNT - 1
    }

    /** How many reports the rider has made about [authorPubkey] in the last 7 days. */
    suspend fun reportsAboutInWeek(authorPubkey: String): Int =
        db.myReportDao().countAbout(signers.requirePubkey().lowercase(), authorPubkey.lowercase(), now() - WEEK_MS)

    /**
     * Removes the report from the list and, if it was sent, queues the request
     * that asks the relays to drop it (a public one), or the withdrawn rumor
     * for the author (a private one). Only the rider's own.
     */
    suspend fun withdraw(reportId: String) {
        val me = signers.requirePubkey().lowercase()
        // One transaction, so the send's id write-back cannot land between the
        // read and the delete: it either lands first (and the row says so) or
        // finds the row gone and queues the deletion itself.
        db.withTransaction {
            val row = db.myReportDao().byId(reportId) ?: return@withTransaction
            if (!row.authorPubkey.equals(me, ignoreCase = true)) return@withTransaction
            db.myReportDao().delete(reportId)
            // Their own report no longer hides the item for them.
            db.reportSeenDao().delete(me, "$me:$reportId")
            if (row.isPrivate) {
                publisher.publishPrivateReportWithdrawal(row)
            } else {
                row.eventId?.let { publisher.withdrawReport(reportId, it) }
            }
        }
    }

    /**
     * "Ask for a second look" (decision 10): sends the second-look rumor to the
     * reporter behind [seenReportId] (a `reports_seen` row of the rider's own
     * item). Returns false when there is nothing to send to: not the rider's
     * item, an account-only report, the rider's own report, or a dependant
     * (who cannot reach out to a reporter).
     */
    suspend fun askSecondLook(seenReportId: String, message: String): Boolean {
        if (isDependant()) return false
        val me = signers.requirePubkey().lowercase()
        val row = db.reportSeenDao().byId(me, seenReportId) ?: return false
        val key = row.itemKey ?: return false
        if (!row.authorPubkey.equals(me, ignoreCase = true) || row.reporterPubkey.equals(me, ignoreCase = true) || row.withdrawn) {
            return false
        }
        // A private report's id is `<sender>:<d>`, and `d` is the reporter's own report id; a public one has none, so the item key.
        val reportId = if (row.isPrivate) row.id.substringAfter(':') else key
        val text = message.let {
            if (it.codePointCount(0, it.length) <= dev.forgesworn.skative.protocol.SecondLook.MAX_MESSAGE) it
            else it.substring(0, it.offsetByCodePoints(0, dev.forgesworn.skative.protocol.SecondLook.MAX_MESSAGE))
        }
        publisher.publishSecondLook(row.reporterPubkey, reportId, key, text)
        return true
    }

    companion object {
        /** "A lot": the report being made is the 4th or later in a week about the same author. */
        const val A_LOT_COUNT: Int = 4

        private const val WEEK_MS: Long = 7L * 24 * 60 * 60 * 1000
    }
}
