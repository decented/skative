package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.data.db.ReportOverrideEntity
import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.data.db.ReporterStrikeEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.ContentFilter
import dev.forgesworn.skative.protocol.FilterItem
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.SeenReport
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.TierAction
import dev.forgesworn.skative.protocol.TierSettings
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.protocol.Viewer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * What [ReportFilter] reads and writes outside the database: the cached
 * dependant stage and the rider's per-tier choices. [dev.forgesworn.skative.data.FeedPreferences]
 * is the production one.
 */
interface ReportFilterPreferences {
    /**
     * My Signet's last word about this device (a raw cache). Null means no
     * record has been read, which is **not** an adult: see [ReportFilter]'s
     * `dependantSource`.
     */
    val dependantStage: Flow<SignetDependantStatus.Stage?>

    /** The choice as the rider made it, per tier. Unset reads as the adult default. */
    fun tierSettings(pubkey: String): Flow<TierSettings>

    suspend fun setTierAction(pubkey: String, tier: ReportTier, action: TierAction)

    suspend fun setTierSettings(pubkey: String, settings: TierSettings)
}

/** The trusted reporters behind an item's flag: their names, and whether the rider's own report is one. */
data class TrustedReporters(val names: List<String>, val includesMe: Boolean)

/**
 * What an "It's fine" did, so [ReportFilter.undoFine] can take exactly that
 * back (the snackbar's Undo): the override that was there before, and the
 * reporters who were given a strike.
 */
data class FineReceipt(
    val itemKey: String,
    /** Milliseconds: the override that stood before this one, or null for none. */
    val previousOverride: Long?,
    val struck: List<String>,
)

/**
 * The report filter, as the app uses it (report abuse v1a, decision 12; "The
 * filter"): combines the reports seen, the rider's per-tier settings,
 * whether the rider is a dependant (failing closed), Signet's Kin and Kith (the trusted
 * reporters), strikes, "It's fine" overrides and `seen_pubkeys` into
 * [ContentFilter.decide].
 *
 * **How a feed uses it:**
 *
 * ```
 * reportFilter.filter(items, keyOf = { FilterItem(ReportItems.key(it), it.authorPubkey, it.contentWarningU18) })
 *     .map { rows -> rows.map { (item, verdict) -> ... } }
 * ```
 *
 * `Hide` items are already gone from the list; each remaining item comes with
 * its [Verdict] (`Show`, `ShowWithNote`, or `Blur`, which the card covers
 * with the reason and a Show button). A single-clip sheet uses [verdictFor],
 * which does not drop `Hide` (the sheet shows the warning with Show).
 *
 * The rider's own items are never filtered for them (the "Reported as ..."
 * line on their own clip page is how they hear of a report).
 */
class ReportFilter(
    private val db: SkativeDatabase,
    private val signers: SignerProvider,
    private val friends: FriendsRepository,
    private val preferences: ReportFilterPreferences,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Whether the rider gets the child defaults. The container passes
     * [dev.forgesworn.skative.data.SignetStatusSync.dependant], which fails
     * closed ([dev.forgesworn.skative.data.SignetStatusSync.Policy.dependant]).
     * The default reads the raw cached stage under the same rule, with nothing
     * known about an adult, so anything short of `full-autonomy` -- null
     * included -- is a dependant.
     */
    dependantSource: Flow<Boolean> = preferences.dependantStage.map {
        dev.forgesworn.skative.data.SignetStatusSync.Policy(stage = it).dependant
    },
) {

    private class Context(
        val me: String,
        val dependant: Boolean,
        val settings: TierSettings,
        val trusted: Set<String>,
        val strikes: Map<String, Int>,
        /** Item key to milliseconds. */
        val overrides: Map<String, Long>,
        /** Author to every report seen about their items. */
        val reportsByAuthor: Map<String, List<SeenReport>>,
        /** Pubkey to milliseconds. */
        val firstSeen: Map<String, Long>,
        /** The rows behind [reportsByAuthor], for the reported rider's own page. */
        val rows: List<ReportSeenEntity> = emptyList(),
    ) {
        /** The viewer as the filter knows them, before any item's "It's fine". */
        val viewer: Viewer = Viewer(
            pubkey = me,
            dependant = dependant,
            settings = settings,
            trusted = trusted,
            // Milliseconds in the table, seconds in the filter.
            firstSeen = { firstSeen[it.lowercase()]?.div(1000) },
            strikes = strikes,
            override = null,
        )

        private val standingsByAuthor = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ContentFilter.Standings>>()

        /**
         * Each reporter's standing and the pile-on set for one author, worked out once per author (and per
         * second, for the clock) rather than once per item.
         */
        fun standings(author: String, nowSeconds: Long): ContentFilter.Standings {
            val key = author.lowercase()
            val cached = standingsByAuthor[key]
            if (cached != null && cached.first == nowSeconds) return cached.second
            val fresh = ContentFilter.standings(key, reportsByAuthor[key].orEmpty(), viewer, nowSeconds)
            standingsByAuthor[key] = nowSeconds to fresh
            return fresh
        }
    }

    private val dependantFlow: Flow<Boolean> = dependantSource.distinctUntilChanged()

    /** Whether the rider gets the child defaults right now (fails closed: see `dependantSource`). */
    val dependant: Flow<Boolean> get() = dependantFlow

    /** The rider's choices as made. A dependant's may be looser than [settings]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val storedSettings: Flow<TierSettings> = signers.activePubkey.flatMapLatest { me ->
        if (me == null) flowOf(TierSettings.ADULT) else preferences.tierSettings(me.lowercase())
    }

    /** What is in force: the stored choice, clamped for a dependant (decision 2). */
    val settings: Flow<TierSettings> =
        combine(storedSettings, dependantFlow) { stored, dependant -> stored.clampFor(dependant) }.distinctUntilChanged()

    /** Reporters the rider has overruled, with their strikes, for "Reporters you've overruled". */
    @OptIn(ExperimentalCoroutinesApi::class)
    val strikes: Flow<Map<String, Int>> = signers.activePubkey.flatMapLatest { me ->
        if (me == null) flowOf(emptyMap()) else db.reporterStrikeDao().observeAll(me.lowercase())
            .map { rows -> rows.associate { it.reporterPubkey to it.strikes } }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val context: Flow<Context?> = signers.activePubkey.flatMapLatest { pubkey ->
        if (pubkey == null) return@flatMapLatest flowOf(null)
        val me = pubkey.lowercase()
        val who = combine(
            dependantFlow,
            preferences.tierSettings(me),
            friends.observeFriends().map { rows -> rows.map { it.pubkey.lowercase() }.toSet() },
        ) { dependant, stored, trusted -> Triple(dependant, stored, trusted) }
        val data = combine(
            db.reporterStrikeDao().observeAll(me),
            db.reportOverrideDao().observeAll(me),
            db.reportSeenDao().observeAll(me),
            db.seenPubkeyDao().observeReporters(me),
        ) { strikeRows, overrideRows, reportRows, seenRows ->
            Data(strikeRows, overrideRows, reportRows, seenRows.associate { it.pubkey to it.firstSeenAt })
        }
        combine(who, data) { (dependant, stored, trusted), d ->
            Context(
                me = me,
                dependant = dependant,
                settings = stored.clampFor(dependant),
                trusted = trusted,
                strikes = d.strikes.associate { it.reporterPubkey to it.strikes },
                overrides = d.overrides.associate { it.itemKey to it.createdAt },
                reportsByAuthor = d.reports.map { it.toSeen() }.groupBy { it.authorPubkey },
                firstSeen = d.firstSeen,
                rows = d.reports,
            )
        }
    }

    private class Data(
        val strikes: List<ReporterStrikeEntity>,
        val overrides: List<ReportOverrideEntity>,
        val reports: List<ReportSeenEntity>,
        val firstSeen: Map<String, Long>,
    )

    /**
     * The filter's row. A report is never from the future: its time (stored as the sender's) is clamped to ours
     * here, where the windows are judged, so newest-wins on the stored rows compares the senders' own times.
     */
    private fun ReportSeenEntity.toSeen() = SeenReport(
        reporterPubkey = reporterPubkey,
        authorPubkey = authorPubkey,
        itemKey = itemKey,
        type = ReportInbox.typeOf(this),
        createdAt = minOf(createdAt, now() / 1000),
        withdrawn = withdrawn,
        receivedAt = receivedAt / 1000,
    )

    private fun decide(ctx: Context, item: FilterItem): Verdict {
        if (item.authorPubkey.equals(ctx.me, ignoreCase = true)) return Verdict.Show
        val nowSeconds = now() / 1000
        val viewer = ctx.viewer.copy(override = ctx.overrides[item.itemKey]?.div(1000))
        return ContentFilter.decide(
            item,
            ctx.reportsByAuthor[item.authorPubkey.lowercase()].orEmpty(),
            viewer,
            nowSeconds,
            ctx.standings(item.authorPubkey, nowSeconds),
        )
    }

    /**
     * Judges every item in [items], drops the ones whose verdict is `Hide`, and
     * pairs the rest with their verdict. [keyOf] says what an item is: its
     * [FilterItem.itemKey] (see [ReportItems.key]), author, and whether the
     * sharer tagged it "not for under-18s". Logged out: nothing is flagged.
     */
    fun <T> filter(items: Flow<List<T>>, keyOf: (T) -> FilterItem): Flow<List<Pair<T, Verdict>>> =
        combine(items, context) { list, ctx ->
            if (ctx == null) {
                list.map { it to Verdict.Show }
            } else {
                list.map { it to decide(ctx, keyOf(it)) }.filter { it.second !is Verdict.Hide }
            }
        }
            // Judged off the main thread (a feed collects in viewModelScope), and only the latest state is judged:
            // a flood of reports re-emits the table on every insert.
            .conflate()
            .flowOn(Dispatchers.Default)

    /** The verdict on one item, `Hide` included, for a single-clip sheet. */
    fun verdictFor(item: FilterItem): Flow<Verdict> =
        context.map { ctx -> if (ctx == null) Verdict.Show else decide(ctx, item) }
            .distinctUntilChanged()
            .conflate()
            .flowOn(Dispatchers.Default)

    /**
     * The live reports others made about [itemKey], an item of the rider's own, for the clip page's "Reported as ..."
     * line (decision 10, and Q4). A **stranger** is listed only if the filter would count them: first seen at least
     * 7 days ago, a pile-on of more than 5 in an hour counting as one. Kin and Kith are always listed.
     */
    fun observeAbout(itemKey: String): Flow<List<ReportSeenEntity>> =
        context.map { ctx ->
            if (ctx == null) {
                emptyList()
            } else {
                val mine = ctx.rows.filter {
                    it.itemKey == itemKey && !it.withdrawn && it.authorPubkey.equals(ctx.me, ignoreCase = true) &&
                        !it.reporterPubkey.equals(ctx.me, ignoreCase = true)
                }
                if (mine.isEmpty()) {
                    mine
                } else {
                    val shown = ContentFilter.reportersShownOnOwnItem(itemKey, ctx.standings(ctx.me, now() / 1000), ctx.viewer)
                    mine.filter { it.reporterPubkey.lowercase() in shown }
                }
            }
        }.distinctUntilChanged().conflate().flowOn(Dispatchers.Default)

    /** One verdict, now. */
    suspend fun verdictNow(item: FilterItem): Verdict = verdictFor(item).first()

    /**
     * Which of the people the rider trusts reported [itemKey], so the reason
     * line can name them ("Reported as Bullying by Ada"). Only Kin and Kith
     * (and the rider themself) are ever named; strangers are only counted.
     * Withdrawn reports are not listed.
     */
    suspend fun trustedReporters(itemKey: String): TrustedReporters {
        val me = signers.activePubkey.value?.lowercase() ?: return TrustedReporters(emptyList(), false)
        val known = friends.friends().associateBy { it.pubkey.lowercase() }
        val rows = db.reportSeenDao().observeForItem(me, itemKey).first()
        val reporters = rows.map { it.reporterPubkey.lowercase() }.distinct()
        return TrustedReporters(
            names = reporters.mapNotNull { known[it]?.displayName?.takeIf { name -> name.isNotBlank() } },
            includesMe = me in reporters,
        )
    }

    /**
     * "It's fine" (decision 7): the rider says a flagged item is fine for them.
     * Records the override and gives **one strike** to each reporter it covers
     * (never the rider themself), and returns a [FineReceipt] for Undo.
     *
     * Returns null, changing nothing, when there is nothing to override (no
     * reports on the item, or a `Show` verdict) or when it is refused: a
     * dependant cannot overrule a tier A or B flag ([ContentFilter.canOverride]).
     * [contentWarningU18] is the sharer's own tag, which counts as tier B for a
     * dependant and so makes the item one they cannot overrule.
     */
    suspend fun markFine(itemKey: String, contentWarningU18: Boolean = false): FineReceipt? {
        val me = signers.activePubkey.value?.lowercase() ?: return null
        return db.withTransaction {
            val rows = db.reportSeenDao().all(me)
            val onItem = rows.filter { it.itemKey == itemKey && it.authorPubkey != me }
            val author = onItem.firstOrNull()?.authorPubkey ?: return@withTransaction null
            val dependant = dependantFlow.first()
            val item = FilterItem(itemKey, author, contentWarningU18)
            val ctx = snapshot(me, dependant, rows)
            val verdict = decide(ctx, item)
            if (verdict is Verdict.Show) return@withTransaction null
            if (!ContentFilter.canOverride(verdict, dependant)) return@withTransaction null

            val said = now()
            val seen = ctx.reportsByAuthor[author].orEmpty()
            val covered = ContentFilter.reportersCoveredBy(item, seen, dependant, said / 1000) - me
            val before = ctx.overrides[itemKey]
            // Whoever an earlier "It's fine" on this item already struck is not struck twice for it.
            val already = before?.let { ContentFilter.reportersCoveredBy(item, seen, dependant, it / 1000) }.orEmpty()
            val toStrike = (covered - already).filter { (ctx.strikes[it] ?: 0) < ContentFilter.STRIKES_TO_IGNORE }

            db.reportOverrideDao().upsert(ReportOverrideEntity(owner = me, itemKey = itemKey, createdAt = said))
            toStrike.forEach { reporter ->
                db.reporterStrikeDao().upsert(ReporterStrikeEntity(me, reporter, (ctx.strikes[reporter] ?: 0) + 1))
            }
            FineReceipt(itemKey = itemKey, previousOverride = before, struck = toStrike)
        }
    }

    /** Takes an [markFine] back: the earlier override (or none) and exactly the strikes it gave. */
    suspend fun undoFine(receipt: FineReceipt) {
        val me = signers.activePubkey.value?.lowercase() ?: return
        db.withTransaction {
            if (receipt.previousOverride == null) {
                db.reportOverrideDao().delete(me, receipt.itemKey)
            } else {
                db.reportOverrideDao().upsert(ReportOverrideEntity(me, receipt.itemKey, receipt.previousOverride))
            }
            receipt.struck.forEach { reporter ->
                val now = (db.reporterStrikeDao().byReporter(me, reporter)?.strikes ?: 0) - 1
                if (now > 0) db.reporterStrikeDao().upsert(ReporterStrikeEntity(me, reporter, now))
                else db.reporterStrikeDao().delete(me, reporter)
            }
        }
    }

    /** "Reset" in Settings: this reporter's reports count normally again. */
    suspend fun resetStrikes(reporterPubkey: String) {
        val me = signers.activePubkey.value?.lowercase() ?: return
        db.reporterStrikeDao().delete(me, reporterPubkey.lowercase())
    }

    /** Sets one tier's choice. A dependant's may be looser than allowed; [settings] clamps it. */
    suspend fun setTierAction(tier: ReportTier, action: TierAction) {
        val me = signers.activePubkey.value?.lowercase() ?: return
        preferences.setTierAction(me, tier, action)
    }

    /** "Use the stricter settings": the child defaults, chosen. */
    suspend fun useStricterSettings() {
        val me = signers.activePubkey.value?.lowercase() ?: return
        preferences.setTierSettings(me, TierSettings.DEPENDANT)
    }

    private suspend fun snapshot(me: String, dependant: Boolean, rows: List<ReportSeenEntity>): Context {
        val stored = preferences.tierSettings(me).first()
        val trusted = friends.friends().map { it.pubkey.lowercase() }.toSet()
        val strikes = db.reporterStrikeDao().observeAll(me).first().associate { it.reporterPubkey to it.strikes }
        val overrides = db.reportOverrideDao().observeAll(me).first().associate { it.itemKey to it.createdAt }
        val seen = db.seenPubkeyDao().observeReporters(me).first().associate { it.pubkey to it.firstSeenAt }
        return Context(
            me = me,
            dependant = dependant,
            settings = stored.clampFor(dependant),
            trusted = trusted,
            strikes = strikes,
            overrides = overrides,
            reportsByAuthor = rows.map { it.toSeen() }.groupBy { it.authorPubkey },
            firstSeen = seen,
            rows = rows,
        )
    }
}
