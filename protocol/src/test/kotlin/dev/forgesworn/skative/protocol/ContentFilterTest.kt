package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The report filter (report abuse v1a): trust, strangers, strikes, "It's fine", u18, the clamp and the limits. */
class ContentFilterTest {

    private val now = 1_800_000_000L
    private val day = 86_400L
    private val hour = 3_600L

    private val me = "me"
    private val author = "author"
    private val item = FilterItem(itemKey = "30580:author:clip-1", authorPubkey = author)
    private val friend = "friend"
    private val friend2 = "friend2"

    private fun viewer(
        dependant: Boolean = false,
        settings: TierSettings = TierSettings.defaultsFor(dependant),
        trusted: Set<String> = setOf(friend, friend2),
        // Every stranger was first seen 8 days ago unless a test says otherwise.
        firstSeen: (String) -> Long? = { now - 8 * day },
        strikes: Map<String, Int> = emptyMap(),
        override: Long? = null,
    ) = Viewer(me, dependant, settings, trusted, firstSeen, strikes, override)

    private fun report(
        by: String,
        type: ReportType = ReportType.HARASSMENT,
        at: Long = now - hour,
        itemKey: String? = item.itemKey,
        author: String = this.author,
        withdrawn: Boolean = false,
    ) = SeenReport(by, author, itemKey, type, at, withdrawn)

    private fun strangers(n: Int, type: ReportType = ReportType.HARASSMENT, at: (Int) -> Long = { now - 2 * day + it }) =
        (1..n).map { report("s$it", type, at = at(it)) }

    private fun decide(reports: List<SeenReport>, viewer: Viewer = viewer(), item: FilterItem = this.item) =
        ContentFilter.decide(item, reports, viewer, now)

    // --- the table: who flags, at what tier, for whom ---

    private class Case(
        val name: String,
        val dependant: Boolean,
        val type: ReportType,
        val by: String,
        val expect: (Verdict) -> Boolean,
    )

    @Test
    fun `one trusted report applies its tier's setting, adult and dependant`() {
        val cases = listOf(
            Case("adult, friend, A", false, ReportType.ILLEGAL, friend) { it is Verdict.Hide },
            Case("adult, friend, malware is A", false, ReportType.MALWARE, friend) { it is Verdict.Hide },
            Case("adult, friend, B nudity", false, ReportType.NUDITY, friend) { it is Verdict.Blur },
            Case("adult, friend, B harassment", false, ReportType.HARASSMENT, friend) { it is Verdict.Blur },
            Case("adult, friend, B violence", false, ReportType.VIOLENCE, friend) { it is Verdict.Blur },
            Case("adult, friend, C spam", false, ReportType.SPAM, friend) { it is Verdict.ShowWithNote },
            Case("adult, friend, C other", false, ReportType.OTHER, friend) { it is Verdict.ShowWithNote },
            Case("adult, friend, C profanity", false, ReportType.PROFANITY, friend) { it is Verdict.ShowWithNote },
            Case("adult, friend, C impersonation", false, ReportType.IMPERSONATION, friend) { it is Verdict.ShowWithNote },
            Case("adult, the viewer's own", false, ReportType.NUDITY, me) { it is Verdict.Blur },
            Case("dependant, friend, A", true, ReportType.ILLEGAL, friend) { it is Verdict.Hide },
            Case("dependant, friend, B", true, ReportType.HARASSMENT, friend) { it is Verdict.Hide },
            Case("dependant, friend, C", true, ReportType.SPAM, friend) { it is Verdict.Blur },
        )
        for (c in cases) {
            val verdict = decide(listOf(report(c.by, c.type)), viewer(dependant = c.dependant))
            assertTrue(c.expect(verdict), "${c.name}: got $verdict")
        }
    }

    @Test
    fun `no reports and a stranger's lone report show nothing`() {
        assertEquals(Verdict.Show, decide(emptyList()))
        assertEquals(Verdict.Show, decide(strangers(1, ReportType.ILLEGAL)))
        assertEquals(Verdict.Show, decide(strangers(2, ReportType.ILLEGAL)))
    }

    @Test
    fun `the reason names the tier, the types, who and how many`() {
        val verdict = decide(
            listOf(report(friend, ReportType.HARASSMENT), report(friend2, ReportType.VIOLENCE), report(me, ReportType.SPAM)),
        )
        val blur = assertIs<Verdict.Blur>(verdict)
        assertEquals(
            FlagReason(ReportTier.B, listOf(ReportType.HARASSMENT, ReportType.VIOLENCE), trusted = true, count = 2),
            blur.reason,
        )
    }

    @Test
    fun `the highest flagged tier wins`() {
        val verdict = decide(listOf(report(friend, ReportType.SPAM), report(friend2, ReportType.ILLEGAL)))
        assertEquals(ReportTier.A, assertIs<Verdict.Hide>(verdict).reason.tier)
    }

    // --- strangers: three, seven days ---

    @Test
    fun `three distinct counted strangers blur a tier A or B item and only note a tier C one`() {
        assertEquals(ReportTier.B, assertIs<Verdict.Blur>(decide(strangers(3, ReportType.NUDITY))).reason.tier)
        // Tier A from strangers is Blur, never Hide, even though the adult setting for A is Hide.
        val a = assertIs<Verdict.Blur>(decide(strangers(3, ReportType.ILLEGAL)))
        assertEquals(ReportTier.A, a.reason.tier)
        assertEquals(false, a.reason.trusted)
        assertEquals(3, a.reason.count)
        // Tier C is a note, even for a dependant whose setting for C is Blur.
        assertIs<Verdict.ShowWithNote>(decide(strangers(3, ReportType.SPAM)))
        assertIs<Verdict.ShowWithNote>(decide(strangers(3, ReportType.SPAM), viewer(dependant = true)))
        // The three need not agree: the highest tier among them is what it is flagged at.
        val mixed = listOf(report("s1", ReportType.ILLEGAL), report("s2", ReportType.SPAM), report("s3", ReportType.OTHER))
        assertEquals(ReportTier.A, assertIs<Verdict.Blur>(decide(mixed)).reason.tier)
    }

    @Test
    fun `a stranger flag never goes past the viewer's own setting for the tier`() {
        val showB = TierSettings(TierAction.HIDE, TierAction.SHOW, TierAction.SHOW)
        assertIs<Verdict.ShowWithNote>(decide(strangers(3, ReportType.NUDITY), viewer(settings = showB)))
    }

    @Test
    fun `a stranger counts only if first seen at least seven days ago`() {
        fun seen(ageSeconds: Long?): (String) -> Long? = { if (it == "s3") ageSeconds?.let { a -> now - a } else now - 8 * day }
        val three = strangers(3)
        assertEquals(Verdict.Show, decide(three, viewer(firstSeen = seen(7 * day - 1))))
        assertIs<Verdict.Blur>(decide(three, viewer(firstSeen = seen(7 * day))))
        // Never seen: not a stranger that counts.
        assertEquals(Verdict.Show, decide(three, viewer(firstSeen = seen(null))))
        // A fresh install knows nobody.
        assertEquals(Verdict.Show, decide(three, viewer(firstSeen = { null })))
        // A fresh install still takes a friend's word.
        assertIs<Verdict.Blur>(decide(listOf(report(friend)), viewer(firstSeen = { null })))
    }

    @Test
    fun `a reporter counts once per item`() {
        val twice = listOf(
            report("s1", at = now - 3 * day), report("s1", ReportType.NUDITY, at = now - 2 * day),
            report("s2"), report("s2", ReportType.VIOLENCE, at = now - 2 * day),
        )
        assertEquals(Verdict.Show, decide(twice))
    }

    // --- strikes: 0, 1, 2 ---

    @Test
    fun `strikes demote a reporter to a stranger at one and drop them at two`() {
        val solo = listOf(report(friend, ReportType.NUDITY))
        assertIs<Verdict.Blur>(decide(solo, viewer(strikes = emptyMap())))
        assertIs<Verdict.Blur>(decide(solo, viewer(strikes = mapOf(friend to 0))))
        // One strike: a stranger, who cannot flag alone...
        assertEquals(Verdict.Show, decide(solo, viewer(strikes = mapOf(friend to 1))))
        // ...but who adds to the three.
        val withTwo = solo + strangers(2, ReportType.NUDITY)
        val counted = assertIs<Verdict.Blur>(decide(withTwo, viewer(strikes = mapOf(friend to 1))))
        assertEquals(false, counted.reason.trusted)
        assertEquals(3, counted.reason.count)
        // Two strikes: their reports stop counting.
        assertEquals(Verdict.Show, decide(withTwo, viewer(strikes = mapOf(friend to 2))))
        assertEquals(Verdict.Show, decide(solo, viewer(strikes = mapOf(friend to 5))))
        // A struck stranger is dropped at two too.
        assertEquals(Verdict.Show, decide(strangers(3, ReportType.NUDITY), viewer(strikes = mapOf("s1" to 2))))
        assertIs<Verdict.Blur>(decide(strangers(3, ReportType.NUDITY), viewer(strikes = mapOf("s1" to 1))))
    }

    @Test
    fun `a struck friend is a stranger in every way, including the seven days`() {
        val three = listOf(report(friend, ReportType.NUDITY)) + strangers(2, ReportType.NUDITY)
        val fresh: (String) -> Long? = { if (it == friend) now - day else now - 8 * day }
        assertEquals(Verdict.Show, decide(three, viewer(strikes = mapOf(friend to 1), firstSeen = fresh)))
    }

    @Test
    fun `the viewer's own report is never struck or limited`() {
        val mine = listOf(report(me, ReportType.NUDITY))
        assertIs<Verdict.Blur>(decide(mine, viewer(strikes = mapOf(me to 2))))
    }

    // --- "It's fine" ---

    @Test
    fun `it's fine shows the item, and a new reporter afterwards brings it back`() {
        val said = now - 2 * hour
        val before = listOf(report(friend, ReportType.NUDITY, at = now - 3 * hour))
        assertIs<Verdict.Blur>(decide(before))
        assertEquals(Verdict.Show, decide(before, viewer(override = said)))

        // A new trusted reporter after the override is judged on their own.
        val after = before + report(friend2, ReportType.NUDITY, at = now - hour)
        val back = assertIs<Verdict.Blur>(decide(after, viewer(override = said)))
        assertEquals(1, back.reason.count)

        // A new reporter who does not count (first seen yesterday) changes nothing...
        val fresh: (String) -> Long? = { if (it == "new") now - day else now - 8 * day }
        assertEquals(Verdict.Show, decide(before + report("new", ReportType.NUDITY, at = now - hour), viewer(override = said, firstSeen = fresh)))
        // ...and neither does one new stranger, or two.
        assertEquals(Verdict.Show, decide(before + strangers(1, at = { now - hour }), viewer(override = said)))
        assertEquals(Verdict.Show, decide(before + strangers(2, at = { now - hour }), viewer(override = said)))
        // Three new strangers do.
        assertIs<Verdict.Blur>(decide(before + strangers(3, at = { now - hour + it }), viewer(override = said)))
    }

    @Test
    fun `it's fine covers a reporter's later report too, and an older override is not newer than the report`() {
        val said = now - 2 * hour
        // The covered reporter reporting again later (an edit) is still covered.
        val rows = listOf(report(friend, ReportType.NUDITY, at = now - 3 * hour), report(friend, ReportType.ILLEGAL, at = now - hour))
        assertEquals(Verdict.Show, decide(rows, viewer(override = said)))
        // A report from someone with nothing at or before the override: judged. One at exactly the moment is covered.
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.NUDITY, at = said)), viewer(override = said)))
        assertIs<Verdict.Blur>(decide(listOf(report(friend, ReportType.NUDITY, at = said + 1)), viewer(override = said)))
    }

    @Test
    fun `it's fine on a stranger flag stands until three new counted strangers`() {
        val old = strangers(3, ReportType.NUDITY, at = { now - 3 * day + it })
        val said = now - day
        assertIs<Verdict.Blur>(decide(old))
        assertEquals(Verdict.Show, decide(old, viewer(override = said)))
        val oneNew = old + report("s7", ReportType.NUDITY, at = now - hour)
        assertEquals(Verdict.Show, decide(oneNew, viewer(override = said)))
        val threeNew = old + (7..9).map { report("s$it", ReportType.NUDITY, at = now - hour + it) }
        assertIs<Verdict.Blur>(decide(threeNew, viewer(override = said)))
    }

    @Test
    fun `a child's it's fine covers tier C only, an adult's covers every tier`() {
        val said = now - 2 * hour
        for (dependant in listOf(false, true)) {
            for (type in listOf(ReportType.ILLEGAL, ReportType.NUDITY, ReportType.HARASSMENT, ReportType.VIOLENCE, ReportType.SPAM)) {
                val rows = listOf(report(friend, type, at = now - 3 * hour))
                val verdict = decide(rows, viewer(dependant = dependant, override = said))
                if (!dependant || type.tier == ReportTier.C) assertEquals(Verdict.Show, verdict, "dependant=$dependant $type")
                else assertIs<Verdict.Hide>(verdict, "dependant=$dependant $type still counts")
            }
        }
        // A child's tier B stranger flag also stands after their override.
        val old = strangers(3, ReportType.NUDITY, at = { now - 3 * day + it })
        assertIs<Verdict.Blur>(decide(old, viewer(dependant = true, override = now - day)))
        assertEquals(Verdict.Show, decide(old, viewer(dependant = false, override = now - day)))
        // A tier C report is still cleared for a child.
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.SPAM, at = now - 3 * hour)), viewer(dependant = true, override = said)))
        // A later tier B report from a reporter whose tier C was covered still counts for a child.
        val mixed = listOf(report(friend, ReportType.SPAM, at = now - 3 * hour), report(friend, ReportType.NUDITY, at = now - hour))
        assertIs<Verdict.Hide>(decide(mixed, viewer(dependant = true, override = said)))
    }

    @Test
    fun `canOverride is false for a dependant on a tier A or B verdict`() {
        fun reason(tier: ReportTier) = FlagReason(tier, emptyList(), trusted = true, count = 1)
        for (dependant in listOf(false, true)) {
            assertTrue(ContentFilter.canOverride(Verdict.Show, dependant))
            for (tier in ReportTier.entries) {
                val expected = !dependant || tier == ReportTier.C
                for (v in listOf(Verdict.ShowWithNote(reason(tier)), Verdict.Blur(reason(tier)), Verdict.Hide(reason(tier)))) {
                    assertEquals(expected, ContentFilter.canOverride(v, dependant), "$dependant $v")
                }
            }
        }
    }

    @Test
    fun `a dependant's strikes loosen tier C only, never a tier A or B report by the same reporter`() {
        val two = viewer(dependant = true, strikes = mapOf(friend to 2))
        val one = viewer(dependant = true, strikes = mapOf(friend to 1))
        // The child said "It's fine" on two tier C items of friend's, so friend has two strikes. A tier B report
        // on this item still hides it for the child.
        assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.HARASSMENT)), two))
        assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.ILLEGAL)), two))
        // One strike must not demote it to a stranger (who could only blur, and only with two more).
        assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.HARASSMENT)), one))
        // Tier C is where strikes work: two strikes drop it, one makes the reporter a stranger who cannot flag alone.
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.SPAM)), two))
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.SPAM)), one))
        // The strikes do not stop them being among the reports on another item either.
        val other = report(friend, ReportType.HARASSMENT, itemKey = "30580:author:other")
        assertIs<Verdict.Hide>(decide(listOf(other), two, FilterItem("30580:author:other", author)))
        // An adult's strikes are unchanged: two strikes drop every tier.
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.HARASSMENT)), viewer(strikes = mapOf(friend to 2))))
        // Without a seen_pubkeys row a struck friend is not a counted stranger, but a child's tier B report still hides.
        assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.HARASSMENT)), viewer(dependant = true, strikes = mapOf(friend to 1), firstSeen = { null })))
        // A dependant's tier A/B stranger count ignores strikes too: a struck stranger still adds to the three.
        assertIs<Verdict.Blur>(decide(strangers(3, ReportType.NUDITY), viewer(dependant = true, strikes = mapOf("s1" to 2))))
    }

    @Test
    fun `a report that arrives after it's fine is new even if it is dated before it`() {
        val said = now - 2 * hour
        // Signed yesterday, received after the override: not covered, so it flags (a tier A one blurs a stranger, hides a friend).
        val late = report(friend, ReportType.ILLEGAL, at = now - day).copy(receivedAt = now - hour)
        assertIs<Verdict.Hide>(decide(listOf(late), viewer(override = said)))
        // The same row received before the override is covered.
        assertEquals(Verdict.Show, decide(listOf(late.copy(receivedAt = said - 1)), viewer(override = said)))
        assertEquals(setOf(friend), ContentFilter.reportersCoveredBy(item, listOf(late.copy(receivedAt = said)), false, said))
        assertEquals(emptySet(), ContentFilter.reportersCoveredBy(item, listOf(late), false, said))
    }

    @Test
    fun `the viewer's own report is always at least a blur, whatever the tier setting`() {
        // Tier C: the adult default is Show (a note), but their own report blurs.
        val blur = assertIs<Verdict.Blur>(decide(listOf(report(me, ReportType.SPAM))))
        assertEquals(ReportTier.C, blur.reason.tier)
        assertTrue(blur.reason.trusted)
        assertIs<Verdict.Blur>(decide(listOf(report(me, ReportType.SPAM)), viewer(settings = TierSettings(TierAction.SHOW, TierAction.SHOW, TierAction.SHOW))))
        // Where the setting is Hide it is still Hide.
        assertIs<Verdict.Hide>(decide(listOf(report(me, ReportType.NUDITY)), viewer(settings = TierSettings.DEPENDANT)))
        // A friend's tier C report alone is still only a note.
        assertIs<Verdict.ShowWithNote>(decide(listOf(report(friend, ReportType.SPAM))))
    }

    @Test
    fun `a dependant gets no Show on a tier A or B blur, a stranger blur included, and keeps it on tier C`() {
        fun reason(tier: ReportTier) = FlagReason(tier, emptyList(), trusted = false, count = 3)
        // The real path: three strangers on a tier A or B item blur it for a child, who must not be offered Show.
        for (type in listOf(ReportType.ILLEGAL, ReportType.NUDITY)) {
            val verdict = assertIs<Verdict.Blur>(decide(strangers(3, type), viewer(dependant = true)))
            assertEquals(false, ContentFilter.canShow(verdict, dependant = true), "$type")
            assertEquals(false, ContentFilter.canOverride(verdict, dependant = true), "$type")
            assertEquals(true, ContentFilter.canShow(verdict, dependant = false), "$type")
        }
        assertEquals(true, ContentFilter.canShow(Verdict.Blur(reason(ReportTier.C)), dependant = true))
        assertEquals(true, ContentFilter.canOverride(Verdict.Blur(reason(ReportTier.C)), dependant = true))
        for (dependant in listOf(false, true)) assertEquals(true, ContentFilter.canShow(Verdict.ShowWithNote(reason(ReportTier.B)), dependant))
    }

    @Test
    fun `a long pile-on is judged in linear time`() {
        val t0 = now - 2 * day
        val many = (1..20_000).map { report("b$it", ReportType.NUDITY, at = t0 + it) }
        val start = System.nanoTime()
        // 20,000 strangers a second apart: every window of an hour holds 3,601, so all are one burst.
        assertEquals(Verdict.Show, decide(many))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000, "took too long")
    }

    // --- the sharer's own not-for-under-18s ---

    @Test
    fun `not for under 18s is a tier B flag for a dependant and nothing for an adult`() {
        val tagged = item.copy(contentWarningU18 = true)
        val dep = assertIs<Verdict.Hide>(decide(emptyList(), viewer(dependant = true), tagged))
        assertEquals(FlagReason(ReportTier.B, emptyList(), trusted = true, count = 0, selfTaggedU18 = true), dep.reason)
        assertEquals(Verdict.Show, decide(emptyList(), viewer(dependant = false), tagged))
        // An adult who chose the stricter settings still sees nothing different: it is not a report.
        assertEquals(Verdict.Show, decide(emptyList(), viewer(settings = TierSettings.DEPENDANT), tagged))
        // Untagged is untagged.
        assertEquals(Verdict.Show, decide(emptyList(), viewer(dependant = true)))
    }

    @Test
    fun `the u18 label joins real tier B reports and is not cleared by a child's it's fine`() {
        val tagged = item.copy(contentWarningU18 = true)
        val joined = assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.NUDITY)), viewer(dependant = true), tagged))
        assertEquals(1, joined.reason.count)
        assertTrue(joined.reason.selfTaggedU18)
        assertIs<Verdict.Hide>(decide(emptyList(), viewer(dependant = true, override = now - hour), tagged))
    }

    // --- the clamp ---

    @Test
    fun `the defaults are as decided`() {
        assertEquals(TierSettings(TierAction.HIDE, TierAction.BLUR, TierAction.SHOW), TierSettings.ADULT)
        assertEquals(TierSettings(TierAction.HIDE, TierAction.HIDE, TierAction.BLUR), TierSettings.DEPENDANT)
        assertEquals(TierSettings.ADULT, TierSettings.defaultsFor(false))
        assertEquals(TierSettings.DEPENDANT, TierSettings.defaultsFor(true))
    }

    @Test
    fun `a dependant can only tighten and an adult is not clamped`() {
        val loose = TierSettings(TierAction.SHOW, TierAction.SHOW, TierAction.SHOW)
        assertEquals(TierSettings.DEPENDANT, loose.clampFor(true))
        assertEquals(loose, loose.clampFor(false))
        // Stricter than the child default survives, tier by tier.
        val mixed = TierSettings(TierAction.BLUR, TierAction.HIDE, TierAction.HIDE)
        assertEquals(TierSettings(TierAction.HIDE, TierAction.HIDE, TierAction.HIDE), mixed.clampFor(true))
        assertEquals(mixed.clampFor(true), mixed.clampFor(true).clampFor(true))
        // The filter clamps for itself: a loose setting handed over for a dependant does not loosen anything.
        assertIs<Verdict.Hide>(decide(listOf(report(friend, ReportType.NUDITY)), viewer(dependant = true, settings = loose)))
        // An adult who chose Show for B sees the item, with the reason line.
        assertIs<Verdict.ShowWithNote>(decide(listOf(report(friend, ReportType.NUDITY)), viewer(dependant = false, settings = loose)))
    }

    @Test
    fun `a stranger flag never loosens a trusted one`() {
        val verdict = decide(
            listOf(report(friend, ReportType.NUDITY)) + strangers(3, ReportType.ILLEGAL),
            viewer(dependant = true),
        )
        assertIs<Verdict.Hide>(verdict)
    }

    // --- the per-author limits ---

    @Test
    fun `from a reporter's fourth report against one author in seven days they count as a stranger`() {
        fun others(n: Int, at: (Int) -> Long = { now - 2 * day - it }) =
            (1..n).map { report(friend, ReportType.NUDITY, at = at(it), itemKey = "30580:author:other-$it") }
        val thisOne = report(friend, ReportType.NUDITY)
        // Three in all: still trusted.
        assertIs<Verdict.Blur>(decide(listOf(thisOne) + others(2)))
        // The fourth: now a stranger, who cannot flag alone.
        assertEquals(Verdict.Show, decide(listOf(thisOne) + others(3)))
        // ...but who adds to the three.
        assertIs<Verdict.Blur>(decide(listOf(thisOne) + others(3) + strangers(2)))
        // Reports older than seven days are not in the window.
        assertIs<Verdict.Blur>(decide(listOf(thisOne) + others(3) { now - 8 * day - it }))
        // Reports against a different author do not count against this one.
        val elsewhere = (1..5).map { report(friend, ReportType.NUDITY, author = "someone-else", itemKey = "x$it") }
        assertIs<Verdict.Blur>(decide(listOf(thisOne) + elsewhere))
        // A withdrawn report is not one of the four.
        assertIs<Verdict.Blur>(decide(listOf(thisOne) + others(2) + report(friend, itemKey = "w", withdrawn = true)))
        // Account-only reports are among the four.
        assertEquals(Verdict.Show, decide(listOf(thisOne) + others(2) + report(friend, itemKey = null)))
    }

    @Test
    fun `more than five stranger reports against one author within an hour count as one`() {
        val t0 = now - 2 * day
        fun burst(n: Int, step: Long = 60) = (1..n).map { report("b$it", ReportType.NUDITY, at = t0 + it * step) }
        // Five in the hour are five: Blur. Six are one: Show.
        assertIs<Verdict.Blur>(decide(burst(5)))
        assertEquals(Verdict.Show, decide(burst(6)))
        assertEquals(Verdict.Show, decide(burst(40)))
        // Six spread 20 minutes apart never put more than four in an hour: six.
        assertIs<Verdict.Blur>(decide(burst(6, step = 1_200)))
        // The hour is inclusive: six reports exactly an hour from first to last are a burst, one second more is not.
        val edge = (0..5).map { report("e$it", ReportType.NUDITY, at = t0 + it * 720L) }
        assertEquals(Verdict.Show, decide(edge))
        assertIs<Verdict.Blur>(decide(edge.dropLast(1) + edge.last().copy(createdAt = t0 + 3_601)))
        // A burst is one, and two others outside it make three.
        val outside = listOf(report("o1", ReportType.NUDITY, at = t0 + 5 * hour), report("o2", ReportType.NUDITY, at = t0 + 9 * hour))
        assertIs<Verdict.Blur>(decide(burst(6) + outside))
        assertEquals(Verdict.Show, decide(burst(6) + outside.take(1)))
        // The burst is judged across the author's items: three strangers on this item, three elsewhere, one hour.
        val here = (1..3).map { report("a$it", ReportType.NUDITY, at = t0 + it * 60) }
        val there = (4..7).map { report("a$it", ReportType.NUDITY, at = t0 + it * 60, itemKey = "30580:author:k$it") }
        assertIs<Verdict.Blur>(decide(here))
        assertEquals(Verdict.Show, decide(here + there))
        // Friends are not strangers, so six friends in an hour are still trusted.
        val sixFriends = (1..6).map { report("t$it", ReportType.NUDITY, at = t0 + it * 60) }
        assertIs<Verdict.Blur>(decide(sixFriends, viewer(trusted = (1..6).map { "t$it" }.toSet())))
    }

    // --- withdrawn, and reports that are not about this item ---

    @Test
    fun `a withdrawn report never counts`() {
        assertEquals(Verdict.Show, decide(listOf(report(friend, ReportType.ILLEGAL, withdrawn = true))))
        assertEquals(Verdict.Show, decide(strangers(2, ReportType.NUDITY) + report("s3", ReportType.NUDITY, withdrawn = true)))
        assertEquals(Verdict.Show, decide(listOf(report(me, ReportType.ILLEGAL, withdrawn = true))))
        // Its withdrawal does not leave an older row standing: the newest per reporter and item wins even when it is the withdrawal.
        assertEquals(
            Verdict.Show,
            decide(listOf(report(friend, ReportType.NUDITY, at = now - 3 * hour), report(friend, ReportType.NUDITY, at = now - hour, withdrawn = true))),
        )
    }

    @Test
    fun `reports about another item, another author or the account alone do not flag this item`() {
        assertEquals(Verdict.Show, decide(listOf(report(friend, itemKey = "30580:author:other"))))
        assertEquals(Verdict.Show, decide(listOf(report(friend, itemKey = null))))
        assertEquals(Verdict.Show, decide(listOf(report(friend, author = "someone-else"))))
    }

    @Test
    fun `pubkeys are compared whatever their case`() {
        val upper = SeenReport("FRIEND", "AUTHOR", item.itemKey, ReportType.NUDITY, now - hour)
        assertIs<Verdict.Blur>(decide(listOf(upper)))
    }
}
