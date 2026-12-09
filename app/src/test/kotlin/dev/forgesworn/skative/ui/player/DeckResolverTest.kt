package dev.forgesworn.skative.ui.player

import android.content.pm.ActivityInfo
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.db.storageKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The decks the player pages through (decisions-v0.2 §20b).
 *
 * Pure over a list of claims, which is the whole reason [DeckResolver] is a
 * separate object: what "the same trick elsewhere" means, and which way round
 * a session plays, are decisions worth being able to read and check without a
 * database or a screen.
 */
class DeckResolverTest {

    private val day = 24 * 60 * 60 * 1000L
    private val base = 1_757_000_000_000L

    private fun detail(
        id: String,
        trickId: String = "kickflip",
        contextId: String = "flat",
        sport: Sport = Sport.SKATE,
        sessionId: String = "session-1",
        spotId: String? = null,
        performedAt: Long = base,
        outcome: Outcome = Outcome.LANDED,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = sport,
            trickId = trickId,
            contextId = contextId,
            label = "$trickId on $contextId",
            clipId = "clip-$id",
            sessionId = sessionId,
            performedAt = performedAt,
            claimedAt = performedAt,
            spotId = spotId,
            outcome = outcome,
        ),
        clip = null,
        source = null,
        session = Session(id = sessionId, date = SessionGrouper.localDate(performedAt), createdAt = performedAt),
    )

    private val variantKey = detail("x").claim.variantKey.storageKey()

    @Test
    fun `a variant deck is that variant's clips, newest first`() {
        val claims = listOf(
            detail("a", performedAt = base),
            detail("b", performedAt = base + day),
            detail("c", trickId = "heelflip", performedAt = base + 2 * day),
        )
        val deck = DeckResolver.resolve(PlayerDeck.variant(variantKey, "a"), claims)
        assertEquals(listOf("b", "a"), deck.map { it.claim.id })
        assertEquals(1, DeckResolver.startIndex(deck, "a"))
    }

    @Test
    fun `a session plays forwards, because that is the order it happened in`() {
        val claims = listOf(
            detail("late", performedAt = base + 2 * day, sessionId = "s"),
            detail("early", performedAt = base, sessionId = "s"),
            detail("elsewhere", sessionId = "other"),
        )
        val deck = DeckResolver.resolve(PlayerDeck.session("s", "late"), claims)
        assertEquals(listOf("early", "late"), deck.map { it.claim.id })
        assertEquals(1, DeckResolver.startIndex(deck, "late"))
    }

    @Test
    fun `a spot deck is only the clips assigned to that spot`() {
        val claims = listOf(
            detail("here", spotId = "osm:way:1", performedAt = base),
            detail("also-here", spotId = "osm:way:1", performedAt = base + day),
            detail("nowhere", spotId = null),
            detail("elsewhere", spotId = "osm:way:2"),
        )
        val deck = DeckResolver.resolve(PlayerDeck.spot("osm:way:1", "here"), claims)
        assertEquals(listOf("also-here", "here"), deck.map { it.claim.id })
    }

    @Test
    fun `the no-spot deck is this sport's clips that never named one`() {
        // §20c's chip: what the map cannot place, in one pile.
        val claims = listOf(
            detail("nowhere", spotId = null, performedAt = base),
            detail("also-nowhere", spotId = null, performedAt = base + day),
            detail("somewhere", spotId = "osm:way:1"),
            detail("other-sport", sport = Sport.SCOOTER, spotId = null),
        )
        val deck = DeckResolver.resolve(PlayerDeck.noSpot(Sport.SKATE.id, "nowhere"), claims)
        assertEquals(listOf("also-nowhere", "nowhere"), deck.map { it.claim.id })
        assertEquals(1, DeckResolver.startIndex(deck, "nowhere"))
    }

    @Test
    fun `a day deck is every sport's clips from that day`() {
        val date = SessionGrouper.localDate(base)
        val claims = listOf(
            detail("skate", performedAt = base),
            detail("scooter", sport = Sport.SCOOTER, performedAt = base + 60_000),
            detail("yesterday", performedAt = base - day),
        )
        val deck = DeckResolver.resolve(PlayerDeck.day(date, "skate"), claims)
        assertEquals(setOf("skate", "scooter"), deck.map { it.claim.id }.toSet())
    }

    @Test
    fun `the Fails and Bails deck keeps both not-landed outcomes and nothing else`() {
        // §20a: one section, one deck, two outcomes. §30 added a third
        // not-landed outcome with a section (and deck) of its own, so a
        // sketchy clip must not turn up here just for not being landed.
        val claims = listOf(
            detail("bail", outcome = Outcome.BAIL, performedAt = base),
            detail("fail", outcome = Outcome.FAIL, performedAt = base + day),
            detail("landed", outcome = Outcome.LANDED, performedAt = base + 2 * day),
            detail("sketchy", outcome = Outcome.SKETCHY, performedAt = base + 3 * day),
            detail("other-sport", sport = Sport.BMX, outcome = Outcome.FAIL),
        )
        val deck = DeckResolver.resolve(PlayerDeck.bails(Sport.SKATE.id, "bail"), claims)
        assertEquals(listOf("fail", "bail"), deck.map { it.claim.id })
    }

    @Test
    fun `the Sketchy deck is a sport's sketchy clips and nothing else`() {
        // §30: its own deck, beside Bails rather than inside it.
        val claims = listOf(
            detail("sketchy-1", outcome = Outcome.SKETCHY, performedAt = base),
            detail("sketchy-2", outcome = Outcome.SKETCHY, performedAt = base + day),
            detail("bail", outcome = Outcome.BAIL, performedAt = base + 2 * day),
            detail("other-sport", sport = Sport.BMX, outcome = Outcome.SKETCHY),
        )
        val deck = DeckResolver.resolve(PlayerDeck.sketchy(Sport.SKATE.id, "sketchy-1"), claims)
        assertEquals(listOf("sketchy-2", "sketchy-1"), deck.map { it.claim.id })
    }

    @Test
    fun `a deck of one is a deck of one`() {
        val claims = listOf(detail("a"), detail("b"))
        val deck = DeckResolver.resolve(PlayerDeck.clip("b"), claims)
        assertEquals(listOf("b"), deck.map { it.claim.id })
        assertEquals(0, DeckResolver.startIndex(deck, "b"))
    }

    @Test
    fun `a start id that is no longer in the deck opens at the top`() {
        // The clip was deleted from the sheet, or re-tagged out of the
        // section, while the screen was away. The pile is still the pile.
        val deck = DeckResolver.resolve(
            PlayerDeck.recent(Sport.SKATE.id, "gone"),
            listOf(detail("a", performedAt = base), detail("b", performedAt = base + day)),
        )
        assertEquals(0, DeckResolver.startIndex(deck, "gone"))
        assertEquals("b", deck.first().claim.id)
    }

    @Test
    fun `the same trick elsewhere spans every spot and session, newest first`() {
        val claims = listOf(
            detail("home", sessionId = "s1", spotId = "osm:way:1", performedAt = base),
            detail("away", sessionId = "s2", spotId = "osm:way:2", performedAt = base + day),
            detail("other-trick", trickId = "heelflip", performedAt = base + 2 * day),
            detail("other-context", contextId = "ledge", performedAt = base + 3 * day),
        )
        val current = claims.first { it.claim.id == "home" }
        val same = DeckResolver.sameTrickElsewhere(current, claims)
        assertEquals(listOf("away", "home"), same.map { it.claim.id })
        // A variant is trick *and* context: a kickflip on a ledge is not the
        // same trick as a kickflip on flat, and the chip must not say it is.
        assertTrue(same.none { it.claim.id == "other-context" })
    }
}

/**
 * The rows a descriptor resolves to (navigation overhaul §2): every origin that
 * is not rows yet is one row holding exactly the deck it always held, so
 * nothing regresses and an old back stack still opens.
 */
class DeckShelvesTest {

    private val base = 1_757_000_000_000L
    private val day = 24 * 60 * 60 * 1000L
    private val bag = DeckResolver.BagInputs(
        dev.forgesworn.skative.core.ProgressionSettings(),
        dev.forgesworn.skative.ui.home.BagShelves.Titles("Latest", "In the bag", "Landed", "Working on", "Fails & Bails", "Sketchy"),
    )

    private fun detail(
        id: String,
        sport: Sport = Sport.SKATE,
        spotId: String? = null,
        sessionId: String = "s",
        performedAt: Long = base,
        outcome: Outcome = Outcome.LANDED,
    ) = ClaimDetail(
        claim = Claim(
            id = id,
            sport = sport,
            trickId = "kickflip",
            contextId = "flat",
            label = "kickflip",
            clipId = "clip-$id",
            sessionId = sessionId,
            performedAt = performedAt,
            claimedAt = performedAt,
            spotId = spotId,
            outcome = outcome,
        ),
        clip = null,
        source = null,
        session = Session(id = sessionId, date = SessionGrouper.localDate(performedAt), createdAt = performedAt),
    )

    private val claims = listOf(
        detail("a", spotId = "osm:way:1", performedAt = base, outcome = Outcome.BAIL),
        detail("b", spotId = "osm:way:1", performedAt = base + day),
        detail("c", spotId = null, performedAt = base + 2 * day, outcome = Outcome.SKETCHY),
        detail("d", sport = Sport.SCOOTER, spotId = "osm:way:1", performedAt = base + 3 * day),
    )

    @Test
    fun `every origin that is not rows yet is one row of exactly today's deck`() {
        val variantKey = claims.first().claim.variantKey.storageKey()
        val decks = listOf(
            PlayerDeck.variant(variantKey, "a"),
            PlayerDeck.session("s", "a"),
            PlayerDeck.noSpot(Sport.SKATE.id, "c"),
            PlayerDeck.day(SessionGrouper.localDate(base), "a"),
            PlayerDeck.bails(Sport.SKATE.id, "a"),
            PlayerDeck.sketchy(Sport.SKATE.id, "c"),
            PlayerDeck.recent(Sport.SKATE.id, "a"),
            PlayerDeck.clip("b"),
            PlayerDeck.clip("b", ClipOrigin.TRAIN),
        )
        decks.forEach { deck ->
            val today = DeckResolver.resolve(deck, claims).map { it.claim.id }
            assertEquals(
                listOf(Shelf(deck.shelf ?: deck.kind.routeValue, "Title", today)),
                DeckResolver.shelves(deck, claims, bag, "Title"),
                "$deck",
            )
        }
    }

    @Test
    fun `a deck with nothing left in it has no rows`() {
        assertEquals(emptyList(), DeckResolver.shelves(PlayerDeck.clip("gone"), claims, bag, "Title"))
    }

    @Test
    fun `the spot page's deck is every sport's clips at the spot, as before`() {
        val deck = PlayerDeck.spot("osm:way:1", "a")
        assertEquals(listOf("d", "b", "a"), DeckResolver.resolve(deck, claims).map { it.claim.id })
        assertTrue(!deck.fromBagMap)
        // It is a row now (navigation overhaul §3): "Your clips here", the same clips in the same order.
        assertEquals(
            listOf(Shelf("your-clips", "Title", listOf("d", "b", "a"))),
            DeckResolver.shelves(deck, claims, bag, "Title"),
        )
    }

    @Test
    fun `the Bag map's row is the sheet's clips, one sport's, and fails and bails under the chip`() {
        val sheet = PlayerDeck.mapSpot("osm:way:1", Sport.SKATE.id, "b")
        assertTrue(sheet.fromBagMap)
        assertEquals(listOf("b", "a"), DeckResolver.resolve(sheet, claims).map { it.claim.id })

        val bailsOnly = PlayerDeck.mapSpot("osm:way:1", Sport.SKATE.id, "a", failsAndBailsOnly = true)
        assertEquals(listOf("a"), DeckResolver.resolve(bailsOnly, claims).map { it.claim.id })
    }

    @Test
    fun `the Bag deck is the Bag's rows for its sport and nothing of another`() {
        val shelves = DeckResolver.shelves(PlayerDeck.bag(Sport.SKATE.id, "sketchy", "c"), claims, bag, "")
        // a, b and c are one variant: landed once (b), so its face is b.
        assertEquals(listOf("latest", "landed", "bails", "sketchy"), shelves.map { it.id })
        assertTrue(shelves.none { "d" in it.items })
        assertEquals(listOf("c"), shelves.first { it.id == "sketchy" }.items)
    }

    @Test
    fun `a Bag player opens on the row and clip that were tapped`() {
        val shelves = DeckResolver.shelves(PlayerDeck.bag(Sport.SKATE.id, "sketchy", "c"), claims, bag, "")
        val (row, index) = ShelfCursor.startPosition(shelves, "sketchy", "c")
        assertEquals("sketchy", shelves[row].id)
        assertEquals("c", shelves[row].items[index])
        // An old Bag route with no row named opens on the first row holding the clip.
        val (oldRow, _) = ShelfCursor.startPosition(shelves, null, "c")
        assertEquals("latest", shelves[oldRow].id)
    }
}

/** The three-player pool and the orientation the player asks for (§20b). */
class PlayerPoolTest {

    @Test
    fun `the current page and its neighbours hold players and nothing else does`() {
        assertEquals(listOf(4, 3, 5), PlayerPool.pagesToPrepare(current = 4, pageCount = 10))
        assertTrue(PlayerPool.holdsPlayer(page = 5, current = 4, pageCount = 10))
        assertTrue(!PlayerPool.holdsPlayer(page = 6, current = 4, pageCount = 10))
    }

    @Test
    fun `the ends of the deck are not asked for pages that do not exist`() {
        assertEquals(listOf(0, 1), PlayerPool.pagesToPrepare(current = 0, pageCount = 3))
        assertEquals(listOf(2, 1), PlayerPool.pagesToPrepare(current = 2, pageCount = 3))
        assertEquals(listOf(0), PlayerPool.pagesToPrepare(current = 0, pageCount = 1))
    }

    // The sideways flick's threshold tests moved to ShelfSwipeTest, with the
    // gesture: a flick is still one move however many pointer events it took.

    @Test
    fun `leaving the player puts back what the app had`() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            PlayerOrientation.restoreTo(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
        )
    }

    @Test
    fun `a player opened from inside a player does not leave the app following the sensor`() {
        // The second player reads the request the first one made. Restoring
        // that verbatim would leave every other screen sensor-following.
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
            PlayerOrientation.restoreTo(PlayerOrientation.WHILE_PLAYING),
        )
    }

    @Test
    fun `an origin whose rows name themselves does not build its pile again for the labels`() {
        // B2 review P3-6: the player built the Timeline's, the Trick page's and Search's rows twice.
        listOf(DeckKind.BAG, DeckKind.TIMELINE, DeckKind.TRICK, DeckKind.SEARCH).forEach { kind ->
            kotlin.test.assertFalse(DeckResolver.labelsReadPile(kind), kind.name)
        }
        // These name their one row from its first clip.
        listOf(DeckKind.VARIANT, DeckKind.SESSION, DeckKind.SPOT, DeckKind.CLIP).forEach { kind ->
            assertTrue(DeckResolver.labelsReadPile(kind), kind.name)
        }
    }
}
