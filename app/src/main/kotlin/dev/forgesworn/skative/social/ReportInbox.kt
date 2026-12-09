package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.SeenPubkeyEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.protocol.FilterItem
import dev.forgesworn.skative.protocol.Nip56Report
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.PrivateReport
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.SecondLook
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.UnsignedEvent

/** When this app first saw a pubkey (report abuse v1a, decision 6). Insert-or-ignore: the first sighting stands. */
object SeenPubkeys {
    suspend fun note(db: SkativeDatabase, pubkey: String, nowMs: Long) {
        if (pubkey.isBlank()) return
        db.seenPubkeyDao().insertIgnore(SeenPubkeyEntity(pubkey = pubkey.lowercase(), firstSeenAt = nowMs))
    }
}

/**
 * How an item is keyed everywhere a report names it (report abuse v1a,
 * decision 4): the claim address if it has one, else the event id.
 */
object ReportItems {
    private val EVENT_ID = Regex("^[0-9a-fA-F]{64}$")

    /** The key for an item known by [address] and/or [eventId], or null when neither is usable. */
    fun key(address: String?, eventId: String?): String? =
        address?.let { SkativeClaim.normaliseAddress(it) }
            ?: eventId?.takeIf { EVENT_ID.matches(it) }?.lowercase()

    /**
     * The key of an item in the Friends feed. A claim's is its address. A
     * friend's **train** has no event id and no claim address (its feed address
     * is `train:<id>`), so it is keyed by its clip's blob hash, which is a
     * 64-hex string both ends know: the sender names it with `e`, the author
     * recognises it as their own train's blob.
     */
    fun key(claim: RemoteClaim): String =
        if (claim.isTrain) claim.clipHash?.lowercase() ?: claim.address else SkativeClaim.normaliseAddress(claim.address) ?: claim.address

    /** The key of a public-feed row: its claim address when it names one, else its event id. */
    fun key(row: dev.forgesworn.skative.data.db.PublicFeedEntity): String =
        key(row.claimAddress, row.id) ?: row.id

    /** What the filter judges for a Friends-feed item (see [key]). */
    fun filterItem(claim: RemoteClaim): FilterItem =
        FilterItem(key(claim), claim.authorPubkey, claim.contentWarningU18)

    /** What the filter judges for an Everyone-feed row (see [key]). */
    fun filterItem(row: dev.forgesworn.skative.data.db.PublicFeedEntity): FilterItem =
        FilterItem(key(row), row.authorPubkey, row.contentWarningU18)

    /**
     * What a report about a Friends-feed item names: a claim's address, or for
     * a friend's train its clip's blob hash as the event id (a train has no
     * claim address of its own).
     */
    fun target(claim: RemoteClaim): ReportTarget =
        if (claim.isTrain) ReportTarget(claim.authorPubkey, eventId = key(claim))
        else ReportTarget(claim.authorPubkey, address = key(claim))

    /** What a report about an Everyone-feed row names: its claim address if it has one, and its event id. */
    fun target(row: dev.forgesworn.skative.data.db.PublicFeedEntity): ReportTarget =
        ReportTarget(row.authorPubkey, address = row.claimAddress, eventId = row.id)

    /**
     * The key of an uploaded tutorial (§29a): its address, `30596:<author>:<d>`,
     * which every report, filter verdict and "worked for me" about it uses. The
     * blob hash is never the key.
     */
    fun key(tutorial: UploadedTutorialItem): String = SkativeClaim.normaliseAddress(tutorial.address) ?: tutorial.address

    /** What the filter judges for an uploaded tutorial (see [key]). */
    fun filterItem(tutorial: UploadedTutorialItem): FilterItem =
        FilterItem(key(tutorial), tutorial.authorPubkey, tutorial.notForU18)

    /** What a report about an uploaded tutorial names: its address, with its author. Never public: it has no public copy. */
    fun target(tutorial: UploadedTutorialItem): ReportTarget =
        ReportTarget(tutorial.authorPubkey, address = key(tutorial))

    /** A [dev.forgesworn.skative.protocol.PrivateReport] / [SecondLook] names an address or an event id: which, for [itemKey]. */
    fun isAddress(itemKey: String): Boolean = itemKey.contains(':')
}

/**
 * What the app does with the reports that reach it (report abuse v1a,
 * "Ingest"): a public kind 1984 off the relays, a private report or a second
 * look out of a gift wrap. [FeedSync] hands it each; it stores them for
 * [ReportFilter] and for the reported rider's own page.
 */
class ReportInbox(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
    private val now: () -> Long = System::currentTimeMillis,
) {

    /** What came of one report. */
    enum class Outcome { STORED, DUPLICATE, INVALID }

    suspend fun noteSeen(pubkey: String) = SeenPubkeys.note(db, pubkey, now())

    /**
     * The retention sweep: reports older than 90 days, and "It's fine"
     * overrides with no report left behind them. Strikes and `seen_pubkeys`
     * stay: a strike is the rider's own record, and a pubkey missing from
     * `seen_pubkeys` would read as never seen and stop counting.
     */
    suspend fun sweep() {
        db.reportSeenDao().pruneOlderThan(now() / 1000 - RETENTION_SECONDS)
        db.reportOverrideDao().pruneOrphans()
    }

    /**
     * A public report off the relays. Kept when it names [me], a friend, or an
     * author of something cached from the open feed; dropped otherwise. The
     * rider's own are never read back from a relay (the sending path wrote
     * theirs, and a withdrawn one must stay withdrawn).
     */
    suspend fun onPublicReport(event: NostrEvent, me: String): Outcome {
        val report = Nip56Report.parse(event) ?: return Outcome.INVALID
        val owner = me.lowercase()
        val reporter = event.pubkey.lowercase()
        val author = report.pubkey.lowercase()
        if (reporter == owner) return Outcome.DUPLICATE
        if (author == reporter) return Outcome.INVALID
        val relevant = author == owner || friends.friend(author) != null || db.publicFeedDao().countByAuthor(author) > 0
        if (!relevant) return Outcome.INVALID
        // A report naming a cached item by its event id is filed under the item's key (its claim address).
        if (namesAnotherAuthor(report.address, author)) return Outcome.INVALID
        val itemKey = itemKeyFor(report.address, report.eventId, author)
        if (db.reportSeenDao().byId(owner, event.id) != null) return Outcome.DUPLICATE
        if (!roomFor(owner, reporter)) return Outcome.INVALID
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = event.id,
                owner = owner,
                reporterPubkey = reporter,
                authorPubkey = author,
                itemKey = itemKey,
                nipType = report.type.nipValue,
                skativeType = report.type.label,
                isPrivate = false,
                withdrawn = false,
                note = cutNote(report.note),
                createdAt = event.createdAt,
                receivedAt = now(),
            ),
        )
        noteSeen(reporter)
        return Outcome.STORED
    }

    /**
     * A private report out of a gift wrap (kind 30594). Accepted from anyone,
     * and only if it names [me] as the author: who sent it decides how it
     * counts. The newest rumor per (sender, `d`) wins; a withdrawal replaces
     * the report and stays, so an older copy arriving late cannot revive it.
     */
    suspend fun onPrivateReport(rumor: UnsignedEvent, sender: String, me: String): Outcome {
        val report = PrivateReport.parse(rumor) ?: return Outcome.INVALID
        val owner = me.lowercase()
        val reporter = sender.lowercase()
        if (!report.authorPubkey.equals(owner, ignoreCase = true)) return Outcome.INVALID
        if (reporter == owner) return Outcome.INVALID
        val id = "$reporter:${report.id}"
        // The sender's own time, unclamped: newest-wins compares like with like. The clamp to our clock is where
        // windows are judged (ReportFilter).
        val at = rumor.createdAt
        val existing = db.reportSeenDao().byId(owner, id)
        if (existing != null) {
            // Newest wins; at a tie the withdrawal does.
            val newer = at > existing.createdAt || (at == existing.createdAt && report.withdrawn && !existing.withdrawn)
            if (!newer) return Outcome.DUPLICATE
        } else if (!roomFor(owner, reporter)) {
            return Outcome.INVALID
        }
        if (namesAnotherAuthor(report.address, owner)) return Outcome.INVALID
        val key = itemKeyFor(report.address, report.eventId, owner)
        db.reportSeenDao().upsert(
            ReportSeenEntity(
                id = id,
                owner = owner,
                reporterPubkey = reporter,
                authorPubkey = owner,
                itemKey = key,
                nipType = report.type.nipValue,
                skativeType = report.type.label,
                isPrivate = true,
                withdrawn = report.withdrawn,
                note = cutNote(report.note),
                createdAt = at,
                receivedAt = now(),
            ),
        )
        noteSeen(reporter)
        return Outcome.STORED
    }

    /**
     * A second-look request (kind 30595). Accepted only from the rider the
     * reporter reported, and only if it matches one of the reporter's own
     * `my_reports` rows (by report id, or by the item): a stranger asking about
     * a report this phone never made is dropped.
     */
    suspend fun onSecondLook(rumor: UnsignedEvent, sender: String, me: String): Outcome {
        val ask = SecondLook.parse(rumor) ?: return Outcome.INVALID
        val key = ReportItems.key(ask.address, ask.eventId) ?: return Outcome.INVALID
        val row = db.myReportDao().forSecondLook(me.lowercase(), sender.lowercase(), ask.id, key)
            ?: return Outcome.INVALID
        // A mismatch of item with a matching id is somebody else's report.
        val rowKey = ReportItems.key(row.targetAddress, row.targetEventId)
        if (rowKey != null && rowKey != key && row.id != ask.id) return Outcome.INVALID
        if (row.secondLookAt != null) return Outcome.DUPLICATE
        db.myReportDao().setSecondLookAt(row.id, now())
        return Outcome.STORED
    }

    /** A report whose `a` names a claim by someone other than the `p` it reports is dropped whole: it would count toward a tally it is not about. */
    private fun namesAnotherAuthor(address: String?, author: String): Boolean {
        val named = address?.let { SkativeClaim.parseAddress(it) }?.second ?: return false
        return !named.equals(author, ignoreCase = true)
    }

    /**
     * The key a report is filed under. An event id of a cached public
     * item **by [author]** is filed under that item's claim address.
     */
    private suspend fun itemKeyFor(address: String?, eventId: String?, author: String): String? {
        val key = ReportItems.key(address, eventId) ?: return null
        if (ReportItems.isAddress(key)) return key
        val row = db.publicFeedDao().byId(key)?.takeIf { it.authorPubkey.equals(author, ignoreCase = true) }
        return row?.claimAddress
            ?.let { SkativeClaim.normaliseAddress(it) }
            ?.takeIf { SkativeClaim.parseAddress(it)?.second.equals(author, ignoreCase = true) }
            ?: key
    }

    /**
     * A kind 5 off the relays: a reporter withdrawing a public report we hold (NIP-09). Each `e` tag that names a
     * non-private row **by that reporter** flags the row withdrawn. The row stays, so [onPublicReport]'s duplicate
     * check stops a re-delivery of the report reviving it. A kind 5 by anyone else changes nothing.
     */
    suspend fun onDeletion(event: NostrEvent, me: String): Outcome {
        if (event.kind != 5) return Outcome.INVALID
        val owner = me.lowercase()
        val reporter = event.pubkey.lowercase()
        var changed = false
        for (tag in event.tags) {
            if (tag.size < 2 || tag[0] != "e") continue
            val row = db.reportSeenDao().byId(owner, tag[1].lowercase()) ?: continue
            if (row.isPrivate || row.withdrawn || !row.reporterPubkey.equals(reporter, ignoreCase = true)) continue
            db.reportSeenDao().upsert(row.copy(withdrawn = true))
            changed = true
        }
        return if (changed) Outcome.STORED else Outcome.DUPLICATE
    }

    /** One sender cannot fill the table: new rows from a reporter stop at [MAX_PER_REPORTER]. */
    private suspend fun roomFor(owner: String, reporter: String): Boolean =
        db.reportSeenDao().countFrom(owner, reporter) < MAX_PER_REPORTER

    private fun cutNote(note: String): String =
        if (note.codePointCount(0, note.length) <= PrivateReport.MAX_NOTE) note
        else note.substring(0, note.offsetByCodePoints(0, PrivateReport.MAX_NOTE))

    companion object {
        /** Reports kept per reporter, per rider. */
        const val MAX_PER_REPORTER: Int = 100

        /** The 90-day retention of a report, in seconds. */
        const val RETENTION_SECONDS: Long = 90L * 24 * 60 * 60

        /** `ReportType` from a stored row. */
        fun typeOf(row: ReportSeenEntity): ReportType = ReportType.fromWire(row.nipType, row.skativeType)
    }
}
