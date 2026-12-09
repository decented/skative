package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import dev.forgesworn.skative.social.RemoteClaim
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The two decks that are not the rider's own (decisions-v0.2 §20b).
 *
 * A friend's clip and a feed clip used to have a screen each, so neither was
 * ever a *pile* -- a rider opened one, backed out, and opened the next. §20b
 * says every thumbnail opens the player on the deck it belongs to, and these
 * are the two orders that were missing: whose clips, and in what order.
 */
class RemoteDeckResolverTest {

    private fun claim(
        id: String,
        author: String = "aa".repeat(32),
        createdAt: Long,
    ) = RemoteClaim(
        address = "30580:$author:$id",
        authorPubkey = author,
        claimId = id,
        label = "Kickflip",
        trickId = "kickflip",
        sport = "skate",
        performed = "2026-09-07",
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = "cc".repeat(32),
        clipUrl = "https://blossom.example/$id",
        imageUrl = null,
        contentHash = "dd".repeat(32),
        contentKeyHex = "ee".repeat(32),
        outcome = ClaimOutcome.LANDED,
        createdAt = createdAt,
    )

    private fun row(id: String, createdAt: Long, videoUrl: String? = "https://cdn.example/$id.mp4") =
        PublicFeedEntity(
            id = id,
            kind = 22,
            authorPubkey = "bb".repeat(32),
            createdAt = createdAt,
            title = "Clip $id",
            videoUrl = videoUrl,
            imageUrl = null,
            dim = "1080x1920",
            durationSeconds = 8.0,
        )

    private val one = "11".repeat(32)
    private val two = "22".repeat(32)

    @Test
    fun `the friends deck is every friend's clip, newest first`() {
        val claims = listOf(
            claim("a", author = one, createdAt = 100),
            claim("b", author = two, createdAt = 300),
            claim("c", author = one, createdAt = 200),
        )

        val deck = DeckResolver.friends(PlayerDeck.friends("30580:$one:a"), claims)

        assertEquals(listOf("b", "c", "a"), deck.map { it.claimId })
    }

    @Test
    fun `a friend's own deck is theirs alone`() {
        val claims = listOf(
            claim("a", author = one, createdAt = 100),
            claim("b", author = two, createdAt = 300),
            claim("c", author = one, createdAt = 200),
        )

        val deck = DeckResolver.friends(PlayerDeck.friendsOf(one, "30580:$one:a"), claims)

        assertEquals(listOf("c", "a"), deck.map { it.claimId })
    }

    /**
     * A pubkey is hex, and hex has a case. The deck key is lower-cased when it
     * is made, but the claim's own author field came off a relay.
     */
    @Test
    fun `an author deck matches whatever case the relay used`() {
        val claims = listOf(claim("a", author = one.uppercase(), createdAt = 100))

        val deck = DeckResolver.friends(PlayerDeck.friendsOf(one, "30580:$one:a"), claims)

        assertEquals(1, deck.size)
    }

    @Test
    fun `the everyone deck is newest first`() {
        val rows = listOf(row("a", createdAt = 100), row("b", createdAt = 300), row("c", createdAt = 200))

        assertEquals(listOf("b", "c", "a"), DeckResolver.everyone(rows).map { it.id })
    }

    /**
     * The feed's list shows rows with no video -- a claim with no clip is
     * still a trick that happened -- but a page with nothing to play is a
     * black screen the rider has to swipe past, so the deck leaves them out.
     */
    @Test
    fun `a feed row with nothing to play is not a page`() {
        val rows = listOf(row("a", createdAt = 100), row("b", createdAt = 200, videoUrl = null))

        assertEquals(listOf("a"), DeckResolver.everyone(rows).map { it.id })
    }

    @Test
    fun `the deck opens on the clip that was tapped`() {
        val claims = listOf(
            claim("a", author = one, createdAt = 100),
            claim("b", author = one, createdAt = 300),
        )
        val deck = DeckResolver.friends(PlayerDeck.friends("30580:$one:a"), claims)

        assertEquals(1, DeckResolver.startIndexOf(deck.map { it.address }, "30580:$one:a"))
    }

    @Test
    fun `a clip that is no longer in the deck opens at the top`() {
        val deck = DeckResolver.friends(
            PlayerDeck.friends("30580:$one:gone"),
            listOf(claim("a", author = one, createdAt = 100)),
        )

        assertEquals(0, DeckResolver.startIndexOf(deck.map { it.address }, "30580:$one:gone"))
    }

    /**
     * Somebody else's clips are not in the rider's scrapbook, so the resolver
     * that reads the scrapbook must not answer for them: a deck quietly built
     * out of the wrong table would page the rider through their own clips
     * under a friend's name.
     */
    @Test
    fun `the scrapbook resolver answers nothing for a remote deck`() {
        assertTrue(DeckResolver.resolve(PlayerDeck.friends("30580:$one:a"), emptyList()).isEmpty())
        assertTrue(DeckResolver.resolve(PlayerDeck.everyone("ALL", "abc"), emptyList()).isEmpty())
        assertTrue(DeckKind.FRIENDS.isRemote)
        assertTrue(DeckKind.EVERYONE.isRemote)
        assertTrue(!DeckKind.RECENT.isRemote)
    }

    @Test
    fun `both remote kinds survive a round trip through a route`() {
        assertEquals(DeckKind.FRIENDS, DeckKind.fromRoute(DeckKind.FRIENDS.routeValue))
        assertEquals(DeckKind.EVERYONE, DeckKind.fromRoute(DeckKind.EVERYONE.routeValue))
    }
}
