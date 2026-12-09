package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [Recommendations] turns a sport's catalogue and the rider's claims into
 * "what should I try next?" suggestions (spec §17): same trick on a new
 * context, catalogue progression edges, and "almost in the bag" variants.
 */
class RecommendationsTest {

    private val hour = 60 * 60 * 1000L
    private val base = 1_700_000_000_000L

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = listOf(
            Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT),
            Context(id = "bank", name = "Bank", category = ContextCategory.TRANSITION),
            Context(id = "kerb", name = "Kerb", category = ContextCategory.STREET),
        ),
        modifiers = emptyList(),
        tricks = listOf(
            Trick(
                id = "ollie",
                name = "Ollie",
                family = "ollie",
                difficulty = 2,
                description = "Pop and jump.",
                contexts = listOf("flat", "bank", "kerb"),
            ),
            Trick(
                id = "kickflip",
                name = "Kickflip",
                family = "flip",
                difficulty = 3,
                description = "Flip it.",
                contexts = listOf("flat", "kerb"),
            ),
            Trick(
                id = "tic-tac",
                name = "Tic-tac",
                family = "freestyle",
                difficulty = 1,
                description = "Chain kickturns.",
                contexts = listOf("flat"),
            ),
        ),
        progressions = listOf(
            Progression(from = "ollie", to = "kickflip", hint = "You've got the ollie. Try a kickflip next."),
            Progression(from = "tic-tac", to = "ollie", hint = "You've got the tic-tac. Try popping an ollie next."),
        ),
    )

    private fun fact(
        claimId: String,
        trickId: String,
        contextId: String,
        at: Long,
        outcome: Outcome = Outcome.LANDED,
        sha: String = claimId,
        session: String = "s1",
        modifierIds: List<String> = emptyList(),
    ) = ClaimFact(
        claimId = claimId,
        trickId = trickId,
        contextId = contextId,
        modifierIds = modifierIds,
        sessionId = session,
        evidence = ClaimEvidence(claimId = claimId, sourceSha256 = sha, capturedAt = at, sessionId = session, outcome = outcome),
    )

    @Test
    fun `no claims yields no suggestions`() {
        val result = Recommendations.forSport(catalogue, emptyList())
        assertTrue(result.suggestions.isEmpty())
        assertTrue(result.almostInBag.isEmpty())
    }

    @Test
    fun `suggests the same trick on a new context, preferring the easier obstacle`() {
        // §36a replaced "a context the rider already uses" with the context
        // step: both candidates keep the ollie at difficulty 2 here (no steps
        // in this fixture), so the tie falls to the context name, "Bank".
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "tic-tac", "bank", base + hour),
        )
        val result = Recommendations.forSport(catalogue, claims)
        val newContext = result.suggestions.first { it.kind == SuggestionKind.NEW_CONTEXT && it.trickId == "ollie" }
        assertEquals("bank", newContext.contextId)
        assertTrue(newContext.reason.isNotBlank())
    }

    @Test
    fun `the context it says you've got a trick on is one you've got that trick on`() {
        // The kickflip has only ever been landed on the kerb, a month back.
        // The tic-tac was landed on flat yesterday. Recency used to be pooled
        // across every trick, so the most recent context won outright and the
        // rider was told "You've got the kickflip on Flat ground".
        val claims = listOf(
            fact("c1", "kickflip", "kerb", base),
            fact("c2", "tic-tac", "flat", base + 30 * 24 * hour),
        )
        val result = Recommendations.forSport(catalogue, claims)
        val newContext = result.suggestions.first { it.kind == SuggestionKind.NEW_CONTEXT && it.trickId == "kickflip" }
        assertTrue(
            newContext.reason.startsWith("You've got the Kickflip on Kerb."),
            "the kickflip is a kerb trick for this rider, not a flat one: ${newContext.reason}",
        )
    }

    @Test
    fun `does not suggest a context the trick has already landed`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "ollie", "bank", base + hour),
            fact("c3", "ollie", "kerb", base + 2 * hour),
        )
        val result = Recommendations.forSport(catalogue, claims)
        assertTrue(result.suggestions.none { it.kind == SuggestionKind.NEW_CONTEXT && it.trickId == "ollie" })
    }

    @Test
    fun `suggests a progression edge once the from trick is landed and the to trick is untouched`() {
        val claims = listOf(fact("c1", "ollie", "flat", base))
        val result = Recommendations.forSport(catalogue, claims)
        val progression = result.suggestions.first { it.kind == SuggestionKind.PROGRESSION }
        assertEquals("kickflip", progression.trickId)
        assertEquals("You've got the ollie. Try a kickflip next.", progression.reason)
    }

    @Test
    fun `does not suggest a progression edge once the to trick has been attempted`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base),
            fact("c2", "kickflip", "flat", base + hour, outcome = Outcome.BAIL),
        )
        val result = Recommendations.forSport(catalogue, claims)
        assertTrue(result.suggestions.none { it.kind == SuggestionKind.PROGRESSION && it.trickId == "kickflip" })
    }

    @Test
    fun `flags a variant as almost in the bag one clip short of the default three`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, sha = "a"),
            fact("c2", "ollie", "flat", base + 2 * hour, sha = "b"),
        )
        val result = Recommendations.forSport(catalogue, claims)
        val almost = result.almostInBag.single()
        assertEquals("ollie", almost.trickId)
        assertEquals("flat", almost.contextId)
        assertEquals(SuggestionKind.ALMOST_IN_BAG, almost.kind)
    }

    @Test
    fun `a variant already in the bag is not almost in the bag`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, sha = "a"),
            fact("c2", "ollie", "flat", base + 2 * hour, sha = "b"),
            fact("c3", "ollie", "flat", base + 4 * hour, sha = "c"),
        )
        val result = Recommendations.forSport(catalogue, claims)
        assertTrue(result.almostInBag.isEmpty())
    }

    /**
     * "Almost in the bag" is one suggestion per *variant*, and a variant
     * carries its modifiers -- so the row the Bag draws has to key on them
     * too, or a rider one clip short on both the plain and the switch version
     * of a trick hands Compose two rows with the same key and the Bag throws
     * instead of drawing.
     */
    @Test
    fun `two variants of the same trick and context are two rows with keys of their own`() {
        val claims = listOf(
            fact("c1", "ollie", "flat", base, sha = "a"),
            fact("c2", "ollie", "flat", base + 2 * hour, sha = "b"),
            fact("c3", "ollie", "flat", base + 4 * hour, sha = "c", modifierIds = listOf("switch")),
            fact("c4", "ollie", "flat", base + 6 * hour, sha = "d", modifierIds = listOf("switch")),
        )
        val almost = Recommendations.forSport(catalogue, claims).almostInBag
        assertEquals(2, almost.size)
        assertEquals(almost.size, almost.map { it.rowKey }.toSet().size, "duplicate keys among ${almost.map { it.rowKey }}")
    }

    @Test
    fun `respects the suggestion limit`() {
        val claims = listOf(fact("c1", "ollie", "flat", base))
        val result = Recommendations.forSport(catalogue, claims, limit = 1)
        assertTrue(result.suggestions.size <= 1)
    }

    /**
     * §36 review, the owner's son's complaint: a rider with six landed tricks
     * used to see six "same trick, new obstacle" suggestions and never a
     * progression. Capped at two, with progressions filling the slots the
     * cap freed up.
     */
    @Test
    fun `at most two new-context suggestions appear, backfilled by a progression`() {
        val catalogue = Catalogue(
            schemaVersion = 1,
            sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
            contexts = listOf(
                Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT),
                Context(id = "kerb", name = "Kerb", category = ContextCategory.STREET),
            ),
            modifiers = emptyList(),
            tricks = listOf(
                Trick(id = "a", name = "A", family = "f", difficulty = 1, description = "", contexts = listOf("flat", "kerb")),
                Trick(id = "b", name = "B", family = "f", difficulty = 1, description = "", contexts = listOf("flat", "kerb")),
                Trick(id = "c", name = "C", family = "f", difficulty = 1, description = "", contexts = listOf("flat", "kerb")),
                Trick(id = "d", name = "D", family = "f", difficulty = 1, description = "", contexts = listOf("flat")),
            ),
            progressions = listOf(Progression(from = "a", to = "d", hint = "Try D next.")),
        )
        val claims = listOf(
            fact("c1", "a", "flat", base),
            fact("c2", "b", "flat", base + hour),
            fact("c3", "c", "flat", base + 2 * hour),
        )
        val result = Recommendations.forSport(catalogue, claims, limit = 6)

        assertEquals(2, result.suggestions.count { it.kind == SuggestionKind.NEW_CONTEXT })
        assertTrue(
            result.suggestions.any { it.trickId == "d" },
            "the progression should fill the slot the cap freed up: ${result.suggestions}",
        )
    }

    /**
     * §36 review: `catalogue.progressions` alone missed a trick reachable
     * only through `prerequisites` -- the wallride, wallie and the other
     * seven the 2026-09-23 review found.
     */
    @Test
    fun `a trick reachable only through prerequisites is suggested once every one is landed`() {
        val catalogue = Catalogue(
            schemaVersion = 1,
            sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
            contexts = listOf(Context(id = "flat", name = "Flat ground", category = ContextCategory.FLAT)),
            modifiers = emptyList(),
            tricks = listOf(
                Trick(id = "ollie", name = "Ollie", family = "f", difficulty = 1, description = "", contexts = listOf("flat")),
                Trick(id = "kickflip", name = "Kickflip", family = "f", difficulty = 2, description = "", contexts = listOf("flat")),
                Trick(
                    id = "wallie",
                    name = "Wallie",
                    family = "f",
                    difficulty = 5,
                    description = "",
                    prerequisites = listOf("ollie", "kickflip"),
                    contexts = listOf("flat"),
                ),
            ),
            // No progression edge reaches "wallie" at all: it is only
            // reachable through its prerequisites.
            progressions = emptyList(),
        )

        val partial = Recommendations.forSport(catalogue, listOf(fact("c1", "ollie", "flat", base)))
        assertTrue(partial.suggestions.none { it.trickId == "wallie" }, "kickflip is not landed yet")

        val full = Recommendations.forSport(
            catalogue,
            listOf(fact("c1", "ollie", "flat", base), fact("c2", "kickflip", "flat", base + hour)),
        )
        assertTrue(
            full.suggestions.any { it.trickId == "wallie" },
            "every prerequisite is landed, so wallie should now be reachable: ${full.suggestions}",
        )
    }

    @Test
    fun `starters are the lowest-difficulty tricks in the catalogue`() {
        val starters = Recommendations.starters(catalogue, limit = 2)
        assertEquals(listOf("tic-tac", "ollie"), starters.map { it.trickId })
        assertTrue(starters.all { it.kind == SuggestionKind.STARTER })
    }

    // ------------------------------------------------------------------
    // §36a, the difficulty matrix
    // ------------------------------------------------------------------

    private fun ctx(id: String, name: String, step: Int, category: ContextCategory = ContextCategory.STREET) =
        Context(id = id, name = name, category = category, step = step)

    private fun trick(id: String, difficulty: Int, contexts: List<String>, prerequisites: List<String> = emptyList(), family: String = id) =
        Trick(
            id = id, name = id.replaceFirstChar { it.uppercase() }, family = family, difficulty = difficulty,
            description = "", prerequisites = prerequisites, contexts = contexts,
        )

    private val allContexts = listOf("flat", "kerb", "ledge", "rail", "stairs", "gap")

    private val ladder = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = listOf(
            ctx("flat", "Flat ground", 0, ContextCategory.FLAT),
            ctx("kerb", "Kerb", 1),
            ctx("ledge", "Ledge", 2),
            ctx("rail", "Rail", 3),
            ctx("stairs", "Stair set", 4),
            ctx("gap", "Gap", 4),
        ),
        modifiers = listOf(
            Modifier("fakie", "Fakie", ModifierGroup.STANCE, 1, ""),
            Modifier("nollie", "Nollie", ModifierGroup.STANCE, 2, ""),
            Modifier("switch", "Switch", ModifierGroup.STANCE, 2, ""),
            Modifier("indy", "Indy", ModifierGroup.GRAB, 1, ""),
        ),
        tricks = listOf(
            trick("ollie", 2, allContexts),
            trick("manual", 2, listOf("flat", "ledge")),
            trick("shove-it", 2, listOf("flat")),
            trick("kickflip", 3, allContexts, prerequisites = listOf("ollie")),
            trick("heelflip", 3, allContexts, prerequisites = listOf("ollie")),
            trick("pop-shove-it", 3, listOf("flat", "kerb"), prerequisites = listOf("ollie", "shove-it")),
            trick("boardslide", 4, listOf("ledge", "rail"), prerequisites = listOf("ollie")),
            trick("varial-flip", 4, listOf("flat", "kerb"), prerequisites = listOf("kickflip")),
            trick("hardflip", 5, listOf("flat"), prerequisites = listOf("kickflip")),
            trick("tre-flip", 6, listOf("flat"), prerequisites = listOf("kickflip")),
            trick("impossible", 8, listOf("flat"), prerequisites = listOf("kickflip")),
        ),
        progressions = listOf(
            Progression("ollie", "kickflip", "Ollie to kickflip."),
            Progression("ollie", "heelflip", "Ollie to heelflip."),
            Progression("kickflip", "varial-flip", "Kickflip to varial."),
        ),
    )

    private var serial = 0

    /** Three distinct landed clips: in the bag. */
    private fun bag(trickId: String, contextId: String, modifierIds: List<String> = emptyList()): List<ClaimFact> =
        (0 until 3).map {
            serial++
            fact("bag$serial", trickId, contextId, base + serial * hour, sha = "sha$serial", session = "sess$serial", modifierIds = modifierIds)
        }

    private fun landedOnce(trickId: String, contextId: String): ClaimFact {
        serial++
        return fact("one$serial", trickId, contextId, base + serial * hour, sha = "sha$serial", session = "sess$serial")
    }

    private fun diff(catalogue: Catalogue, s: Suggestion) =
        Difficulty.of(catalogue, s.trickId, s.contextId, s.modifierIds)

    @Test
    fun `the son's case - an ollie on flat and kerb is not told to ollie a gap or stairs`() {
        val claims = bag("ollie", "flat") + bag("ollie", "kerb")
        // level: bagged variants are ollie/flat 2 and ollie/kerb 3; with two, the lower one.
        val level = 2
        val result = Recommendations.forSport(ladder, claims)
        assertTrue(result.suggestions.isNotEmpty())
        assertTrue(
            result.suggestions.none { it.trickId == "ollie" && it.contextId in setOf("gap", "stairs", "rail") },
            "no ollie on a gap, stairs or rail: ${result.suggestions}",
        )
        result.suggestions.forEach {
            assertTrue(diff(ladder, it)!! in level..level + 2, "outside the band: $it")
            assertEquals(diff(ladder, it), it.difficulty)
        }
    }

    @Test
    fun `the son's case on the real skate catalogue`() {
        val real = realSkate()
        val claims = bag("ollie", "flat") + bag("ollie", "kerb")
        val result = Recommendations.forSport(real, claims)
        println("SONS-CASE " + result.suggestions.joinToString(" // ") { "${it.modifierNames.joinToString(" ")} ${it.trickName} · ${it.contextName} · d${it.difficulty} · ${it.kind}".trim() })
        assertTrue(result.suggestions.isNotEmpty())
        assertTrue(
            result.suggestions.none { it.trickId == "ollie" && it.contextId in setOf("gap", "stairs", "rail", "hubba") },
            "${result.suggestions}",
        )
        result.suggestions.forEach { assertTrue(Difficulty.of(real, it.trickId, it.contextId, it.modifierIds)!! in 2..4, "$it") }
        // "Nollie ollie" is the catalogue's own trick, "Nollie": no second card for it.
        assertTrue(result.suggestions.none { it.kind == SuggestionKind.NEW_MODIFIER && it.trickId == "ollie" && it.modifierIds == listOf("nollie") }, "${result.suggestions}")
        result.suggestions.filter { it.kind == SuggestionKind.NEW_MODIFIER }.forEach { s ->
            val stance = s.modifierIds.single()
            assertNull(real.trick("$stance-${s.trickId}"), "a catalogue trick already: $s")
            assertTrue(real.tricks.none { it.name.equals("${s.modifierNames.single()} ${s.trickName}", ignoreCase = true) }, "a catalogue trick already: $s")
        }
    }

    @Test
    fun `a stance trick in the bag gets no stance of its own on the real skate catalogue`() {
        val real = realSkate()
        val claims = bag("ollie", "flat") + bag("ollie", "kerb") + bag("fakie-ollie", "flat") +
            bag("switch-ollie", "flat") + bag("switch-kickflip", "flat") + bag("nose-manual-fakie", "flat")
        val result = Recommendations.forSport(real, claims, limit = 40)
        val stanceCards = result.suggestions.filter { it.kind == SuggestionKind.NEW_MODIFIER }
        assertTrue(
            stanceCards.none { it.trickId.startsWith("fakie-") || it.trickId.startsWith("switch-") || it.trickId == "nose-manual-fakie" },
            "a stance on a stance trick: $stanceCards",
        )
        assertTrue(result.suggestions.none { it.trickName.startsWith("Fakie Fakie") || it.modifierNames.any { m -> it.trickName.startsWith(m, ignoreCase = true) } }, "${result.suggestions}")
    }

    @Test
    fun `a stance trick is told by its id or its name, in any sport`() {
        val custom = ladder.copy(
            tricks = ladder.tricks + listOf(
                trick("opposite-spin", 4, listOf("flat")),
                Trick(id = "odd", name = "Switch odd", family = "odd", difficulty = 3, description = "", prerequisites = emptyList(), contexts = listOf("flat")),
                // "Fakie ollie" as a trick of its own, by name only.
                Trick(id = "ollie-fakie", name = "Fakie ollie", family = "ollie", difficulty = 3, description = "", prerequisites = emptyList(), contexts = listOf("flat")),
            ),
        )
        val claims = bag("opposite-spin", "flat") + bag("odd", "flat") + bag("ollie", "flat")
        val stanceCards = Recommendations.forSport(custom, claims, limit = 40).suggestions.filter { it.kind == SuggestionKind.NEW_MODIFIER }
        assertTrue(stanceCards.none { it.trickId == "opposite-spin" || it.trickId == "odd" }, "$stanceCards")
        // ollie: fakie is a catalogue trick by name, so only nollie and switch are offered.
        assertTrue(stanceCards.none { it.trickId == "ollie" && it.modifierIds == listOf("fakie") }, "$stanceCards")
    }

    @Test
    fun `the first suggestions row puts a new trick between two next obstacles`() {
        // ollie, manual and shove-it landed once on flat: two next obstacles (ollie/kerb, manual/ledge) and new tricks.
        val claims = listOf("ollie", "manual", "shove-it").map { landedOnce(it, "flat") }
        val result = Recommendations.forSport(ladder, claims, limit = 3)
        assertEquals(3, result.suggestions.size, "${result.suggestions}")
        assertEquals(2, result.suggestions.count { it.kind == SuggestionKind.NEW_CONTEXT }, "${result.suggestions}")
        assertEquals(SuggestionKind.PROGRESSION, result.suggestions[1].kind, "N should sit between the two: ${result.suggestions}")
    }

    @Test
    fun `three goals and two next obstacles leave a new trick between them`() {
        val claims = listOf("ollie", "manual", "shove-it").map { landedOnce(it, "flat") }
        val goals = listOf(GoalFact("kickflip", "gap", 1), GoalFact("heelflip", "gap", 2), GoalFact("boardslide", "rail", 3))
        val result = Recommendations.forSport(ladder, claims, goals = goals, limit = 6)
        val mixed = result.suggestions.dropWhile { it.kind == SuggestionKind.WORKING_ON }
        mixed.zipWithNext().forEach { (a, b) ->
            assertTrue(
                !(a.kind == b.kind && a.kind == SuggestionKind.NEW_CONTEXT) || mixed.none { it.kind == SuggestionKind.PROGRESSION },
                "two next obstacles side by side: $mixed",
            )
        }
    }

    @Test
    fun `a rider with ten easy bagged tricks gets six suggestions, all in the band, on the real skate catalogue`() {
        val real = realSkate()
        val easiest = real.tricks.filter { it.difficulty <= 3 }.sortedWith(compareBy({ it.difficulty }, { it.id })).take(10)
        assertEquals(10, easiest.size)
        val claims = easiest.flatMap { t -> bag(t.id, t.contexts.minByOrNull { real.context(it)!!.step ?: 0 }!!) }
        val bagged = easiest.map { t ->
            Difficulty.of(real, t.id, t.contexts.minByOrNull { real.context(it)!!.step ?: 0 }!!, emptyList())!!
        }.sortedDescending()
        val level = bagged[1]
        val result = Recommendations.forSport(real, claims)
        assertEquals(6, result.suggestions.size, "${result.suggestions}")
        result.suggestions.forEach {
            assertTrue(Difficulty.of(real, it.trickId, it.contextId, it.modifierIds)!! in level..level + 2, "level $level: $it")
        }
        assertEquals(result.suggestions.size, result.suggestions.map { it.rowKey }.toSet().size)
    }

    /** The real skate catalogue. A missing file fails the test: a silent pass would hide a broken working directory. */
    private fun realSkate(): Catalogue {
        val file = java.io.File("../catalogue/skate.json")
        assertTrue(file.exists(), "catalogue/skate.json not found from ${java.io.File(".").absoluteFile.normalize()}")
        return CatalogueLoader.parse(file.readText())
    }

    @Test
    fun `working on comes first, at most three, and ignores what is hidden`() {
        val claims = bag("ollie", "flat") + bag("ollie", "kerb")
        val goals = listOf(
            GoalFact("kickflip", "gap", createdAt = 5),
            GoalFact("heelflip", "stairs", createdAt = 10),
            GoalFact("boardslide", "rail", createdAt = 30),
            GoalFact("hardflip", "flat", createdAt = 20),
        )
        val hidden = HiddenSuggestions(trickIds = setOf("heelflip"), contextIds = setOf("gap"))
        val result = Recommendations.forSport(ladder, claims, goals = goals, hidden = hidden)

        val working = result.suggestions.takeWhile { it.kind == SuggestionKind.WORKING_ON }
        assertEquals(3, working.size)
        // kickflip/gap is in a hidden context and heelflip is a hidden trick: both stay, the rider chose them.
        assertEquals(
            listOf("kickflip" to "gap", "heelflip" to "stairs", "hardflip" to "flat"),
            working.map { it.trickId to it.contextId },
            "oldest first; the newest goal is cut by the cap",
        )
        assertEquals(3, result.suggestions.count { it.kind == SuggestionKind.WORKING_ON })
        assertEquals("You said you're working on this.", working.first().reason)
    }

    @Test
    fun `a goal already landed is not working on`() {
        val claims = bag("ollie", "flat") + landedOnce("kickflip", "kerb")
        val result = Recommendations.forSport(ladder, claims, goals = listOf(GoalFact("kickflip", "kerb", 1)))
        assertTrue(result.suggestions.none { it.kind == SuggestionKind.WORKING_ON })
    }

    @Test
    fun `a hidden trick never comes back and a hidden context is never offered`() {
        val claims = bag("ollie", "flat") + bag("ollie", "kerb") + bag("manual", "flat")
        val baseline = Recommendations.forSport(ladder, claims, limit = 20)
        assertTrue(baseline.suggestions.any { it.trickId == "kickflip" }, "fixture needs a kickflip suggestion")

        val hidden = HiddenSuggestions(trickIds = setOf("kickflip"), contextIds = setOf("ledge", "kerb"))
        val result = Recommendations.forSport(ladder, claims, hidden = hidden, limit = 20)
        assertTrue(result.suggestions.none { it.trickId == "kickflip" }, "${result.suggestions}")
        assertTrue(result.suggestions.none { it.contextId in hidden.contextIds }, "${result.suggestions}")
    }

    @Test
    fun `at most two next-obstacle and two stance suggestions, and a next obstacle is never more than two steps up`() {
        // Plenty of owned tricks on flat (step 0): every one could go up an obstacle or take a stance.
        val claims = listOf("ollie", "manual", "shove-it", "kickflip", "heelflip", "pop-shove-it").flatMap { bag(it, "flat") }
        val result = Recommendations.forSport(ladder, claims, limit = 6)
        assertTrue(result.suggestions.count { it.kind == SuggestionKind.NEW_CONTEXT } <= 2, "${result.suggestions}")
        assertTrue(result.suggestions.count { it.kind == SuggestionKind.NEW_MODIFIER } <= 2, "${result.suggestions}")
        val widest = Recommendations.forSport(ladder, claims, limit = 40)
        widest.suggestions.filter { it.kind == SuggestionKind.NEW_CONTEXT }.forEach {
            assertTrue(ladder.context(it.contextId)!!.step!! <= 2, "a +3 jump: $it")
        }
    }

    @Test
    fun `a stance suggestion is a bagged variant plus one stance modifier, named`() {
        val claims = bag("kickflip", "flat") + bag("ollie", "flat")
        val set = Recommendations.forSport(ladder, claims, limit = 40)
        val stance = set.suggestions.filter { it.kind == SuggestionKind.NEW_MODIFIER }
        assertTrue(stance.isNotEmpty(), "${set.suggestions}")
        stance.forEach {
            assertEquals("flat", it.contextId)
            assertEquals(1, it.modifierIds.size)
            assertEquals(ModifierGroup.STANCE, ladder.modifier(it.modifierIds.single())!!.group)
            assertEquals(listOf(ladder.modifier(it.modifierIds.single())!!.name), it.modifierNames)
            assertTrue(it.reason.endsWith("Try it ${it.modifierNames.single().lowercase()}."), it.reason)
        }
        // A variant that has a stance already is not offered another.
        val withSwitch = Recommendations.forSport(ladder, bag("kickflip", "flat", listOf("switch")), limit = 40)
        assertTrue(withSwitch.suggestions.none { it.kind == SuggestionKind.NEW_MODIFIER })
        // ...and a variant already claimed is not offered again.
        val both = Recommendations.forSport(ladder, bag("kickflip", "flat") + landedOnce("kickflip", "flat").copy(modifierIds = listOf("fakie")), limit = 40)
        assertTrue(both.suggestions.none { it.kind == SuggestionKind.NEW_MODIFIER && it.modifierIds == listOf("fakie") })
    }

    @Test
    fun `new tricks widen the band one step at a time, never past level plus four`() {
        // Bagged: shove-it/flat only -> level 2. Band 2..4 holds ollie, manual, kickflip... so give a
        // catalogue where the only unclaimed tricks are hard.
        val hard = ladder.copy(
            tricks = listOf(
                trick("shove-it", 2, listOf("flat")),
                trick("a", 5, listOf("flat")),
                trick("b", 6, listOf("flat")),
                trick("c", 7, listOf("flat")),
            ),
            progressions = emptyList(),
        )
        val result = Recommendations.forSport(hard, bag("shove-it", "flat"), limit = 6)
        assertEquals(listOf("a", "b"), result.suggestions.filter { it.kind == SuggestionKind.PROGRESSION }.map { it.trickId }.sorted())
        assertTrue(result.suggestions.none { it.trickId == "c" }, "level+5 is out: ${result.suggestions}")
    }

    @Test
    fun `the band holds - outside level to level plus two only when widening was needed`() {
        val claims = bag("ollie", "flat") + bag("ollie", "kerb")
        val result = Recommendations.forSport(ladder, claims, limit = 6)
        // Plenty of candidates inside 2..4 on this ladder, so none is outside it.
        result.suggestions.forEach { assertTrue(it.difficulty!! in 2..4, "$it") }
    }

    @Test
    fun `widening happens only when the band cannot fill the row`() {
        val sparse = ladder.copy(
            tricks = listOf(
                trick("shove-it", 2, listOf("flat")),
                trick("in1", 2, listOf("flat")),
                trick("in2", 3, listOf("flat")),
                trick("in3", 4, listOf("flat")),
                trick("out", 5, listOf("flat")),
                trick("far", 7, listOf("flat")),
            ),
            progressions = emptyList(),
        )
        val claims = listOf(landedOnce("shove-it", "flat")) // level 2, band 2..4; nothing bagged, so no stance cards
        val three = Recommendations.forSport(sparse, claims, limit = 3).suggestions.filter { it.kind == SuggestionKind.PROGRESSION }
        assertEquals(listOf("in1", "in2", "in3"), three.map { it.trickId }.sorted(), "the band fills three slots")
        val four = Recommendations.forSport(sparse, claims, limit = 4).suggestions.filter { it.kind == SuggestionKind.PROGRESSION }
        assertTrue(four.any { it.trickId == "out" }, "a fourth slot widens to level+3: $four")
        assertTrue(four.none { it.trickId == "far" }, "level+5 is out: $four")
        val one = Recommendations.forSport(sparse, claims, limit = 1).suggestions
        assertEquals(1, one.size)
        assertTrue(one.single().difficulty!! in 2..4, "one slot does not widen: $one")
    }

    @Test
    fun `a goal on a trick's best next obstacle leaves its second best on offer`() {
        val claims = listOf(landedOnce("ollie", "flat"))
        val plain = Recommendations.forSport(ladder, claims, limit = 40).suggestions.single { it.kind == SuggestionKind.NEW_CONTEXT }
        assertEquals("kerb", plain.contextId)
        val result = Recommendations.forSport(ladder, claims, goals = listOf(GoalFact("ollie", "kerb", 1)), limit = 40)
        assertEquals("kerb", result.suggestions.single { it.kind == SuggestionKind.WORKING_ON }.contextId)
        assertEquals("ledge", result.suggestions.single { it.kind == SuggestionKind.NEW_CONTEXT }.contextId, "${result.suggestions}")
    }

    @Test
    fun `old claims on a trick the catalogue lost do not drop the level to the floor`() {
        val twoContexts = ladder.copy(tricks = ladder.tricks.map { if (it.id == "ollie") it.copy(contexts = listOf("flat", "ledge")) else it })
        val claims = bag("gone", "flat") + listOf(landedOnce("ollie", "flat"))
        val result = Recommendations.forSport(twoContexts, claims, limit = 40)
        // Level 2 from the landed ollie (band 2..4, so the ledge at 4 is in); an emptied pool would give level 1 (band 1..3).
        assertTrue(result.suggestions.any { it.kind == SuggestionKind.NEW_CONTEXT && it.contextId == "ledge" }, "${result.suggestions}")
    }

    @Test
    fun `a new trick goes on the easiest obstacle the rider has landed on, never a harder one to fit the band`() {
        val claims = bag("ollie", "stairs") + bag("ollie", "gap") + bag("ollie", "kerb") // level 6
        val result = Recommendations.forSport(ladder, claims, limit = 40)
        val kickflip = result.suggestions.single { it.kind == SuggestionKind.PROGRESSION && it.trickId == "kickflip" }
        assertEquals("kerb", kickflip.contextId, "${result.suggestions}")
        // Flat, once ridden, is the easiest.
        val withFlat = Recommendations.forSport(ladder, claims + bag("ollie", "flat"), limit = 40)
        assertEquals("flat", withFlat.suggestions.single { it.kind == SuggestionKind.PROGRESSION && it.trickId == "kickflip" }.contextId)
        result.suggestions.filter { it.kind == SuggestionKind.PROGRESSION }.forEach { assertTrue(it.contextId !in setOf("gap", "stairs"), "$it") }
    }

    @Test
    fun `an easy unattempted trick still shows for a stronger rider, after the ones in the band`() {
        val withEasy = ladder.copy(tricks = ladder.tricks + trick("easy", 1, listOf("flat", "kerb"), prerequisites = listOf("ollie")))
        val claims = bag("ollie", "stairs") + bag("ollie", "gap") + bag("ollie", "kerb") // level 6
        val result = Recommendations.forSport(withEasy, claims, limit = 40)
        val easy = result.suggestions.single { it.trickId == "easy" }
        assertEquals("kerb", easy.contextId)
        assertTrue(easy.difficulty!! < 6)
        val news = result.suggestions.filter { it.kind == SuggestionKind.PROGRESSION }
        val firstBelowLevel = news.indexOfFirst { it.difficulty!! < 6 }
        assertTrue(firstBelowLevel > 0 && news.drop(firstBelowLevel).all { it.difficulty!! < 6 }, "easier ones rank after the band: $news")
        assertTrue(news.all { (it.difficulty ?: 0) <= 6 + 2 || it.trickId == "easy" }, "$news")
    }

    @Test
    fun `the result is the same whatever order the claims and the modifier ids come in`() {
        val claims = bag("ollie", "flat") + bag("ollie", "kerb") +
            bag("kickflip", "flat", listOf("switch", "indy")) + bag("manual", "flat") + landedOnce("heelflip", "flat")
        val expected = Recommendations.forSport(ladder, claims, limit = 6)
        val reordered = claims.reversed().map { it.copy(modifierIds = it.modifierIds.reversed()) }
        assertEquals(expected, Recommendations.forSport(ladder, reordered, limit = 6))
        assertEquals(expected, Recommendations.forSport(ladder, claims.shuffled(java.util.Random(7)), limit = 6))
    }

    @Test
    fun `a trick with no prerequisites and no edge is a candidate, with its own reason`() {
        val result = Recommendations.forSport(ladder, bag("ollie", "flat"), limit = 40)
        val manual = result.suggestions.first { it.trickId == "manual" }
        assertEquals(SuggestionKind.PROGRESSION, manual.kind)
        assertEquals("A step up from what's in your bag.", manual.reason)
        val kickflip = result.suggestions.first { it.trickId == "kickflip" }
        assertEquals("Ollie to kickflip.", kickflip.reason)
    }
}
