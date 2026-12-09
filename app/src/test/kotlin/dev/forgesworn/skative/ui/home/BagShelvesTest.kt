package dev.forgesworn.skative.ui.home

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.ui.player.DeckResolver
import dev.forgesworn.skative.ui.player.PlayerDeck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Bag's rows and the player's Bag shelves are one function's output
 * (navigation overhaul §2): what the rider sees on the Bag is what they swipe
 * in the player -- the same rows, the same titles, the same clips in the same
 * order.
 */
class BagShelvesTest {

    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour
    private val base = 1_757_000_000_000L

    private val titles = BagShelves.Titles(
        latest = "Your latest clips",
        inTheBag = "In the bag",
        landed = "Landed",
        working = "Working on",
        bails = "Fails & Bails",
        sketchy = "Sketchy",
    )
    private val settings = ProgressionSettings()

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport("skate", "Skateboarding", 1, ""),
        contexts = listOf(
            Context("flat", "Flat", category = ContextCategory.FLAT),
            Context("ledge", "Ledge", category = ContextCategory.STREET),
        ),
        modifiers = emptyList(),
        tricks = listOf(
            Trick("kickflip", "Kickflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat", "ledge")),
            Trick("heelflip", "Heelflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat")),
            Trick("ollie", "Ollie", family = "ollie", difficulty = 1, description = "", contexts = listOf("flat", "ledge")),
        ),
        progressions = emptyList(),
    )

    private fun detail(
        id: String,
        trick: String,
        context: String = "flat",
        outcome: Outcome = Outcome.LANDED,
        at: Long,
        sport: Sport = Sport.SKATE,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = sport,
            trickId = trick,
            contextId = context,
            label = "$trick on $context",
            clipId = "clip-$id",
            sessionId = "session-$at",
            performedAt = at,
            claimedAt = at,
            outcome = outcome,
        ),
        clip = null,
        source = null,
        session = null,
    )

    /** A bag with every row in it, and a clip of another sport the player must leave out. */
    private val claims = listOf(
        // Kickflip on flat: three landed days apart -- in the bag.
        detail("kf1", "kickflip", at = base),
        detail("kf2", "kickflip", at = base + day),
        detail("kf3", "kickflip", at = base + 2 * day),
        // Heelflip: landed once, then a bail -- landed, with the bail in its own row.
        detail("hf1", "heelflip", at = base + 3 * day),
        detail("hf-bail", "heelflip", outcome = Outcome.BAIL, at = base + 4 * day),
        // Ollie on a ledge: only a sketchy -- working on it.
        detail("ol-sketchy", "ollie", context = "ledge", outcome = Outcome.SKETCHY, at = base + 5 * day),
        // Kickflip on a ledge: two fails -- working on it.
        detail("kl-fail1", "kickflip", context = "ledge", outcome = Outcome.FAIL, at = base + 6 * day),
        detail("kl-fail2", "kickflip", context = "ledge", outcome = Outcome.FAIL, at = base + 7 * day),
        detail("scooter", "kickflip", sport = Sport.SCOOTER, at = base + 8 * day),
    )

    private fun skate(all: List<ClaimDetail>) = all.filter { it.claim.sport == Sport.SKATE }

    /** The rows exactly as the Bag draws them: what BagViewModel builds from one sport's claims. */
    private fun screenRows(all: List<ClaimDetail>): List<Triple<String, String, List<String>>> {
        val ofSport = skate(all)
        return BagCards.rows(BagShelves.shelves(ofSport, settings, titles), ofSport, settings, catalogue) { "/stickers/$it.jpg" }
            .map { Triple(it.id, it.title, it.cards.map { card -> card.claimId }) }
    }

    /** The rows exactly as the player pages them: what PlayerViewModel resolves from every claim. */
    private fun playerShelves(all: List<ClaimDetail>): List<Triple<String, String, List<String>>> =
        DeckResolver.shelves(
            PlayerDeck.bag(Sport.SKATE.id, BagShelves.SKETCHY, "ol-sketchy"),
            all,
            DeckResolver.BagInputs(settings, titles),
            title = "",
        ).map { Triple(it.id, it.title, it.items) }

    @Test
    fun `the Bag's rows are the player's shelves`() {
        assertEquals(screenRows(claims), playerShelves(claims))
    }

    @Test
    fun `the rows are in screen order, one face per variant and one card per bail`() {
        val rows = playerShelves(claims)
        assertEquals(
            listOf(
                Triple("latest", "Your latest clips", listOf("kl-fail2", "kl-fail1", "ol-sketchy", "hf-bail", "hf1", "kf3", "kf2", "kf1")),
                Triple("in-the-bag", "In the bag", listOf("kf3")),
                Triple("landed", "Landed", listOf("hf1")),
                Triple("working", "Working on", listOf("kl-fail2", "ol-sketchy")),
                Triple("bails", "Fails & Bails", listOf("kl-fail2", "kl-fail1", "hf-bail")),
                Triple("sketchy", "Sketchy", listOf("ol-sketchy")),
            ),
            rows,
        )
    }

    @Test
    fun `the sparse case puts Latest last on the Bag and in the player alike`() {
        // One clip per variant: the latest clips are exactly the collection.
        val sparse = listOf(
            detail("a", "kickflip", at = base),
            detail("b", "heelflip", at = base + day),
            detail("c", "ollie", context = "ledge", outcome = Outcome.BAIL, at = base + 2 * day),
        )
        assertEquals(screenRows(sparse), playerShelves(sparse))
        assertEquals(
            listOf("landed", "working", "bails", "latest"),
            playerShelves(sparse).map { it.first },
        )
        assertTrue(BagShelves.isSparse(playerShelves(sparse).map { it.first }))
        assertTrue(!BagShelves.isSparse(playerShelves(claims).map { it.first }))
    }

    @Test
    fun `Latest holds the newest twelve and the rest are a See all away`() {
        val many = (1..15).map { detail("k$it", "kickflip", at = base + it * day) }
        val latest = playerShelves(many).first { it.first == BagShelves.LATEST }
        assertEquals((15 downTo 4).map { "k$it" }, latest.third)
        assertEquals(screenRows(many), playerShelves(many))
    }

    @Test
    fun `a face card stands for its variant, a bail card for itself`() {
        val ofSport = skate(claims)
        val rows = BagCards.rows(BagShelves.shelves(ofSport, settings, titles), ofSport, settings, catalogue) { "/s/$it" }
        val inTheBag = rows.first { it.id == BagShelves.IN_THE_BAG }.cards.single()
        assertEquals(ProgressionState.IN_THE_BAG, inTheBag.state)
        assertEquals(3, inTheBag.clipCount)
        assertEquals("Kickflip", inTheBag.trickName)
        val bail = rows.first { it.id == BagShelves.BAILS }.cards.first { it.claimId == "hf-bail" }
        assertEquals(1, bail.clipCount)
        assertEquals(Outcome.BAIL, bail.outcome)
        // A latest clip that is not its variant's face is itself, in its variant's state.
        val olderTake = rows.first { it.id == BagShelves.LATEST }.cards.first { it.claimId == "kf2" }
        assertEquals(1, olderTake.clipCount)
        assertEquals(ProgressionState.IN_THE_BAG, olderTake.state)
    }

    @Test
    fun `an empty sport has no rows`() {
        assertEquals(emptyList(), playerShelves(claims.filter { it.claim.sport == Sport.SCOOTER }))
    }
}
