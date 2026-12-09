package dev.forgesworn.skative.ui.nav

import android.net.Uri
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dev.forgesworn.skative.ui.player.ClipOrigin
import dev.forgesworn.skative.ui.player.DeckKind
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.route
import dev.forgesworn.skative.ui.feed.FeedChip

/**
 * Routes, and the round trip through them.
 *
 * Robolectric because both halves are the platform's: routes are written with
 * [Uri.encode] and Navigation reads its arguments back with [Uri.decode], and
 * the bug this guards was exactly the two not being each other's inverse.
 */
@RunWith(RobolectricTestRunner::class)
// A plain Application, for [dev.forgesworn.skative.data.db.RoomTest]'s reason:
// `SkativeApplication.onCreate` builds the whole container, which mints an
// identity in the Android keystore, and a JVM sandbox has no keystore.
@Config(sdk = [34], application = android.app.Application::class)
class SkativeDestinationsTest {

    /** What Navigation does to a path segment on the way back out. */
    private fun argumentOf(route: String): String = Uri.decode(route.substringAfterLast('/'))

    @Test
    fun `a trick name with a space survives the route it is carried on`() {
        val payload = """{"trick":"Backside Boardslide"}"""
        val route = SkativeDestinations.witnessClaim(payload)

        assertFalse('+' in route, "a form-encoded space would arrive as a literal plus: $route")
        assertEquals(payload, argumentOf(route))
    }

    @Test
    fun `a spot name with a space, an ampersand and an accent round-trips`() {
        val id = "user:Bowl & Ramp Café"
        assertEquals(id, argumentOf(SkativeDestinations.spot(id)))
    }

    @Test
    fun `an event address keeps its colons through the trip`() {
        val address = "31922:aabbcc:saturday jam"
        assertEquals(address, argumentOf(SkativeDestinations.event(address)))
    }

    @Test
    fun `the edit route carries the event address, and is not open to a logged-out rider`() {
        val address = "31923:aabbcc:saturday jam"
        assertEquals(address, argumentOf(SkativeDestinations.eventEdit(address)))
        assertEquals("event_edit/{eventAddress}", SkativeDestinations.EVENT_EDIT)
        assertEquals(false, dev.forgesworn.skative.ui.loggedOutRouteAllowed(SkativeDestinations.EVENT_EDIT))
    }

    @Test
    fun `a seeded spot id is still a single path segment`() {
        assertEquals("spot/osm%3Away%3A123456", SkativeDestinations.spot("osm:way:123456"))
    }

    // ---- the player (navigation overhaul §2) --------------------------------

    private fun query(route: String, name: String): String? = Uri.parse("skative://app/$route").getQueryParameter(name)

    @Test
    fun `a player route built before rows is the same string it always was`() {
        // Back-compat: a back stack saved by 0.4.3 holds routes like this, and
        // every deck kind it could name still resolves.
        assertEquals("player/recent/skate?start=claim-1", PlayerDeck.recent("skate", "claim-1").route())
        assertEquals("player/clip/claim-1?start=claim-1", PlayerDeck.clip("claim-1").route())
        assertEquals(null, query(PlayerDeck.variant("kickflip|flat|", "c").route(), SkativeDestinations.SHELF_ARG))
        DeckKind.entries.forEach { kind -> assertEquals(kind, DeckKind.fromRoute(kind.routeValue)) }
    }

    @Test
    fun `the player route names the row that was tapped, and the pattern can read it`() {
        val route = PlayerDeck.bag("skate", "fails & bails", "claim 1").route()
        assertFalse('+' in route, route)
        assertEquals("fails & bails", query(route, SkativeDestinations.SHELF_ARG))
        assertEquals("claim 1", query(route, SkativeDestinations.START_ARG))
        assertTrue(SkativeDestinations.PLAYER.endsWith("&${SkativeDestinations.SHELF_ARG}={${SkativeDestinations.SHELF_ARG}}"))
    }

    @Test
    fun `a Bag map row and a single clip's origin round-trip through the route`() {
        val map = PlayerDeck.mapSpot("osm:way:1", "skate", "c", failsAndBailsOnly = true)
        val shelf = query(map.route(), SkativeDestinations.SHELF_ARG)
        val back = PlayerDeck(DeckKind.SPOT, "osm:way:1", "c", shelf)
        assertTrue(back.fromBagMap)
        assertEquals("skate", back.mapSport)
        assertTrue(back.mapFailsAndBailsOnly)

        val train = PlayerDeck.clip("c", ClipOrigin.TRAIN).route()
        assertEquals(ClipOrigin.TRAIN, ClipOrigin.fromId(query(train, SkativeDestinations.SHELF_ARG)))
    }

    @Test
    fun `a Feed tap carries its chip and its day row, and reads back through the route`() {
        val address = "30580:${"a".repeat(64)}:kick flip"
        val route = PlayerDeck.feed(FeedChip.SKETCHY, "day:2026-10-08", address).route()
        assertTrue(route.startsWith("player/feed/SKETCHY?"), route)
        assertEquals("day:2026-10-08", query(route, SkativeDestinations.SHELF_ARG))
        assertEquals(address, query(route, SkativeDestinations.START_ARG))
        assertEquals(DeckKind.FEED, DeckKind.fromRoute("feed"))
        assertTrue(DeckKind.FEED.isRemote)

        // A friend's clip from outside the tab (a game, a notification) is
        // the Feed with no row: the player finds the row that holds it.
        val outside = PlayerDeck.friends(address)
        assertEquals(PlayerDeck(DeckKind.FEED, "ALL", address), outside)
        assertEquals(null, query(outside.route(), SkativeDestinations.SHELF_ARG))

        val everyone = PlayerDeck.everyone("BAILS", "e 1", "day:2026-10-07", 60).route()
        assertTrue(everyone.startsWith("player/everyone/BAILS%3A60?"), everyone)
        assertEquals("day:2026-10-07", query(everyone, SkativeDestinations.SHELF_ARG))
    }

    @Test
    fun `Timeline, Trick and Search taps carry their key and their row through the route`() {
        val timeline = PlayerDeck.timeline("skate,scooter@skate!bails", "session:s 1", "c1").route()
        assertTrue(timeline.startsWith("player/timeline/"), timeline)
        assertEquals("skate,scooter@skate!bails", query(timeline, SkativeDestinations.DECK_KEY_ARG) ?: decodedKey(timeline))
        assertEquals("session:s 1", query(timeline, SkativeDestinations.SHELF_ARG))

        val trick = PlayerDeck.trick(dev.forgesworn.skative.core.Sport.SKATE, "kick flip", "history", "c1").route()
        assertTrue(trick.startsWith("player/trick/skate%3Akick%20flip?") || trick.startsWith("player/trick/skate%3Akick+flip?"), trick)
        assertEquals("history", query(trick, SkativeDestinations.SHELF_ARG))

        val search = PlayerDeck.search("back & forth/ö", "c1").route()
        assertTrue(search.startsWith("player/search/"), search)
        assertTrue('&' !in search.substringBefore('?') && '/' !in search.removePrefix("player/search/").substringBefore('?'), search)
        assertEquals("clips", query(search, SkativeDestinations.SHELF_ARG))

        listOf("timeline" to DeckKind.TIMELINE, "trick" to DeckKind.TRICK, "search" to DeckKind.SEARCH).forEach { (value, kind) ->
            assertEquals(kind, DeckKind.fromRoute(value))
        }
    }

    private fun decodedKey(route: String): String =
        java.net.URLDecoder.decode(route.removePrefix("player/").substringAfter('/').substringBefore('?'), "UTF-8")

    // ---- the bottom bar (navigation overhaul §5) -----------------------------

    @Test
    fun `the bottom bar is Bag, Feed, Timeline, Spots, Friends, and Settings is not a tab`() {
        assertEquals(
            listOf(
                SkativeDestinations.BAG,
                SkativeDestinations.FEED,
                SkativeDestinations.TIMELINE,
                SkativeDestinations.SPOTS,
                SkativeDestinations.FRIENDS,
            ),
            BottomNavItems.map { it.route },
        )
        assertEquals(listOf("Bag", "Feed", "Timeline", "Spots", "Friends"), BottomNavItems.map { it.label })
        assertFalse(BottomNavItems.any { it.route == SkativeDestinations.SETTINGS })
    }

    @Test
    fun `logged out, Feed is gated like Friends, Spots is the landing, and Settings stays open`() {
        assertEquals(
            setOf(SkativeDestinations.BAG, SkativeDestinations.FEED, SkativeDestinations.TIMELINE, SkativeDestinations.FRIENDS),
            GatedTabs,
        )
        assertFalse(SkativeDestinations.SPOTS in GatedTabs)
        assertTrue(dev.forgesworn.skative.ui.loggedOutRouteAllowed(SkativeDestinations.SPOTS))
        // The gear on the logged-out landing must lead somewhere that renders.
        assertTrue(dev.forgesworn.skative.ui.loggedOutRouteAllowed(SkativeDestinations.SETTINGS))
        assertFalse(dev.forgesworn.skative.ui.loggedOutRouteAllowed(SkativeDestinations.FEED))
    }

    @Test
    fun `an optional query argument is encoded too`() {
        val route = SkativeDestinations.addClip("skate", spotId = "user:Bowl & Ramp")
        assertFalse('+' in route, route)
        assertEquals("user:Bowl & Ramp", Uri.decode(route.substringAfter("spotId=")))
    }

    // `trick`, `friend` and `witnessPicker` used to interpolate their
    // arguments raw while every other builder in the file called `encode()`
    // -- safe only as long as a trick id is a catalogue id and a pubkey is
    // hex, which is exactly what the file's own comment on [Uri.encode]
    // warns stops being safe the moment either carries a space or a slash.

    @Test
    fun `a trick route round-trips both its sport and its trick id`() {
        val route = SkativeDestinations.trick("skate", "kickflip variant/switch")

        assertFalse('+' in route, route)
        assertEquals("kickflip variant/switch", argumentOf(route))
    }

    @Test
    fun `a friend route round-trips a pubkey`() {
        val pubkey = "a".repeat(64)
        assertEquals(pubkey, argumentOf(SkativeDestinations.friend(pubkey)))
    }

    @Test
    fun `a friend route can ask for the challenge dialog in a sport`() {
        val pubkey = "a".repeat(64)
        assertEquals("friend/$pubkey", SkativeDestinations.friend(pubkey))
        assertEquals("friend/$pubkey?challenge=bmx", SkativeDestinations.friend(pubkey, challengeSportId = "bmx"))
    }

    @Test
    fun `a witness picker route round-trips a pubkey`() {
        val pubkey = "b".repeat(64)
        assertEquals(pubkey, argumentOf(SkativeDestinations.witnessPicker(pubkey)))
    }

    @Test
    fun `an uploaded tutorial's route carries the sender only when there is one`() {
        assertEquals("tutorial_video/abc", SkativeDestinations.tutorialVideo(null, "abc"))
        assertEquals("tutorial_video/abc?from=ff00", SkativeDestinations.tutorialVideo("ff00", "abc"))
        assertEquals("add_tutorial/skate/ollie", SkativeDestinations.addTutorial("skate", "ollie"))
    }

    @Test
    fun `tutorial download consent is explicit and bound`() {
        assertEquals("tutorial_video/t1?from=ff00", SkativeDestinations.tutorialVideo("ff00", "t1"))
        val route = Uri.parse(SkativeDestinations.tutorialVideo("ff00", "t1", "hash with&characters"))
        assertEquals("ff00", route.getQueryParameter(SkativeDestinations.TUTORIAL_FROM_ARG))
        assertEquals("hash with&characters", route.getQueryParameter(SkativeDestinations.TUTORIAL_DOWNLOAD_ARG))
        // A local upload cannot accidentally request a remote download.
        assertEquals("tutorial_video/t1", SkativeDestinations.tutorialVideo(null, "t1", "h1"))
    }

    // ---- 0.4.3's player destination (review P2-4) ---------------------------

    /** A destination as `composable(route, arguments)` makes one: the id is the pattern's hash. */
    private fun playerDestination(route: String) = androidx.navigation.NavDestination("test").apply {
        this.route = route
        listOf(SkativeDestinations.DECK_KIND_ARG, SkativeDestinations.DECK_KEY_ARG).forEach { name ->
            addArgument(name, androidx.navigation.NavArgument.Builder().setType(androidx.navigation.NavType.StringType).build())
        }
        listOf(SkativeDestinations.START_ARG, SkativeDestinations.SHELF_ARG)
            .filter { "{$it}" in route }
            .forEach { name ->
                addArgument(
                    name,
                    androidx.navigation.NavArgument.Builder()
                        .setType(androidx.navigation.NavType.StringType).setIsNullable(true).setDefaultValue(null).build(),
                )
            }
    }

    private fun deckOf(args: android.os.Bundle?) = PlayerDeck.fromRoute(
        kind = args?.getString(SkativeDestinations.DECK_KIND_ARG),
        key = args?.getString(SkativeDestinations.DECK_KEY_ARG),
        start = args?.getString(SkativeDestinations.START_ARG),
        shelf = args?.getString(SkativeDestinations.SHELF_ARG),
    )

    @Test
    fun `0_4_3's player pattern is still registered, under the id a saved back stack names`() {
        assertEquals("player/{deckKind}/{deckKey}?start={start}", SkativeDestinations.PLAYER_V043)
        assertEquals(listOf(SkativeDestinations.PLAYER, SkativeDestinations.PLAYER_V043), SkativeDestinations.PLAYER_ROUTES)
        // Navigation's id for a route destination: what 0.4.3 saved for every player entry.
        assertEquals(
            "android-app://androidx.navigation/player/{deckKind}/{deckKey}?start={start}".hashCode(),
            playerDestination(SkativeDestinations.PLAYER_V043).id,
        )
        assertFalse(playerDestination(SkativeDestinations.PLAYER).id == playerDestination(SkativeDestinations.PLAYER_V043).id)
    }

    @Test
    fun `a route 0_4_3 built still opens the player on the same deck`() {
        // As 0.4.3's SkativeDestinations.player wrote it: no shelf.
        val match = playerDestination(SkativeDestinations.PLAYER_V043).matchRoute("player/recent/skate?start=claim%201")
        assertEquals(PlayerDeck(DeckKind.RECENT, "skate", "claim 1"), deckOf(match?.matchingArgs))
    }

    @Test
    fun `a route with a row lands on today's pattern, row and all`() {
        val graph = androidx.navigation.NavGraph(androidx.navigation.NavGraphNavigator(androidx.navigation.NavigatorProvider()))
        SkativeDestinations.PLAYER_ROUTES.forEach { graph.addDestination(playerDestination(it)) }
        val route = PlayerDeck.bag("skate", "fails & bails", "claim 1").route()

        // As NavController.navigate(route) finds its destination in 2.8.5.
        val match = graph.matchRouteComprehensive(route, searchChildren = true, searchParent = false, lastVisited = graph)
        assertEquals(SkativeDestinations.PLAYER, match?.destination?.route)
        assertEquals(PlayerDeck.bag("skate", "fails & bails", "claim 1"), deckOf(match?.matchingArgs))
    }
}
