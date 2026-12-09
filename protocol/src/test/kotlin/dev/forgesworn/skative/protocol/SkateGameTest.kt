package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The wire for a game of SKATE by post (decisions v0.2 §19): the challenge,
 * the four tags that make a claim a move, and the one private disagreement.
 */
class SkateGameTest {

    private val challenger = KeyGen.randomSigner()
    private val opponent = KeyGen.randomSigner()

    private fun game() = SkateGame(
        id = "game-1",
        opponentPubkey = opponent.pubkeyHex,
        sport = "skate",
        note = "first to five, no excuses",
    )

    @Test
    fun `a challenge round-trips through its tags`() {
        val original = game().copy(letters = "SK8", tries = 3, mode = SkateGameMode.LIVE)
        val parsed = SkateGame.parse(original.toUnsigned(1_757_000_000L))

        assertEquals(original, parsed)
    }

    @Test
    fun `every word a game can be spelled with survives the wire, whatever the sport`() {
        val words = listOf(
            "skate" to "SKATE", "scooter" to "SCOOT", "bmx" to "BIKE",
            "skate" to "SKATIVE", "scooter" to "SHOPNAME", "bmx" to "ABC", "skate" to "ABCDEFGHI",
        )
        for ((sport, word) in words) {
            val original = game().copy(sport = sport, letters = word)
            val parsed = assertNotNull(SkateGame.parse(original.toUnsigned(1_757_000_000L)))
            assertEquals(word, parsed.letters)
            assertEquals(original, parsed)
        }
    }

    @Test
    fun `the wire takes the longest word the dialog allows and truncates only past its own ceiling`() {
        val nine = "ABCDEFGHI"
        assertEquals(nine, assertNotNull(SkateGame.parse(game().copy(letters = nine).toUnsigned())).letters)
        val rumor = game().copy(letters = "A".repeat(SkateGame.MAX_LETTERS + 5)).toUnsigned()
        assertEquals(SkateGame.MAX_LETTERS, assertNotNull(SkateGame.parse(rumor)).letters.length)
    }

    @Test
    fun `the defaults are SKATE, one try, and either kind of move`() {
        val parsed = assertNotNull(SkateGame.parse(game().toUnsigned()))

        assertEquals("SKATE", parsed.letters)
        assertEquals(1, parsed.tries)
        assertEquals(SkateGameMode.ANY, parsed.mode)
    }

    @Test
    fun `a challenge is addressable by the challenger and its id`() {
        assertEquals(
            "30587:${challenger.pubkeyHex.lowercase()}:game-1",
            game().address(challenger.pubkeyHex),
        )
    }

    @Test
    fun `an unreadable rule is clamped rather than thrown away`() {
        val rumor = UnsignedEvent(
            kind = SkateGame.KIND,
            tags = listOf(
                listOf("d", "game-1"),
                listOf("p", opponent.pubkeyHex),
                listOf("sport", "skate"),
                listOf("tries", "9999"),
                listOf("mode", "telepathy"),
            ),
        )

        val parsed = assertNotNull(SkateGame.parse(rumor))
        assertEquals(SkateGame.MAX_TRIES, parsed.tries)
        // A mode this build has never heard of reads as the permissive one,
        // so a rider is never held to a rule the app cannot describe.
        assertEquals(SkateGameMode.ANY, parsed.mode)
    }

    @Test
    fun `a challenge with no opponent is not a challenge`() {
        val rumor = UnsignedEvent(
            kind = SkateGame.KIND,
            tags = listOf(listOf("d", "game-1"), listOf("sport", "skate")),
        )

        assertNull(SkateGame.parse(rumor))
    }

    @Test
    fun `the wrong kind never parses as a challenge`() {
        assertNull(SkateGame.parse(UnsignedEvent(kind = SkativeClaim.KIND, tags = game().toTags())))
    }

    // ---- the move tags ------------------------------------------------------

    private fun claim() = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "kickflip",
        context = "flat",
        label = "Kickflip on flat",
        performed = "2026-09-09",
    )

    @Test
    fun `a decorated claim rumor is still a claim, and is also a move`() {
        val move = SkateMove.Move("game-1", 3, SkateMoveRole.MATCH, SkateMoveMode.LIVE)
        val rumor = SkateMove.decorate(claim().toUnsigned(1_757_000_000L), move)

        // Every screen that has ever read a claim reads a move with no
        // special case: that is the whole reason the move is four tags.
        val readBack = assertNotNull(SkativeClaim.parse(rumor))
        assertEquals("kickflip", readBack.trick)
        assertEquals(move, SkateMove.parse(rumor))
    }

    @Test
    fun `the client tag stays last`() {
        val rumor = SkateMove.decorate(
            claim().toUnsigned(),
            SkateMove.Move("game-1", 0, SkateMoveRole.SET, SkateMoveMode.COLLECTION),
        )

        assertEquals("client", rumor.tags.last().first())
    }

    @Test
    fun `the move tags stay out of the content hash`() {
        val wire = claim()
        val plain = wire.toUnsigned()
        val decorated = SkateMove.decorate(
            plain,
            SkateMove.Move("game-1", 1, SkateMoveRole.MATCH, SkateMoveMode.LIVE),
        )

        // A vouch on a move binds to the same hash a vouch on any other clip
        // of that trick would, so a move re-shared outside the game keeps it.
        assertEquals(
            assertNotNull(SkativeClaim.parse(plain)).contentHash(),
            assertNotNull(SkativeClaim.parse(decorated)).contentHash(),
        )
    }

    @Test
    fun `half a move is not a move`() {
        val partial = claim().toUnsigned().let { rumor ->
            rumor.copy(tags = rumor.tags + listOf(listOf("game", "game-1")))
        }

        assertNull(SkateMove.parse(partial))
    }

    @Test
    fun `an ordinary claim is not a move`() {
        assertNull(SkateMove.parse(claim().toUnsigned()))
    }

    // ---- show me another angle ----------------------------------------------

    @Test
    fun `an angle request round-trips and is one per move`() {
        val ask = AngleRequest("game-1", 4, "the landing is off screen")
        val parsed = assertNotNull(AngleRequest.parse(ask.toUnsigned()))

        assertEquals(ask, parsed)
        assertEquals("game-1:4", ask.dTag())
        assertTrue(ask.address(challenger.pubkeyHex).startsWith("30588:"))
    }

    @Test
    fun `an angle request with no move names nothing`() {
        val rumor = UnsignedEvent(
            kind = AngleRequest.KIND,
            tags = listOf(listOf("d", "game-1:x"), listOf("game", "game-1")),
        )

        assertNull(AngleRequest.parse(rumor))
    }
}
