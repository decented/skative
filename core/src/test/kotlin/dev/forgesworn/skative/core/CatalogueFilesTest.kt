package dev.forgesworn.skative.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The three catalogue files that ship, read by the loader that reads them on
 * a phone (decisions-v0.2 §9).
 *
 * `validate.mjs` checks the JSON, but it is a different program in a different
 * language and nothing ran it in CI against the parser; [CatalogueLoaderTest]
 * checks the parser, but against a fixture. Between the two, scooter.json and
 * bmx.json had never been parsed by anything at all -- a build could ship a
 * catalogue that crashed the moment a rider opened the BMX tab.
 *
 * Skipped rather than failed when the files are not there, so a checkout
 * without them still builds.
 */
class CatalogueFilesTest {

    private fun catalogue(sport: Sport): Catalogue? {
        val file = File("../catalogue/${sport.id}.json")
        return if (file.exists()) CatalogueLoader.parse(file.readText()) else null
    }

    @Test
    fun `every catalogue that ships parses`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            assertEquals(sport.id, catalogue.sport.id, "${sport.id}.json says it is a different sport")
            assertTrue(catalogue.tricks.isNotEmpty(), "${sport.id}.json has no tricks")
            assertTrue(catalogue.contexts.isNotEmpty(), "${sport.id}.json has no contexts")
            assertTrue(catalogue.modifiers.isNotEmpty(), "${sport.id}.json has no modifiers")
        }
    }

    /**
     * The dogfood report: "there are only twelve tricks -- loads of tricks
     * aren't listed; it needs to be a comprehensive list." That was really
     * two bugs -- the tag step showing a `take(12)` slice, and the catalogues
     * themselves being thin (67/51/51 tricks) -- and this guards the second
     * one now that both are fixed: a future edit cannot quietly shrink a
     * catalogue back down without a test noticing.
     */
    @Test
    fun `every sport's catalogue is comprehensive, not a starter list`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            assertTrue(
                catalogue.tricks.size >= MINIMUM_COMPREHENSIVE_TRICK_COUNT,
                "${sport.id}.json has only ${catalogue.tricks.size} tricks, fewer than " +
                    "the $MINIMUM_COMPREHENSIVE_TRICK_COUNT a comprehensive catalogue needs",
            )
        }
    }

    @Test
    fun `ids are unique within a sport`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val ids = catalogue.tricks.map { it.id } +
                catalogue.contexts.map { it.id } +
                catalogue.modifiers.map { it.id }
            val duplicates = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
            assertTrue(duplicates.isEmpty(), "${sport.id}.json reuses ${duplicates.joinToString()}")
        }
    }

    @Test
    fun `every reference a trick makes resolves inside its own sport`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val trickIds = catalogue.tricks.map { it.id }.toSet()
            val contextIds = catalogue.contexts.map { it.id }.toSet()
            catalogue.tricks.forEach { trick ->
                trick.prerequisites.forEach {
                    assertTrue(it in trickIds, "${sport.id}: ${trick.id} needs a trick that is not there: $it")
                }
                trick.related.forEach {
                    assertTrue(it in trickIds, "${sport.id}: ${trick.id} points at a trick that is not there: $it")
                }
                trick.contexts.forEach {
                    assertTrue(it in contextIds, "${sport.id}: ${trick.id} names a context that is not there: $it")
                }
            }
        }
    }

    @Test
    fun `every progression edge names tricks that exist`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val trickIds = catalogue.tricks.map { it.id }.toSet()
            catalogue.progressions.forEach { edge ->
                assertTrue(edge.from in trickIds, "${sport.id}: progression from an unknown trick ${edge.from}")
                assertTrue(edge.to in trickIds, "${sport.id}: progression to an unknown trick ${edge.to}")
                assertTrue(edge.hint.isNotBlank(), "${sport.id}: ${edge.from} -> ${edge.to} has no hint")
            }
        }
    }

    /**
     * Nothing in a catalogue sends a rider backwards.
     *
     * bmx.json told a rider that a flatspin (6) needed a backflip (8) first,
     * and `Recommendations.progressionSuggestions` -- which reads
     * `progressions` and nothing else -- offered anybody who had landed a
     * backflip (8) the easier decade (7) as their next step, and anybody who
     * had a wallride (6) the easier tire tap (5). Skate and scooter were
     * already clean; this is what keeps all three that way.
     */
    @Test
    fun `no prerequisite or next step is easier than the trick it leads to`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val difficulty = catalogue.tricks.associate { it.id to it.difficulty }
            catalogue.tricks.forEach { trick ->
                trick.prerequisites.forEach { id ->
                    val needed = difficulty[id] ?: return@forEach
                    assertTrue(
                        needed <= trick.difficulty,
                        "${sport.id}: ${trick.id} (${trick.difficulty}) needs the harder $id ($needed) first",
                    )
                }
            }
            catalogue.progressions.forEach { edge ->
                val from = difficulty[edge.from] ?: return@forEach
                val to = difficulty[edge.to] ?: return@forEach
                assertTrue(
                    from <= to,
                    "${sport.id}: ${edge.from} ($from) leads on to the easier ${edge.to} ($to)",
                )
            }
        }
    }

    @Test
    fun `the progression graph has no self-edge, no repeat and no loop`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val seen = mutableSetOf<Pair<String, String>>()
            catalogue.progressions.forEach { edge ->
                assertTrue(edge.from != edge.to, "${sport.id}: ${edge.from} leads to itself")
                assertTrue(seen.add(edge.from to edge.to), "${sport.id}: ${edge.from} -> ${edge.to} is listed twice")
            }
            // A loop is a "what's next" that eventually offers a rider a trick
            // it already sent them round to, and has no first step into it.
            val next = catalogue.progressions.groupBy({ it.from }, { it.to })
            val onThePath = mutableSetOf<String>()
            val done = mutableSetOf<String>()
            fun walk(node: String) {
                onThePath += node
                next[node].orEmpty().forEach { to ->
                    assertTrue(to !in onThePath, "${sport.id}: progressions loop back through $to")
                    if (to !in done) walk(to)
                }
                onThePath -= node
                done += node
            }
            next.keys.forEach { if (it !in done) walk(it) }
        }
    }

    @Test
    fun `no alias collides with another entry in the same sport`() {
        // An alias is what the search box matches on, so two entries sharing
        // one makes a search that cannot be disambiguated -- and an alias
        // equal to some other entry's id is worse, because the id wins and the
        // alias silently never fires.
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            val ids = (catalogue.tricks.map { it.id } + catalogue.contexts.map { it.id }).toSet()
            val owners = mutableMapOf<String, String>()
            val aliased = catalogue.tricks.map { it.id to it.aliases } +
                catalogue.contexts.map { it.id to it.aliases }
            aliased.forEach { (owner, aliases) ->
                aliases.map { it.lowercase().trim() }.filter { it.isNotEmpty() }.forEach { alias ->
                    assertTrue(
                        alias !in ids,
                        "${sport.id}: $owner's alias \"$alias\" is already another entry's id",
                    )
                    val previous = owners.put(alias, owner)
                    assertTrue(
                        previous == null,
                        "${sport.id}: \"$alias\" is an alias of both $previous and $owner",
                    )
                }
            }
        }
    }

    /** §36a: every context carries the step the difficulty matrix reads, flat is the floor. */
    @Test
    fun `every shipped context has a step, and flat is zero`() {
        Sport.entries.forEach { sport ->
            val catalogue = catalogue(sport) ?: return@forEach
            catalogue.contexts.forEach { context ->
                val step = context.step
                assertTrue(step != null && step in 0..6, "${sport.id}: context ${context.id} has step $step")
            }
            assertEquals(0, catalogue.context("flat")?.step, "${sport.id}: flat should be step 0")
        }
    }

    private companion object {
        const val MINIMUM_COMPREHENSIVE_TRICK_COUNT = 140
    }
}
