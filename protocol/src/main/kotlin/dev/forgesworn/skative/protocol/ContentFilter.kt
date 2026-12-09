package dev.forgesworn.skative.protocol

/** What a viewer's settings do with a flagged item of one tier. Ordered loosest to strictest. */
enum class TierAction { SHOW, BLUR, HIDE }

/**
 * The viewer's setting per [ReportTier] (report abuse v1a, decisions 1, 2 and
 * 5): what to do with an item flagged at that tier.
 */
data class TierSettings(
    val a: TierAction,
    val b: TierAction,
    val c: TierAction,
) {
    operator fun get(tier: ReportTier): TierAction = when (tier) {
        ReportTier.A -> a
        ReportTier.B -> b
        ReportTier.C -> c
    }

    /**
     * What is in force for this viewer. An adult gets the settings as chosen.
     * A **dependant can only tighten** (decision 2): per tier, the stricter of
     * the child default and their own choice. Loosening needs FULL_AUTONOMY
     * from the guardian, which makes them an adult here. Idempotent.
     */
    fun clampFor(dependant: Boolean): TierSettings {
        if (!dependant) return this
        return TierSettings(
            a = stricter(a, DEPENDANT.a),
            b = stricter(b, DEPENDANT.b),
            c = stricter(c, DEPENDANT.c),
        )
    }

    companion object {
        /** Adults: A hide, B blur, C show. */
        val ADULT: TierSettings = TierSettings(TierAction.HIDE, TierAction.BLUR, TierAction.SHOW)

        /** Dependants: A hide, B hide, C blur. Also what an adult gets from "Use the stricter settings". */
        val DEPENDANT: TierSettings = TierSettings(TierAction.HIDE, TierAction.HIDE, TierAction.BLUR)

        fun defaultsFor(dependant: Boolean): TierSettings = if (dependant) DEPENDANT else ADULT

        private fun stricter(x: TierAction, y: TierAction): TierAction = if (x.ordinal >= y.ordinal) x else y
    }
}

/** The item being judged. [itemKey] is its claim address if it has one, else its event id (decision 4). */
data class FilterItem(
    val itemKey: String,
    val authorPubkey: String,
    /** The sharer's own `["content-warning","u18"]`: tier B, for dependant viewers only (decision 9). */
    val contentWarningU18: Boolean = false,
)

/**
 * A report the app has seen, public or private, own or not. Only the fields
 * the filter reads. All times are **unix seconds** (as `created_at` is).
 */
data class SeenReport(
    val reporterPubkey: String,
    val authorPubkey: String,
    /** The item key the report names, null for an account-only report (which flags no item, but counts toward the per-author limits). */
    val itemKey: String?,
    val type: ReportType,
    val createdAt: Long,
    /** A withdrawn report never counts, for anything. */
    val withdrawn: Boolean = false,
    /**
     * When this phone received it (unix seconds). "It's fine" covers a report by when it **arrived**, not by the
     * sender's clock: a report dated before the override that turns up after it is a new report.
     */
    val receivedAt: Long = createdAt,
)

/** The viewer: who they are, what they trust, and their local history (decisions 1, 2, 6, 7). */
data class Viewer(
    val pubkey: String,
    val dependant: Boolean,
    /** Per tier. [ContentFilter.decide] clamps it for a dependant itself, so an unclamped value is safe. */
    val settings: TierSettings,
    /** Kin and Kith from Signet contacts. The viewer is trusted without being listed. */
    val trusted: Set<String>,
    /**
     * When the app first saw a pubkey, in unix seconds, or null if it never
     * has. Null means **not counted as a stranger**.
     */
    val firstSeen: (String) -> Long?,
    /** Strikes per reporter from this viewer's "It's fine" taps. */
    val strikes: Map<String, Int>,
    /** The time (unix seconds) of this viewer's "It's fine" on this item, if any. */
    val override: Long?,
)

/** Why an item was flagged: the winning tier, the types behind it, who, and how many. */
data class FlagReason(
    val tier: ReportTier,
    /** The distinct report types at [tier] from the reporters behind the flag, in the order they were first seen. */
    val types: List<ReportType>,
    /** True when the flag is a trusted reporter's (or the u18 self-tag), false when it is strangers'. */
    val trusted: Boolean,
    /** How many counted reporters are behind it. A pile-on counts once. Zero for a u18 self-tag alone. */
    val count: Int,
    /** The sharer's own "not for under-18s" is part of this flag. */
    val selfTaggedU18: Boolean = false,
)

/** What the filter says to do with an item. */
sealed interface Verdict {
    /** Nothing flagged, or the viewer said "It's fine". */
    data object Show : Verdict

    /** Flagged but not enough to act on (or the viewer's setting says show): show it with the reason line. */
    data class ShowWithNote(val reason: FlagReason) : Verdict

    /** Show it blurred, with the reason and a Show button. */
    data class Blur(val reason: FlagReason) : Verdict

    /** Remove it from lists. */
    data class Hide(val reason: FlagReason) : Verdict
}

/**
 * The report filter (report abuse v1a, decisions 5-8 and 12): one pure
 * function from an item, the reports around it and the viewer, to a
 * [Verdict]. No clock, no I/O.
 *
 * How it reads the rules:
 *
 * - **Withdrawn reports never count**, not even toward the per-author limits.
 * - A reporter counts **once per item**: if more than one row names the same
 *   reporter and item, the newest wins.
 * - A report names an author; one whose author is not [FilterItem.authorPubkey]
 *   is not about this item.
 * - **Trusted** is the viewer, plus [Viewer.trusted], with no strikes. Strikes:
 *   one makes a reporter a stranger, two make their reports not count. (The
 *   viewer's own reports are never struck, demoted or ignored, and are always at least a Blur for them,
 *   whatever their setting for the tier.)
 * - A reporter's **4th report** against one author within 7 days makes their
 *   reports against that author count as a stranger's.
 * - A stranger counts only if first seen at least 7 days ago. **Three**
 *   counted strangers flag an item; their flag is at most Blur for tier A and
 *   B and a note for tier C. More than 5 counted-stranger reports against one
 *   author's items within an hour count as **one**.
 * - The strictest action among the flags wins, then the higher tier, then a
 *   trusted flag over a stranger one. (With the usual settings, where a higher
 *   tier is never looser, that is "the highest flagged tier wins", but a stranger
 *   flag can never loosen what a trusted one asks for.)
 * - [FilterItem.contentWarningU18] with a dependant viewer is a trusted tier B
 *   flag. It is not a report, so "It's fine" does not clear it: a child cannot
 *   wave away the sharer's own label.
 * - A **dependant's** "It's fine" covers tier C reports only: their tier A and
 *   B reports (and the u18 label) still count after it. See [canOverride].
 * - Standing is **per report**: for a dependant, strikes (which only their tier C "It's fine" taps give) apply
 *   to a reporter's tier C reports only, never to their tier A or B.
 * - "It's fine" ([Viewer.override]) covers the reporters whose report on
 *   the item had **arrived** ([SeenReport.receivedAt]) at that moment: their reports no longer count for it, whatever
 *   they are. A report from a reporter who was not there is judged on its own
 *   (so three new strangers, or one new trusted reporter, bring it back). A
 *   report from a covered reporter that is newer than the override does not.
 */
object ContentFilter {

    const val STRANGER_THRESHOLD: Int = 3
    const val STRANGER_MIN_AGE_SECONDS: Long = 7L * 24 * 3600
    const val AUTHOR_WINDOW_SECONDS: Long = 7L * 24 * 3600

    /** From a reporter's 4th report against an author in the window, they count as a stranger. */
    const val AUTHOR_REPORT_LIMIT: Int = 4

    /** More than this many stranger reports against one author inside [BURST_WINDOW_SECONDS] count as one. */
    const val BURST_SIZE: Int = 5
    const val BURST_WINDOW_SECONDS: Long = 3600

    const val STRIKES_TO_DEMOTE: Int = 1
    const val STRIKES_TO_IGNORE: Int = 2

    internal enum class Standing { TRUSTED, STRANGER, UNCOUNTED }

    private class Candidate(val action: TierAction, val reason: FlagReason)

    /**
     * What the filter works out once per author (not per item): the live report rows, each reporter's standing, and
     * which counted-stranger reports fall in a pile-on. Depends on the reports, the viewer's trust, strikes and
     * `firstSeen`, and the clock, but not on the item or the viewer's "It's fine"; a caller judging many items by the
     * same author can share one. Build it with [standings].
     */
    class Standings internal constructor(
        internal val live: List<SeenReport>,
        private val standing: Map<String, Standing>,
        /** Standing with strikes ignored: what a dependant's tier A and B reports are judged by. */
        private val unstruck: Map<String, Standing>,
        private val dependant: Boolean,
        internal val inBurst: Set<SeenReport>,
    ) {
        internal fun of(report: SeenReport): Standing {
            val reporter = report.reporterPubkey.lowercase()
            val map = if (dependant && report.type.tier != ReportTier.C) unstruck else standing
            return map.getValue(reporter)
        }
    }

    /**
     * The [Standings] for [author]'s items. [reports] may hold other authors' too; they are ignored. Pure, and
     * linear in the number of reports (plus the sort).
     */
    fun standings(author: String, reports: List<SeenReport>, viewer: Viewer, now: Long): Standings {
        // One row per (reporter, item): the newest, so a withdrawal is not undone by the report it withdraws.
        // Withdrawn rows are gone before anything is counted.
        val live = reports
            .filter { it.authorPubkey.equals(author, ignoreCase = true) }
            .groupBy { it.reporterPubkey.lowercase() to it.itemKey }
            .values
            .map { rows -> rows.maxWith(compareBy<SeenReport> { it.createdAt }.thenBy { it.receivedAt }) }
            .filter { !it.withdrawn }

        val windowStart = now - AUTHOR_WINDOW_SECONDS
        val inWindow = HashMap<String, Int>()
        for (r in live) if (r.createdAt >= windowStart) inWindow.merge(r.reporterPubkey.lowercase(), 1, Int::plus)
        val me = viewer.pubkey.lowercase()
        val strikes = viewer.strikes.entries.associate { it.key.lowercase() to it.value }
        val trusted = viewer.trusted.mapTo(HashSet()) { it.lowercase() }

        fun standingOf(reporter: String, strikesOf: Int): Standing {
            if (reporter == me) return Standing.TRUSTED
            if (strikesOf >= STRIKES_TO_IGNORE) return Standing.UNCOUNTED
            val isTrusted = reporter in trusted && strikesOf < STRIKES_TO_DEMOTE && (inWindow[reporter] ?: 0) < AUTHOR_REPORT_LIMIT
            if (isTrusted) return Standing.TRUSTED
            val first = viewer.firstSeen(reporter) ?: return Standing.UNCOUNTED
            return if (now - first >= STRANGER_MIN_AGE_SECONDS) Standing.STRANGER else Standing.UNCOUNTED
        }

        val reporters = live.map { it.reporterPubkey.lowercase() }.distinct()
        val standing = reporters.associateWith { standingOf(it, strikes[it] ?: 0) }
        val unstruck = reporters.associateWith { standingOf(it, 0) }
        val built = Standings(live, standing, unstruck, viewer.dependant, emptySet())
        return Standings(live, standing, unstruck, viewer.dependant, burst(live.filter { built.of(it) == Standing.STRANGER }))
    }

    /**
     * The counted-stranger reports in a pile-on: any run, in time order, of more than [BURST_SIZE] reports each
     * within [BURST_WINDOW_SECONDS] of the run's first. A two-pointer sweep with a difference array, so linear.
     */
    private fun burst(pool: List<SeenReport>): Set<SeenReport> {
        if (pool.size <= BURST_SIZE) return emptySet()
        val sorted = pool.sortedBy { it.createdAt }
        val n = sorted.size
        val diff = IntArray(n + 1)
        var j = 0
        for (i in 0 until n) {
            if (j < i) j = i
            while (j + 1 < n && sorted[j + 1].createdAt - sorted[i].createdAt <= BURST_WINDOW_SECONDS) j++
            if (j - i + 1 > BURST_SIZE) {
                diff[i]++
                diff[j + 1]--
            }
        }
        val out = HashSet<SeenReport>()
        var running = 0
        for (k in 0 until n) {
            running += diff[k]
            if (running > 0) out.add(sorted[k])
        }
        return out
    }

    fun decide(
        item: FilterItem,
        reports: List<SeenReport>,
        viewer: Viewer,
        now: Long,
        standings: Standings = standings(item.authorPubkey, reports, viewer, now),
    ): Verdict {
        val settings = viewer.settings.clampFor(viewer.dependant)
        val live = standings.live

        val onItem = live.filter { it.itemKey == item.itemKey }
        val selfTagged = viewer.dependant && item.contentWarningU18

        // "It's fine" covers every reporter who had said anything about this item by then; only the
        // ones who turn up afterwards are judged. (Strikes are what make their next reports weigh less.)
        // A dependant's "It's fine" only ever covers tier C (see [canOverride]): their A and B reports keep counting.
        fun coverable(report: SeenReport) = !viewer.dependant || report.type.tier == ReportTier.C
        val covered: Set<String> = viewer.override?.let { said -> reportersCoveredBy(item, reports, viewer.dependant, said) }.orEmpty()
        val flags = onItem.filter { it.reporterPubkey.lowercase() !in covered || !coverable(it) }

        // Standing is per report: a dependant's tier A and B reports ignore strikes (their "It's fine" taps only
        // ever loosen tier C), so a reporter they have struck on tier C still counts fully at A and B.
        val trustedFlags = flags.filter { standings.of(it) == Standing.TRUSTED }
        val strangerFlags = flags.filter { standings.of(it) == Standing.STRANGER }

        return pick(
            listOfNotNull(
                trustedCandidate(trustedFlags, selfTagged, settings, viewer.pubkey.lowercase()),
                strangerCandidate(strangerFlags, standings.inBurst, settings),
            ),
        )
    }

    /**
     * The reporters (lower-case) an "It's fine" said at [said] (unix seconds) on
     * [item] covers: those with a live report on the item that **arrived** at or
     * before that moment, and, for a [dependant], only a tier C one. The same
     * rule [decide] applies, exposed so the app can give them their strikes.
     */
    fun reportersCoveredBy(item: FilterItem, reports: List<SeenReport>, dependant: Boolean, said: Long): Set<String> =
        reports
            .filter {
                !it.withdrawn && it.itemKey == item.itemKey && it.authorPubkey.equals(item.authorPubkey, ignoreCase = true) &&
                    it.receivedAt <= said && (!dependant || it.type.tier == ReportTier.C)
            }
            .map { it.reporterPubkey.lowercase() }
            .toSet()

    /**
     * Who the "Reported as ..." line on the viewer's **own** item may list (the Q4 rule): every Kin and Kith reporter,
     * and a stranger only if the filter would count them (first seen long enough ago, not struck out), with a
     * pile-on of more than [BURST_SIZE] in an hour listed as one. Lower-case pubkeys. [standings] is for the
     * viewer's own pubkey as the author.
     */
    fun reportersShownOnOwnItem(itemKey: String, standings: Standings, viewer: Viewer): Set<String> {
        val trusted = viewer.trusted.mapTo(HashSet()) { it.lowercase() }
        val shown = HashSet<String>()
        var pileOnTaken = false
        for (report in standings.live.filter { it.itemKey == itemKey }.sortedBy { it.createdAt }) {
            val who = report.reporterPubkey.lowercase()
            when {
                who in trusted -> shown += who
                standings.of(report) != Standing.STRANGER -> Unit
                report in standings.inBurst -> if (!pileOnTaken) {
                    pileOnTaken = true
                    shown += who
                }
                else -> shown += who
            }
        }
        return shown
    }

    /**
     * Whether "It's fine" may be offered, and recorded, for this verdict. A
     * **dependant** cannot overrule a tier A or B flag (a child can't wave
     * away something reported as harmful), including a stranger-flag Blur:
     * false when the verdict's tier is A or B. True otherwise, and always
     * true for an adult.
     */
    fun canOverride(verdict: Verdict, dependant: Boolean): Boolean {
        if (!dependant) return true
        val tier = when (verdict) {
            Verdict.Show -> return true
            is Verdict.ShowWithNote -> verdict.reason.tier
            is Verdict.Blur -> verdict.reason.tier
            is Verdict.Hide -> verdict.reason.tier
        }
        return tier == ReportTier.C
    }

    /**
     * Whether a Show button may be offered on a Blur. A **dependant** has none on a Blur at tier A or B (a stranger
     * blur included); at tier C, and for an adult, it stays.
     */
    fun canShow(verdict: Verdict, dependant: Boolean): Boolean = when (verdict) {
        is Verdict.Blur -> !dependant || verdict.reason.tier == ReportTier.C
        else -> true
    }

    private fun pick(candidates: List<Candidate>): Verdict {
        val best = candidates.maxWithOrNull(
            compareBy<Candidate> { it.action.ordinal }
                .thenBy { -it.reason.tier.ordinal }
                .thenBy { if (it.reason.trusted) 1 else 0 },
        ) ?: return Verdict.Show
        return when (best.action) {
            TierAction.SHOW -> Verdict.ShowWithNote(best.reason)
            TierAction.BLUR -> Verdict.Blur(best.reason)
            TierAction.HIDE -> Verdict.Hide(best.reason)
        }
    }

    private fun trustedCandidate(flags: List<SeenReport>, selfTagged: Boolean, settings: TierSettings, me: String): Candidate? {
        val byTier = flags.groupBy { it.type.tier }
        if (flags.isEmpty() && !selfTagged) return null
        val tiers = byTier.keys + if (selfTagged) setOf(ReportTier.B) else emptySet()
        return tiers.map { tier ->
            val at = byTier[tier].orEmpty()
            // The viewer's own report is always at least a Blur for them, at any tier (still Hide where the setting is Hide).
            val own = at.any { it.reporterPubkey.equals(me, ignoreCase = true) }
            Candidate(
                action = if (own) maxOf(settings[tier], TierAction.BLUR) else settings[tier],
                reason = FlagReason(
                    tier = tier,
                    types = at.map { it.type }.distinct(),
                    trusted = true,
                    count = at.size,
                    selfTaggedU18 = selfTagged && tier == ReportTier.B,
                ),
            )
        }.maxWithOrNull(compareBy<Candidate> { it.action.ordinal }.thenBy { -it.reason.tier.ordinal })
    }

    private fun strangerCandidate(
        flags: List<SeenReport>,
        inBurst: Set<SeenReport>,
        settings: TierSettings,
    ): Candidate? {
        if (flags.isEmpty()) return null
        val counted = flags.count { it !in inBurst } + if (flags.any { it in inBurst }) 1 else 0
        if (counted < STRANGER_THRESHOLD) return null
        val tier = flags.minOf { it.type.tier }
        // Strangers never go further than Blur for A and B, and only note a C.
        val action = if (tier == ReportTier.C) TierAction.SHOW else minOf(settings[tier], TierAction.BLUR)
        return Candidate(
            action = action,
            reason = FlagReason(
                tier = tier,
                types = flags.filter { it.type.tier == tier }.map { it.type }.distinct(),
                trusted = false,
                count = counted,
            ),
        )
    }
}
