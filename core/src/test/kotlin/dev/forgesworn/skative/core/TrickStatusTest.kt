package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Part C (§41): every trick with where the rider is at on it, grouped by family and filtered. */
class TrickStatusTest {

    private val hour = 60 * 60 * 1000L
    private val base = 1_700_000_000_000L
    private var serial = 0

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = listOf(
            Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT, step = 0),
            Context(id = "kerb", name = "Kerb", category = ContextCategory.STREET, step = 1),
        ),
        modifiers = emptyList(),
        tricks = listOf(
            Trick(id = "ollie", name = "Ollie", family = "ollie", difficulty = 2, description = "", contexts = listOf("flat", "kerb")),
            Trick(id = "kickflip", name = "Kickflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat", "kerb")),
            Trick(id = "heelflip", name = "Heelflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat")),
            Trick(id = "varial", name = "Varial", family = "flip", difficulty = 4, description = "", contexts = listOf("flat")),
            Trick(id = "manual", name = "Manual", family = "manual", difficulty = 2, description = "", contexts = listOf("flat")),
            Trick(id = "tic-tac", name = "Tic-tac", family = "freestyle", difficulty = 1, description = "", contexts = listOf("flat")),
        ),
        progressions = emptyList(),
    )

    private fun claim(trickId: String, contextId: String, outcome: Outcome, mods: List<String> = emptyList()): ClaimFact {
        serial++
        return ClaimFact(
            claimId = "c$serial", trickId = trickId, contextId = contextId, modifierIds = mods, sessionId = "s$serial",
            evidence = ClaimEvidence("c$serial", "sha$serial", base + serial * hour, "s$serial", outcome),
        )
    }

    private operator fun ClaimFact.plus(other: ClaimFact): List<ClaimFact> = listOf(this, other)

    private fun bag(trickId: String, contextId: String) = (0 until 3).map { claim(trickId, contextId, Outcome.LANDED) }

    private fun rows(claims: List<ClaimFact> = emptyList(), goals: List<GoalFact> = emptyList()) =
        TrickStatuses.forSport(catalogue, claims, goals).associateBy { it.trickId }

    @Test
    fun `there is one row per catalogue trick, claimed or not`() {
        val all = TrickStatuses.forSport(catalogue, emptyList(), emptyList())
        assertEquals(catalogue.tricks.map { it.id }.toSet(), all.map { it.trickId }.toSet())
        assertEquals(catalogue.tricks.size, all.size)
        assertTrue(all.all { it.status == TrickStatus.NOT_TRIED && it.landedContextCount == 0 && !it.workingOn })
        val ollie = all.first { it.trickId == "ollie" }
        assertEquals("Ollie", ollie.name)
        assertEquals("ollie", ollie.family)
        assertEquals(2, ollie.difficulty)
    }

    @Test
    fun `status is the best across variants - bag, landed, sketchy, fail, bail, not tried`() {
        val claims = bag("ollie", "flat") + claim("ollie", "kerb", Outcome.LANDED) +
            claim("kickflip", "flat", Outcome.LANDED) +
            claim("heelflip", "flat", Outcome.SKETCHY) + claim("heelflip", "flat", Outcome.BAIL) +
            claim("varial", "flat", Outcome.FAIL) + claim("varial", "flat", Outcome.BAIL) +
            claim("manual", "flat", Outcome.BAIL)
        val r = rows(claims)
        assertEquals(TrickStatus.IN_THE_BAG, r.getValue("ollie").status)
        assertEquals(TrickStatus.LANDED, r.getValue("kickflip").status)
        assertEquals(TrickStatus.SKETCHY, r.getValue("heelflip").status)
        assertEquals(TrickStatus.FAIL, r.getValue("varial").status)
        assertEquals(TrickStatus.BAIL, r.getValue("manual").status)
        assertEquals(TrickStatus.NOT_TRIED, r.getValue("tic-tac").status)
    }

    @Test
    fun `a landed variant outranks an attempt-only one, and the bag outranks both`() {
        val claims = claim("kickflip", "flat", Outcome.SKETCHY) + claim("kickflip", "kerb", Outcome.LANDED)
        assertEquals(TrickStatus.LANDED, rows(claims).getValue("kickflip").status)
        val bagged = claims + bag("kickflip", "flat")
        assertEquals(TrickStatus.IN_THE_BAG, rows(bagged).getValue("kickflip").status)
    }

    @Test
    fun `the order is best first`() {
        assertEquals(
            listOf(TrickStatus.IN_THE_BAG, TrickStatus.LANDED, TrickStatus.SKETCHY, TrickStatus.FAIL, TrickStatus.BAIL, TrickStatus.NOT_TRIED),
            TrickStatus.entries.toList(),
        )
    }

    @Test
    fun `landedContextCount counts the distinct contexts landed at or above, not attempts or variants`() {
        val claims = bag("ollie", "flat") + claim("ollie", "kerb", Outcome.LANDED) +
            claim("ollie", "flat", Outcome.LANDED, mods = listOf("switch")) + // a second variant on flat: still one context
            claim("kickflip", "flat", Outcome.LANDED) + claim("kickflip", "kerb", Outcome.BAIL)
        val r = rows(claims)
        assertEquals(2, r.getValue("ollie").landedContextCount)
        assertEquals(1, r.getValue("kickflip").landedContextCount)
        assertEquals(0, r.getValue("tic-tac").landedContextCount)
    }

    @Test
    fun `working on is a goal on the trick, or a best status of sketchy, fail or bail`() {
        val claims = claim("heelflip", "flat", Outcome.SKETCHY) + claim("varial", "flat", Outcome.FAIL) +
            claim("manual", "flat", Outcome.BAIL) + claim("kickflip", "flat", Outcome.LANDED)
        val r = rows(claims, goals = listOf(GoalFact("tic-tac", "flat", 1)))
        assertTrue(r.getValue("tic-tac").workingOn, "a goal")
        assertTrue(r.getValue("heelflip").workingOn)
        assertTrue(r.getValue("varial").workingOn)
        assertTrue(r.getValue("manual").workingOn)
        assertTrue(!r.getValue("kickflip").workingOn, "landed, no goal")
        assertTrue(!r.getValue("ollie").workingOn, "not tried, no goal")
    }

    @Test
    fun `bestLandedCount is the most distinct landed clips of any one variant`() {
        val claims = bag("kickflip", "flat").take(2) +      // two on flat
            listOf(claim("kickflip", "kerb", Outcome.LANDED)) + // one on the kerb
            claim("heelflip", "flat", Outcome.SKETCHY) +        // attempted, never landed
            bag("ollie", "flat") + bag("ollie", "flat")         // six on one variant
        val r = rows(claims)
        assertEquals(2, r.getValue("kickflip").bestLandedCount, "the best variant, not the sum")
        assertEquals(0, r.getValue("heelflip").bestLandedCount, "sketchy is not landed")
        assertEquals(6, r.getValue("ollie").bestLandedCount, "not capped at the bag size")
        assertEquals(0, r.getValue("varial").bestLandedCount, "not tried")
    }

    // ---- grouping -------------------------------------------------------

    private fun row(id: String, family: String, difficulty: Int, status: TrickStatus = TrickStatus.NOT_TRIED, working: Boolean = false, name: String = id) =
        TrickStatusRow(id, name, family, difficulty, status, if (status <= TrickStatus.LANDED) 1 else 0, working)

    private val sample = listOf(
        row("b-hard", "flip", 6, TrickStatus.LANDED),
        row("a-easy", "flip", 3, TrickStatus.IN_THE_BAG),
        row("c-mid", "flip", 3, TrickStatus.NOT_TRIED, name = "Bravo"),
        row("tic-tac", "freestyle", 1, TrickStatus.SKETCHY, working = true),
        row("manual", "manual", 3, TrickStatus.NOT_TRIED),
        row("ollie", "ollie", 3, TrickStatus.BAIL, working = true),
    )

    @Test
    fun `groups are ordered by their easiest trick then name, rows by difficulty then name`() {
        val groups = TrickListGrouping.group(sample, TrickListFilter.ALL)
        assertEquals(listOf("freestyle", "flip", "manual", "ollie"), groups.map { it.familyId })
        assertEquals(listOf("Freestyle", "Flip", "Manual", "Ollie"), groups.map { it.name })
        // difficulty 3 ties between "a-easy" and "Bravo": name order ignores case; then the difficulty-6 one.
        assertEquals(listOf("a-easy", "Bravo", "b-hard"), groups[1].rows.map { it.name })
    }

    @Test
    fun `each filter keeps only its rows and drops empty groups`() {
        fun ids(filter: TrickListFilter) = TrickListGrouping.group(sample, filter).flatMap { g -> g.rows.map { it.trickId } }.toSet()
        assertEquals(sample.map { it.trickId }.toSet(), ids(TrickListFilter.ALL))
        assertEquals(setOf("tic-tac", "ollie"), ids(TrickListFilter.WORKING_ON))
        assertEquals(setOf("c-mid", "manual"), ids(TrickListFilter.NOT_TRIED))
        assertEquals(setOf("b-hard", "a-easy"), ids(TrickListFilter.LANDED))
        assertEquals(setOf("a-easy"), ids(TrickListFilter.IN_THE_BAG))
        assertTrue(TrickListGrouping.group(sample, TrickListFilter.IN_THE_BAG).all { it.rows.isNotEmpty() })
        assertEquals(listOf("flip"), TrickListGrouping.group(sample, TrickListFilter.IN_THE_BAG).map { it.familyId })
        assertTrue(TrickListGrouping.group(emptyList(), TrickListFilter.ALL).isEmpty())
    }
}
