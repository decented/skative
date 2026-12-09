package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The game of SKATE by post (decisions-v0.2 §19).
 *
 * Every rule here is one a skater already knows, which is the point of the
 * feature -- so the tests are written as games rather than as unit cases: a
 * sequence of moves in, a scoreboard out. What is actually being pinned down
 * is that the state is *derived*, so the same moves always make the same
 * game whichever phone reads them, and that a move the rules do not allow is
 * ignored rather than obeyed.
 */
class SkateGamesTest {

    private val ada = "a".repeat(64)
    private val bo = "b".repeat(64)

    private val base = 1_757_000_000_000L

    private val DAY = 24 * 60 * 60_000L

    /** Midnight local on the day [at] falls on: how a move off the wire is filed. */
    private fun startOfSameDay(at: Long): Long =
        SessionGrouper.startOfDay(SessionGrouper.localDate(at)) ?: at

    private fun game(
        letters: String = "SKATE",
        tries: Int = 1,
        mode: GameMode = GameMode.ANY,
    ) = SkateGame(
        id = "game-1",
        challengerPubkey = ada,
        opponentPubkey = bo,
        sport = Sport.SKATE,
        letters = letters,
        tries = tries,
        mode = mode,
        createdAt = base / 1000,
    )

    private var nextIndex = 0

    private fun move(
        rider: String,
        role: MoveRole,
        outcome: Outcome = Outcome.LANDED,
        trick: String = "kickflip",
        context: String = "flat",
        mode: MoveMode = MoveMode.COLLECTION,
        index: Int = nextIndex++,
        capturedAt: Long? = base + index * 60_000L,
    ) = SkateMove(
        gameId = "game-1",
        index = index,
        claimAddress = "30580:$rider:move-$index",
        riderPubkey = rider,
        role = role,
        mode = mode,
        variant = TrickVariantKey.of(Sport.SKATE, trick, context),
        outcome = outcome,
        label = "$trick on $context",
        capturedAt = capturedAt,
        createdAt = base + index * 60_000L,
    )

    private fun fresh() {
        nextIndex = 0
    }

    // ---- a whole game, both ways -------------------------------------------

    @Test
    fun `the challenger runs the opponent out of letters`() {
        fresh()
        val moves = mutableListOf<SkateMove>()
        // Ada sets a kickflip; Bo misses it. Five times over.
        repeat(5) {
            moves += move(ada, MoveRole.SET)
            moves += move(bo, MoveRole.MATCH, outcome = Outcome.FAIL)
        }

        val state = GameState.derive(game(), moves)

        assertTrue(state.finished)
        assertEquals(ada, state.winner)
        assertEquals(bo, state.loser)
        assertEquals(5, state.lettersFor(bo))
        assertEquals(0, state.lettersFor(ada))
        assertEquals("S K A T E", state.scoreboardFor(bo))
        assertEquals("_ _ _ _ _", state.scoreboardFor(ada))
        assertNull(state.turn)
    }

    @Test
    fun `the opponent runs the challenger out of letters`() {
        fresh()
        val moves = mutableListOf<SkateMove>()
        // Ada bails her own first set, so the set passes to Bo -- and from
        // there Bo sets and Ada misses, five times.
        moves += move(ada, MoveRole.SET, outcome = Outcome.BAIL)
        repeat(5) {
            moves += move(bo, MoveRole.SET)
            moves += move(ada, MoveRole.MATCH, outcome = Outcome.BAIL)
        }

        val state = GameState.derive(game(), moves)

        assertTrue(state.finished)
        assertEquals(bo, state.winner)
        assertEquals(5, state.lettersFor(ada))
        assertEquals(0, state.lettersFor(bo))
    }

    @Test
    fun `a landed match leaves the setter setting again`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET),
                move(bo, MoveRole.MATCH),
            ),
        )

        assertEquals(ada, state.turn)
        assertEquals(MoveRole.SET, state.turnRole)
        assertEquals(0, state.lettersFor(bo))
        assertNull(state.setVariant)
    }

    // ---- the setter's own bail ---------------------------------------------

    @Test
    fun `a setter who bails their set passes it over and takes nothing`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(move(ada, MoveRole.SET, outcome = Outcome.BAIL)),
        )

        assertEquals(bo, state.turn)
        assertEquals(MoveRole.SET, state.turnRole)
        assertEquals(0, state.lettersFor(ada))
        assertEquals(0, state.lettersFor(bo))
    }

    // ---- five letters -------------------------------------------------------

    @Test
    fun `the word decides how many letters it takes`() {
        fresh()
        val moves = mutableListOf<SkateMove>()
        repeat(2) {
            moves += move(ada, MoveRole.SET)
            moves += move(bo, MoveRole.MATCH, outcome = Outcome.FAIL)
        }

        val state = GameState.derive(game(letters = "SK"), moves)

        assertTrue(state.finished)
        assertEquals(bo, state.loser)
        assertEquals("S K", state.scoreboardFor(bo))
    }

    @Test
    fun `a move after the game is over changes nothing`() {
        fresh()
        val moves = mutableListOf<SkateMove>()
        repeat(2) {
            moves += move(ada, MoveRole.SET)
            moves += move(bo, MoveRole.MATCH, outcome = Outcome.FAIL)
        }
        moves += move(ada, MoveRole.SET)

        val state = GameState.derive(game(letters = "SK"), moves)

        assertTrue(state.finished)
        assertEquals(setOf(MoveFlag.OUT_OF_TURN), state.moves.last().flags)
        assertFalse(state.moves.last().counted)
    }

    // ---- out of turn --------------------------------------------------------

    @Test
    fun `a move out of turn is shown and ignored`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET),
                // Ada again, with the answer owed by Bo.
                move(ada, MoveRole.MATCH),
                move(bo, MoveRole.MATCH, outcome = Outcome.FAIL),
            ),
        )

        val stray = state.moves[1]
        assertFalse(stray.counted)
        assertEquals(setOf(MoveFlag.OUT_OF_TURN), stray.flags)
        // The game is exactly where the stray move found it: Bo missed, Bo has
        // a letter, Ada sets again.
        assertEquals(1, state.lettersFor(bo))
        assertEquals(ada, state.turn)
    }

    @Test
    fun `a move that calls itself the wrong half is out of turn`() {
        fresh()
        val state = GameState.derive(
            game(),
            // Bo owes a match and sends a set.
            listOf(move(ada, MoveRole.SET), move(bo, MoveRole.SET)),
        )

        assertFalse(state.moves[1].counted)
        assertEquals(setOf(MoveFlag.OUT_OF_TURN), state.moves[1].flags)
        assertEquals(bo, state.turn)
        assertEquals(MoveRole.MATCH, state.turnRole)
    }

    // ---- the wrong trick ----------------------------------------------------

    @Test
    fun `a match on a different variant is not a match`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET, trick = "kickflip"),
                move(bo, MoveRole.MATCH, trick = "heelflip"),
            ),
        )

        assertFalse(state.moves[1].counted)
        assertEquals(setOf(MoveFlag.WRONG_TRICK), state.moves[1].flags)
        // No letter for filming the wrong trick, and the match is still owed.
        assertEquals(0, state.lettersFor(bo))
        assertEquals(bo, state.turn)
        assertEquals(MoveRole.MATCH, state.turnRole)
        assertEquals(TrickVariantKey.of(Sport.SKATE, "kickflip", "flat"), state.setVariant)
    }

    @Test
    fun `the same trick on a different obstacle is a different variant`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET, trick = "kickflip", context = "flat"),
                move(bo, MoveRole.MATCH, trick = "kickflip", context = "ledge"),
            ),
        )

        assertEquals(setOf(MoveFlag.WRONG_TRICK), state.moves[1].flags)
    }

    // ---- the tries rule -----------------------------------------------------

    @Test
    fun `one try is the default and one miss is a letter`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(move(ada, MoveRole.SET), move(bo, MoveRole.MATCH, outcome = Outcome.FAIL)),
        )

        assertEquals(1, state.lettersFor(bo))
        assertEquals(ada, state.turn)
    }

    @Test
    fun `two tries means the first miss is not a letter`() {
        fresh()
        val rules = game(tries = 2)
        val first = GameState.derive(
            rules,
            listOf(move(ada, MoveRole.SET), move(bo, MoveRole.MATCH, outcome = Outcome.FAIL)),
        )

        assertEquals(0, first.lettersFor(bo))
        assertEquals(bo, first.turn)
        assertEquals(MoveRole.MATCH, first.turnRole)
        assertEquals(1, first.triesUsed)

        fresh()
        val second = GameState.derive(
            rules,
            listOf(
                move(ada, MoveRole.SET),
                move(bo, MoveRole.MATCH, outcome = Outcome.FAIL),
                move(bo, MoveRole.MATCH, outcome = Outcome.FAIL),
            ),
        )
        assertEquals(1, second.lettersFor(bo))
        assertEquals(ada, second.turn)

        fresh()
        val landed = GameState.derive(
            rules,
            listOf(
                move(ada, MoveRole.SET),
                move(bo, MoveRole.MATCH, outcome = Outcome.BAIL),
                move(bo, MoveRole.MATCH, outcome = Outcome.LANDED),
            ),
        )
        assertEquals(0, landed.lettersFor(bo))
        assertEquals(ada, landed.turn)
    }

    // ---- ordering is evidence ----------------------------------------------

    @Test
    fun `a move filmed the day before the one it answers is flagged and still counted`() {
        fresh()
        val set = move(ada, MoveRole.SET, capturedAt = base)
        val answer = move(bo, MoveRole.MATCH, capturedAt = base - DAY)

        val state = GameState.derive(game(), listOf(set, answer))

        assertTrue(state.moves[1].counted)
        assertEquals(setOf(MoveFlag.OUT_OF_ORDER), state.moves[1].flags)
        // Counted: the game moved on, and the app says so on the move rather
        // than voiding it (§19).
        assertEquals(ada, state.turn)
    }

    /**
     * The same exchange read on the two phones playing it.
     *
     * A move made here knows the second the camera rolled; the same move seen
     * from the other side knows only the day, because a Friends claim
     * publishes `performed` and not a time (§4) and the receiving device files
     * it at midnight. Comparing one against the other flagged an honest
     * same-day answer as filmed before the move it answered -- on whichever
     * phone happened to hold the precise copy, and not on the other. §19's
     * whole footing is that both phones derive the same game, so the two
     * directions have to agree.
     */
    @Test
    fun `an honest same-day answer reads the same on both phones`() {
        fresh()
        val midnight = startOfSameDay(base)
        val morning = midnight + 9 * 60 * 60_000L
        val afternoon = midnight + 15 * 60 * 60_000L

        // Bo's phone: Ada's set arrived over the wire as a date, Bo's own
        // answer is theirs and knows the time it was filmed.
        val onBosPhone = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET, capturedAt = midnight),
                move(bo, MoveRole.MATCH, capturedAt = afternoon),
            ),
        )

        fresh()
        // Ada's phone: the same two moves, the other way round.
        val onAdasPhone = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET, capturedAt = morning),
                move(bo, MoveRole.MATCH, capturedAt = midnight),
            ),
        )

        assertTrue(onBosPhone.moves[1].flags.isEmpty(), "an answer filmed the same day is not out of order")
        assertTrue(onAdasPhone.moves[1].flags.isEmpty(), "and it is not out of order from the other side either")
    }

    /**
     * A second try answers the setter, not the rider's own first try.
     *
     * With `tries` above one the move immediately before a rider's second
     * attempt is their *own* first attempt, and a move does not answer
     * itself. Reading it as the answered move made the flag say "filmed
     * before the move it answers" about a move it does not answer at all.
     */
    @Test
    fun `a second try is measured against the set it answers, not the rider's own first try`() {
        fresh()
        val state = GameState.derive(
            game(tries = 2),
            listOf(
                move(ada, MoveRole.SET, capturedAt = base),
                move(bo, MoveRole.MATCH, outcome = Outcome.BAIL, capturedAt = base + 2 * DAY),
                move(bo, MoveRole.MATCH, outcome = Outcome.BAIL, capturedAt = base + DAY),
            ),
        )

        assertTrue(state.moves[2].counted)
        assertTrue(
            state.moves[2].flags.isEmpty(),
            "the second try was filmed after Ada's set, which is the move it answers",
        )
    }

    @Test
    fun `a move with no capture time is not accused of anything`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET, capturedAt = base + 10 * 60_000L),
                move(bo, MoveRole.MATCH, capturedAt = null),
            ),
        )

        assertTrue(state.moves[1].flags.isEmpty())
    }

    // ---- live-only games ----------------------------------------------------

    @Test
    fun `a live-only game refuses a clip out of the bag`() {
        fresh()
        val state = GameState.derive(
            game(mode = GameMode.LIVE),
            listOf(move(ada, MoveRole.SET, mode = MoveMode.COLLECTION)),
        )

        assertFalse(state.moves[0].counted)
        assertEquals(setOf(MoveFlag.NOT_LIVE), state.moves[0].flags)
        assertEquals(ada, state.turn)
    }

    @Test
    fun `a live-only game takes a live move`() {
        fresh()
        val state = GameState.derive(
            game(mode = GameMode.LIVE),
            listOf(move(ada, MoveRole.SET, mode = MoveMode.LIVE)),
        )

        assertTrue(state.moves[0].counted)
        assertEquals(bo, state.turn)
    }

    // ---- acceptance ---------------------------------------------------------

    @Test
    fun `a move is accepted by the opponent's next move`() {
        fresh()
        val state = GameState.derive(
            game(),
            listOf(
                move(ada, MoveRole.SET),
                move(bo, MoveRole.MATCH),
                move(ada, MoveRole.SET),
            ),
        )

        assertEquals(1, state.moves[0].acceptedByIndex)
        assertEquals(2, state.moves[1].acceptedByIndex)
        assertNull(state.moves[2].acceptedByIndex)
        assertEquals(2, state.pendingAcceptance?.index)
        // Bo is next, and their move would accept Ada's set.
        assertEquals(2, state.acceptedBy(bo)?.index)
        // Ada does not accept her own move.
        assertNull(state.acceptedBy(ada))
    }

    @Test
    fun `a second try does not accept the rider's own previous try`() {
        fresh()
        val state = GameState.derive(
            game(tries = 2),
            listOf(
                move(ada, MoveRole.SET),
                move(bo, MoveRole.MATCH, outcome = Outcome.FAIL),
                move(bo, MoveRole.MATCH, outcome = Outcome.FAIL),
            ),
        )

        assertEquals(1, state.moves[0].acceptedByIndex)
        assertNull(state.moves[1].acceptedByIndex)
        assertNull(state.moves[2].acceptedByIndex)
    }

    @Test
    fun `a move delivered twice is played once`() {
        fresh()
        val set = move(ada, MoveRole.SET, index = 0)
        // The same claim, off two relays: one move, however many times it
        // arrives.
        val state = GameState.derive(game(), listOf(set, set.copy(createdAt = set.createdAt + 5_000)))

        assertEquals(1, state.moves.size)
        assertEquals(bo, state.turn)
    }

    /**
     * Two *different* moves claiming one index, which a game by post can
     * genuinely produce: both phones offline, both riders make move 4, both
     * right about what they knew.
     *
     * The old rule dropped the second one on the floor -- a rider's own clip
     * simply not in their own game, with nothing said about it. It is shown,
     * greyed, with the reason on it, and both phones pick the same winner
     * because the tie-break is total and has nothing to do with which copy
     * arrived first -- or with any clock.
     */
    @Test
    fun `two moves claiming one index leave one in the game and the other visible`() {
        fresh()
        val first = move(ada, MoveRole.SET, index = 0)
        val second = first.copy(claimAddress = "30580:$ada:elsewhere", createdAt = first.createdAt + 60_000)

        val state = GameState.derive(game(), listOf(second, first))
        val reversed = GameState.derive(game(), listOf(first, second))

        assertEquals(2, state.moves.size, "the move the rider filmed is not thrown away in silence")
        assertEquals(
            second.claimAddress,
            state.moves[0].move.claimAddress,
            "the lower claim coordinate holds the place, on both phones",
        )
        assertTrue(state.moves[0].counted)
        assertFalse(state.moves[1].counted)
        assertEquals(setOf(MoveFlag.OUT_OF_TURN), state.moves[1].flags)
        // The order they were handed over in is a property of the relays, and
        // the game must not be.
        assertEquals(
            state.moves.map { it.move.claimAddress to it.counted },
            reversed.moves.map { it.move.claimAddress to it.counted },
        )
    }

    /**
     * The same collision, read from both riders' phones.
     *
     * `createdAt` is not one quantity: a phone stamps its own rider's move
     * with the moment the claim was filed, and the opponent's with the moment
     * that gift wrap was finally published -- which for a game played out of
     * signal is a day later. Ada's phone therefore sees her own move as early
     * and Bo's as late; Bo's phone sees exactly the reverse. If the clock
     * broke the tie the two phones would count different moves, hand the turn
     * to different riders and never agree again -- and a peer who backdated
     * their wrap would win every collision.
     */
    @Test
    fun `both phones count the same move when two riders claim one index`() {
        fresh()
        val adasMove = move(ada, MoveRole.SET, index = 0)
        val bosMove = move(bo, MoveRole.SET, index = 0)

        // On Ada's phone: her own move is filed on Monday morning, Bo's wrap
        // reaches her on Tuesday.
        val onAdasPhone = GameState.derive(
            game(),
            listOf(
                adasMove.copy(createdAt = base),
                bosMove.copy(createdAt = base + DAY),
            ),
        )
        // On Bo's phone: the same two moves, the clocks the other way round.
        val onBosPhone = GameState.derive(
            game(),
            listOf(
                adasMove.copy(createdAt = base + DAY),
                bosMove.copy(createdAt = base),
            ),
        )

        val countedOnAdas = onAdasPhone.moves.single { it.counted }.move.claimAddress
        val countedOnBos = onBosPhone.moves.single { it.counted }.move.claimAddress
        assertEquals(countedOnAdas, countedOnBos, "both phones count the same move")
        assertEquals(onAdasPhone.turn, onBosPhone.turn, "and hand the turn to the same rider")
        assertEquals(
            onAdasPhone.moves.map { it.move.claimAddress to it.counted },
            onBosPhone.moves.map { it.move.claimAddress to it.counted },
        )
    }

    @Test
    fun `a move out of turn does not take the index from the move that was due`() {
        fresh()
        val adasSet = move(ada, MoveRole.SET, index = 0)
        // Bo's move sorts first at the same index, but it is Ada's turn to set.
        val bosMove = move(bo, MoveRole.SET, index = 0).copy(claimAddress = "0-sorts-first")

        val state = GameState.derive(game(), listOf(bosMove, adasSet))

        assertEquals(adasSet.claimAddress, state.moves.single { it.counted }.move.claimAddress)
    }

    // ---- silence ------------------------------------------------------------

    @Test
    fun `seven days of silence is worth a nudge and sixty is abandoned`() {
        val day = 24L * 60 * 60 * 1000
        assertFalse(GameSilence.needsReminder(base, base + 6 * day))
        assertTrue(GameSilence.needsReminder(base, base + 7 * day))
        assertFalse(GameSilence.isAbandoned(base, base + 59 * day))
        assertTrue(GameSilence.isAbandoned(base, base + 60 * day))
        // Abandoned is past reminding, not still being reminded about.
        assertFalse(GameSilence.needsReminder(base, base + 60 * day))
    }
}
