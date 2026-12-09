package dev.forgesworn.skative.ui.trick

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.Modifier
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.ui.home.BagShelves
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.ShelfCursor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The trick page's rows and the player's Trick shelves are one function's
 * output (navigation overhaul §2, §3): a row per variant in "Your variants"
 * order, then the clip history -- the same titles, ids and clips either way.
 */
class TrickShelvesTest {

    private val day = 24 * 60 * 60 * 1000L
    private val base = 1_757_000_000_000L
    private val settings = ProgressionSettings()
    private val bagTitles = BagShelves.Titles("l", "b", "l", "w", "f", "s")

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport("skate", "Skateboarding", 1, ""),
        contexts = listOf(
            Context("flat", "Flat", category = ContextCategory.FLAT),
            Context("ledge", "Ledge", category = ContextCategory.STREET),
            Context("stairs", "Stairs", category = ContextCategory.STREET),
        ),
        modifiers = listOf(Modifier("switch", "Switch", ModifierGroup.STANCE, 1, "")),
        tricks = listOf(
            Trick("kickflip", "Kickflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat", "ledge", "stairs")),
            Trick("ollie", "Ollie", family = "ollie", difficulty = 1, description = "", contexts = listOf("flat")),
        ),
        progressions = emptyList(),
    )
    private val labels = TrickShelves.labels(catalogue)

    private fun detail(
        id: String,
        context: String = "flat",
        modifiers: List<String> = emptyList(),
        trick: String = "kickflip",
        sport: Sport = Sport.SKATE,
        outcome: Outcome = Outcome.LANDED,
        at: Long,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = sport,
            trickId = trick,
            contextId = context,
            modifierIds = modifiers,
            label = id,
            clipId = "clip-$id",
            sessionId = "s-$at",
            performedAt = at,
            claimedAt = at,
            outcome = outcome,
        ),
        clip = null,
        source = null,
        session = null,
    )

    private val claims = listOf(
        // Flat: three landed days apart -- in the bag.
        detail("f1", at = base),
        detail("f2", at = base + day),
        detail("f3", at = base + 2 * day),
        // Switch on flat: one landed, then a bail -- landed.
        detail("sw1", modifiers = listOf("switch"), at = base + 3 * day),
        detail("sw2", modifiers = listOf("switch"), outcome = Outcome.BAIL, at = base + 4 * day),
        // Ledge: two fails -- working on it. Stairs: one sketchy, filmed at the same instant as a ledge fail.
        detail("l1", context = "ledge", outcome = Outcome.FAIL, at = base + 5 * day),
        detail("st1", context = "stairs", outcome = Outcome.SKETCHY, at = base + 5 * day),
        detail("l2", context = "ledge", outcome = Outcome.FAIL, at = base + 6 * day),
        // Elsewhere: another trick, and the same trick id in another sport.
        detail("ol", trick = "ollie", at = base + 7 * day),
        detail("scooter", sport = Sport.SCOOTER, at = base + 8 * day),
    )

    private fun trickOnly(all: List<ClaimDetail>) = TrickShelves.claimsOf(all, Sport.SKATE, "kickflip")

    /** The rows exactly as the page draws them: the shelves the view model puts in its state, from the sport's claims. */
    private fun screen(sportClaims: List<ClaimDetail>) =
        TrickShelves.shelves(trickOnly(sportClaims), settings, labels, "Clip history")
            .map { Triple(it.id, it.title, it.items) }

    /** The rows exactly as the player pages them: from every claim, in any order. */
    private fun player(all: List<ClaimDetail>) = DeckResolver.shelves(
        PlayerDeck.trick(Sport.SKATE, "kickflip", TrickShelves.HISTORY, "f1"),
        all,
        DeckResolver.BagInputs(settings, bagTitles, DeckResolver.TrickInputs("Clip history", labels)),
        title = "",
    ).map { Triple(it.id, it.title, it.items) }

    @Test
    fun `the trick page's rows are the player's shelves`() {
        val skateOnly = claims.filter { it.claim.sport == Sport.SKATE }
        // The page reads the sport's claims in one database order and the player reads all of them in another.
        repeat(5) { seed ->
            assertEquals(screen(skateOnly.shuffled(Random(seed))), player(claims.shuffled(Random(100 + seed))))
        }
    }

    @Test
    fun `a row per variant, furthest along first, then the history`() {
        val flat = "variant:" + claims.first { it.claim.id == "f1" }.claim.variantKey.storageKey()
        val rows = player(claims)
        assertEquals(
            listOf("Flat", "Switch · Flat", "Ledge", "Stairs", "Clip history"),
            rows.map { it.second },
        )
        assertEquals(flat, rows.first().first)
        // A variant's clips, newest first; the history, oldest first.
        assertEquals(listOf("f3", "f2", "f1"), rows[0].third)
        assertEquals(listOf("sw2", "sw1"), rows[1].third)
        assertEquals(listOf("f1", "f2", "f3", "sw1", "sw2", "l1", "st1", "l2"), rows.last().third)
    }

    @Test
    fun `variants that tie on state fall to the newest clip, then to the key, whatever order they came in`() {
        // Ledge and stairs are both "working on it": the ledge fail at base+6 days is the newer.
        val labelsInOrder = player(claims.shuffled(Random(1))).map { it.second }
        assertEquals(listOf("Ledge", "Stairs"), labelsInOrder.filter { it == "Ledge" || it == "Stairs" })
        val variants = TrickShelves.variants(trickOnly(claims), settings)
        assertEquals(ProgressionState.IN_THE_BAG, variants.first().state)
    }

    @Test
    fun `another trick or another sport is not on the page`() {
        val ids = player(claims).flatMap { it.third }.toSet()
        assertEquals(false, "ol" in ids)
        assertEquals(false, "scooter" in ids)
    }

    @Test
    fun `a tap on a history clip opens the history row, not its variant`() {
        val deck = PlayerDeck.trick(Sport.SKATE, "kickflip", TrickShelves.HISTORY, "l1")
        val shelves = DeckResolver.shelves(deck, claims, DeckResolver.BagInputs(settings, bagTitles, DeckResolver.TrickInputs("Clip history", labels)), "")
        val (row, index) = ShelfCursor.startPosition(shelves, deck.shelf, deck.startId)
        assertEquals(TrickShelves.HISTORY, shelves[row].id)
        assertEquals(5, index)
    }

    @Test
    fun `a trick with no clips has no rows`() {
        assertEquals(emptyList(), player(claims.filter { it.claim.trickId != "kickflip" }))
        assertNull(TrickShelves.parseKey("hoverboard:kickflip"))
        assertEquals(Sport.SKATE to "kickflip", TrickShelves.parseKey(TrickShelves.key(Sport.SKATE, "kickflip")))
    }
}
