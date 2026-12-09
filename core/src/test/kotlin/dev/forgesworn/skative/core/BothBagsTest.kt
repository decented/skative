package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A random trick from what you both have (decisions-v0.2 §19a).
 *
 * The property that matters above all is §19's: the game is derived, never
 * stored, so the two phones reach the same game from the same moves. The
 * pick adds inputs -- two snapshots and a clip hash per move -- and each of
 * them is held on both phones; these tests derive the game from each
 * phone's copy and compare.
 */
class BothBagsTest {

    private val ada = "a".repeat(64)
    private val bo = "b".repeat(64)
    private val base = 1_757_000_000_000L

    private fun v(trick: String, context: String = "flat", vararg mods: String) =
        TrickVariantKey.of(Sport.SKATE, trick, context, mods.toList())

    private fun bagged(vararg variants: TrickVariantKey) = variants.map { BagEntry(it, inTheBag = true) }
    private fun landed(vararg variants: TrickVariantKey) = variants.map { BagEntry(it, inTheBag = false) }

    private val kickflip = v("kickflip")
    private val heelflip = v("heelflip")
    private val ollie = v("ollie")
    private val shuvit = v("pop-shuvit")
    private val treflip = v("tre-flip")
    private val fakieFlip = v("kickflip", "flat", "fakie")

    private val adaBag = BagSnapshot(ada, bagged(kickflip, heelflip, ollie, shuvit) + landed(treflip))
    private val boBag = BagSnapshot(bo, bagged(kickflip, heelflip, ollie, shuvit, fakieFlip))

    private fun game(pick: PickRule = PickRule.BOTH_BAGS, tries: Int = 1) = SkateGame(
        id = "game-1",
        challengerPubkey = ada,
        opponentPubkey = bo,
        sport = Sport.SKATE,
        tries = tries,
        createdAt = base / 1000,
        pick = pick,
    )

    private fun move(
        index: Int,
        rider: String,
        role: MoveRole,
        variant: TrickVariantKey,
        outcome: Outcome = Outcome.LANDED,
        clipHash: String? = hash(index),
        local: Boolean = false,
    ) = SkateMove(
        gameId = "game-1",
        index = index,
        claimAddress = "30580:$rider:move-$index",
        riderPubkey = rider,
        role = role,
        mode = MoveMode.COLLECTION,
        variant = variant,
        outcome = outcome,
        label = variant.trickId,
        // The two phones never agree on these: a local move has its real
        // capture and claim times, a wire move the day and the publish time.
        capturedAt = if (local) base + index * 3_600_000L else SessionGrouper.startOfDay(SessionGrouper.localDate(base)),
        createdAt = if (local) base - 86_400_000L else base + index * 60_000L,
        claimId = if (local) "claim-$index" else null,
        clipHash = clipHash,
    )

    private fun hash(index: Int): String = (index.toString(16).padStart(2, '0')).repeat(32)

    /**
     * Plays a game in which every set is the pick and every match lands or
     * misses as [outcomes] says, starting from the game's own derivation of
     * each next trick. Returns the moves as each phone files them.
     */
    private fun play(outcomes: List<Outcome>): Pair<List<SkateMove>, List<SkateMove>> {
        val adaPhone = mutableListOf<SkateMove>()
        val boPhone = mutableListOf<SkateMove>()
        for (outcome in outcomes) {
            val state = GameState.derive(game(), adaPhone, challengerBag = adaBag, opponentBag = boBag)
            val rider = state.turn!!
            val role = state.turnRole!!
            val variant = if (role == MoveRole.SET) state.pickedVariant!! else state.setVariant!!
            val index = state.nextIndex
            adaPhone += move(index, rider, role, variant, outcome, local = rider == ada)
            boPhone += move(index, rider, role, variant, outcome, local = rider == bo)
        }
        return adaPhone to boPhone
    }

    // ---- the draw ------------------------------------------------------------

    @Test
    fun `the draw is sha256 of seed colon index, first eight bytes unsigned, mod size`() {
        // Vectors from Python's hashlib, so the definition does not rest on
        // this implementation alone.
        assertEquals(5, BothBags.draw("game-1", 0, 7))
        assertEquals(454466, BothBags.draw("game-1", 0, 1_000_003))
        // The high bit set (0xb43b...): read as unsigned, not negative.
        assertEquals(4, BothBags.draw("ab".repeat(32), 3, 5))
    }

    @Test
    fun `the pool is sorted by the storage key and symmetric`() {
        val one = BothBags.pool(adaBag, boBag)
        val other = BothBags.pool(boBag, adaBag)
        assertEquals(one, other)
        assertEquals(BothBags.Tier.BAG, one.tier)
        assertEquals(listOf(heelflip, kickflip, ollie, shuvit), one.variants)
        assertEquals("skate|kickflip|flat|fakie", BothBags.key(fakieFlip))
    }

    @Test
    fun `nothing bagged in common falls back to what both have landed`() {
        val a = BagSnapshot(ada, bagged(kickflip) + landed(treflip, ollie))
        val b = BagSnapshot(bo, bagged(treflip) + landed(heelflip, ollie))
        val pool = BothBags.pool(a, b)
        assertEquals(BothBags.Tier.LANDED, pool.tier)
        assertEquals(listOf(ollie, treflip), pool.variants)
    }

    @Test
    fun `the variant is the unit, so a fakie kickflip is not a kickflip`() {
        val a = BagSnapshot(ada, bagged(fakieFlip))
        val b = BagSnapshot(bo, bagged(kickflip) + landed(v("kickflip", "bank")))
        val pool = BothBags.pool(a, b)
        assertEquals(BothBags.Tier.NONE, pool.tier)
        assertTrue(pool.isEmpty)
        assertNull(BothBags.pick(pool, "game-1", 0))
    }

    // ---- the game ------------------------------------------------------------

    @Test
    fun `the first pick seeds from the game id`() {
        val state = GameState.derive(game(), emptyList(), challengerBag = adaBag, opponentBag = boBag)
        assertEquals(PickStatus.ACTIVE, state.pickStatus)
        assertTrue(state.pickActive)
        assertEquals(ada, state.turn)
        assertEquals(BothBags.pick(BothBags.pool(adaBag, boBag), "game-1", 0), state.pickedVariant)
        assertEquals(0, state.pickRepeatCount)
        assertFalse(state.pickWaitingOnUpload)
    }

    @Test
    fun `derived twice from both phones' inputs, the game is the same`() {
        val outcomes = listOf(
            Outcome.LANDED, Outcome.BAIL, // ada sets, bo misses: a letter
            Outcome.LANDED, Outcome.LANDED, // ada sets, bo matches
            Outcome.BAIL, // ada bails her set: it passes to bo
            Outcome.LANDED, Outcome.BAIL, // bo sets, ada misses
        )
        val (adaPhone, boPhone) = play(outcomes)
        val onAda = GameState.derive(game(), adaPhone, challengerBag = adaBag, opponentBag = boBag)
        val onBo = GameState.derive(game(), boPhone, challengerBag = adaBag, opponentBag = boBag)

        assertEquals(onAda.lettersByRider, onBo.lettersByRider)
        assertEquals(1, onAda.lettersFor(ada))
        assertEquals(1, onAda.lettersFor(bo))
        assertEquals(onAda.turn, onBo.turn)
        assertEquals(onAda.turnRole, onBo.turnRole)
        assertEquals(onAda.pickedVariant, onBo.pickedVariant)
        assertNotNull(onAda.pickedVariant)
        assertEquals(onAda.pickRepeatCount, onBo.pickRepeatCount)
        assertEquals(onAda.moves.map { it.flags to it.pick }, onBo.moves.map { it.flags to it.pick })
        assertEquals(onAda.moves.map { it.counted }, onBo.moves.map { it.counted })
        assertTrue(onAda.moves.none { MoveFlag.OFF_PICK in it.flags })
        // Every set was the pick for it.
        onAda.moves.filter { it.move.role == MoveRole.SET }.forEach { assertEquals(it.pick, it.move.variant) }
    }

    @Test
    fun `the pick changes when the clip before it changes`() {
        val set = move(0, ada, MoveRole.SET, BothBags.pick(BothBags.pool(adaBag, boBag), "game-1", 0)!!)
        val pool = BothBags.pool(adaBag, boBag)
        // Matched, so ada sets again, seeded from bo's match. Find two clip
        // hashes that seed different tricks: the pool has four, so they exist.
        val hashes = (1..40).map { "%064x".format(it) }
        val picks = hashes.associateWith { h ->
            GameState.derive(
                game(),
                listOf(set, move(1, bo, MoveRole.MATCH, set.variant, clipHash = h)),
                challengerBag = adaBag,
                opponentBag = boBag,
            ).pickedVariant
        }
        picks.forEach { (h, p) -> assertEquals(BothBags.pick(pool, h, 2), p) }
        assertTrue(picks.values.toSet().size > 1)
    }

    @Test
    fun `a set off the pick is flagged and still counts`() {
        val pick = BothBags.pick(BothBags.pool(adaBag, boBag), "game-1", 0)!!
        val other = BothBags.pool(adaBag, boBag).variants.first { it != pick }
        val moves = listOf(
            move(0, ada, MoveRole.SET, other),
            move(1, bo, MoveRole.MATCH, other, Outcome.BAIL),
        )
        val state = GameState.derive(game(), moves, challengerBag = adaBag, opponentBag = boBag)
        val first = state.moves[0]
        assertTrue(first.counted)
        assertEquals(setOf(MoveFlag.OFF_PICK), first.flags)
        assertEquals(pick, first.pick)
        // The match answers the trick actually set, not the pick.
        assertTrue(state.moves[1].counted)
        assertEquals(1, state.lettersFor(bo))
    }

    @Test
    fun `a pick game derives the same letters, turns and winner as setter's choice`() {
        val pool = BothBags.pool(adaBag, boBag).variants
        // A whole game to five letters with sets on and off the pick, a passed
        // set and a landed match along the way.
        val moves = mutableListOf<SkateMove>()
        var i = 0
        fun add(rider: String, role: MoveRole, variant: TrickVariantKey, outcome: Outcome) {
            moves += move(i, rider, role, variant, outcome); i++
        }
        add(ada, MoveRole.SET, pool[0], Outcome.LANDED)
        add(bo, MoveRole.MATCH, pool[0], Outcome.LANDED)
        add(ada, MoveRole.SET, pool[1], Outcome.BAIL)
        repeat(5) { round ->
            add(bo, MoveRole.SET, pool[round % pool.size], Outcome.LANDED)
            add(ada, MoveRole.MATCH, pool[round % pool.size], Outcome.FAIL)
        }
        val picked = GameState.derive(game(), moves, challengerBag = adaBag, opponentBag = boBag)
        val noBag = GameState.derive(game(), moves)
        val setters = GameState.derive(game(PickRule.SETTERS_CHOICE), moves, challengerBag = adaBag, opponentBag = boBag)
        assertTrue(picked.moves.any { MoveFlag.OFF_PICK in it.flags })
        for (other in listOf(noBag, setters)) {
            assertEquals(other.lettersByRider, picked.lettersByRider)
            assertEquals(other.turn, picked.turn)
            assertEquals(other.finished, picked.finished)
            assertEquals(other.winner, picked.winner)
            assertEquals(other.moves.map { it.counted }, picked.moves.map { it.counted })
            assertEquals(other.moves.map { it.letterTo }, picked.moves.map { it.letterTo })
        }
        assertTrue(picked.finished)
        assertEquals(bo, picked.winner)
    }

    @Test
    fun `an old app's game, with no bag ever, derives exactly as setter's choice`() {
        val moves = listOf(
            move(0, ada, MoveRole.SET, treflip),
            move(1, bo, MoveRole.MATCH, treflip, Outcome.BAIL),
            move(2, ada, MoveRole.SET, kickflip, Outcome.BAIL),
        )
        val oldApp = GameState.derive(game(), moves, challengerBag = adaBag, opponentBag = null)
        val today = GameState.derive(game(PickRule.SETTERS_CHOICE), moves)
        assertEquals(PickStatus.DECLINED, oldApp.pickStatus)
        assertEquals(PickStatus.OFF, today.pickStatus)
        assertEquals(today.copy(game = oldApp.game, pickStatus = PickStatus.DECLINED), oldApp)
        assertNull(oldApp.pickedVariant)
    }

    @Test
    fun `before the opponent shares or moves, the game waits on them`() {
        val waiting = GameState.derive(game(), emptyList(), challengerBag = adaBag)
        assertEquals(PickStatus.AWAITING_BAG, waiting.pickStatus)
        assertNull(waiting.pickedVariant)
        assertFalse(waiting.pickActive)
    }

    @Test
    fun `a bag that came after the opponent's first move leaves setter's choice`() {
        val moves = listOf(
            move(0, ada, MoveRole.SET, treflip),
            move(1, bo, MoveRole.MATCH, treflip, Outcome.LANDED),
        )
        val late = boBag.copy(beforeFirstMove = false)
        val state = GameState.derive(game(), moves, challengerBag = adaBag, opponentBag = late)
        assertEquals(PickStatus.DECLINED, state.pickStatus)
        assertNull(state.pickedVariant)
        assertTrue(state.moves.none { it.flags.isNotEmpty() })
    }

    @Test
    fun `a set made before the bag arrived is flagged once it does`() {
        // The challenger did not wait for an acceptance; the bag came after
        // her set but before the opponent's first move.
        val pick = BothBags.pick(BothBags.pool(adaBag, boBag), "game-1", 0)!!
        val other = BothBags.pool(adaBag, boBag).variants.first { it != pick }
        val moves = listOf(move(0, ada, MoveRole.SET, other))
        val before = GameState.derive(game(), moves, challengerBag = adaBag)
        val after = GameState.derive(game(), moves, challengerBag = adaBag, opponentBag = boBag)
        assertTrue(before.moves.single().flags.isEmpty())
        assertEquals(setOf(MoveFlag.OFF_PICK), after.moves.single().flags)
        assertEquals(before.lettersByRider, after.lettersByRider)
        assertEquals(before.turn, after.turn)
    }

    @Test
    fun `nothing landed in common makes the mode unplayable`() {
        val a = BagSnapshot(ada, bagged(treflip))
        val b = BagSnapshot(bo, bagged(fakieFlip))
        val state = GameState.derive(game(), emptyList(), challengerBag = a, opponentBag = b)
        assertEquals(PickStatus.UNPLAYABLE, state.pickStatus)
        assertEquals(BothBags.Tier.NONE, state.pickPool?.tier)
        assertNull(state.pickedVariant)
    }

    @Test
    fun `a snapshot that is not the rider's own is ignored`() {
        val swapped = GameState.derive(game(), emptyList(), challengerBag = boBag, opponentBag = adaBag)
        assertNotEquals(PickStatus.ACTIVE, swapped.pickStatus)
    }

    @Test
    fun `a trick that comes up again says how many times`() {
        // One trick in common: every pick is the same one.
        val a = BagSnapshot(ada, bagged(kickflip))
        val b = BagSnapshot(bo, bagged(kickflip))
        val moves = listOf(
            move(0, ada, MoveRole.SET, kickflip),
            move(1, bo, MoveRole.MATCH, kickflip),
            move(2, ada, MoveRole.SET, kickflip),
            move(3, bo, MoveRole.MATCH, kickflip),
        )
        val state = GameState.derive(game(), moves, challengerBag = a, opponentBag = b)
        assertEquals(kickflip, state.pickedVariant)
        assertEquals(2, state.pickRepeatCount)
    }

    @Test
    fun `a pick seeded from the rider's own unsent move waits on the upload`() {
        val pick = BothBags.pick(BothBags.pool(adaBag, boBag), "game-1", 0)!!
        // Ada bails her set; bo sets next, seeded from ada's clip. On ada's
        // phone that hash is not known until her upload has run.
        val bailed = move(0, ada, MoveRole.SET, pick, Outcome.BAIL, clipHash = null, local = true)
        val waiting = GameState.derive(game(), listOf(bailed), challengerBag = adaBag, opponentBag = boBag)
        assertEquals(bo, waiting.turn)
        assertTrue(waiting.pickWaitingOnUpload)
        assertNull(waiting.pickedVariant)

        val uploaded = GameState.derive(
            game(),
            listOf(bailed.copy(clipHash = hash(0))),
            challengerBag = adaBag,
            opponentBag = boBag,
        )
        assertFalse(uploaded.pickWaitingOnUpload)
        assertEquals(BothBags.pick(BothBags.pool(adaBag, boBag), hash(0), 1), uploaded.pickedVariant)
    }

    @Test
    fun `an opponent set checked before the seed is known is not flagged, then is`() {
        val pool = BothBags.pool(adaBag, boBag)
        val pick0 = BothBags.pick(pool, "game-1", 0)!!
        val pick1 = BothBags.pick(pool, hash(0), 1)!!
        val off = pool.variants.first { it != pick1 }
        val bailed = move(0, ada, MoveRole.SET, pick0, Outcome.BAIL, clipHash = null, local = true)
        val boSet = move(1, bo, MoveRole.SET, off)
        val unknown = GameState.derive(game(), listOf(bailed, boSet), challengerBag = adaBag, opponentBag = boBag)
        assertTrue(unknown.moves[1].flags.isEmpty())
        assertNull(unknown.moves[1].pick)
        val known = GameState.derive(
            game(),
            listOf(bailed.copy(clipHash = hash(0)), boSet),
            challengerBag = adaBag,
            opponentBag = boBag,
        )
        assertEquals(setOf(MoveFlag.OFF_PICK), known.moves[1].flags)
        assertEquals(unknown.lettersByRider, known.lettersByRider)
    }

    // ---- the snapshot ----------------------------------------------------------

    private fun fact(variant: TrickVariantKey, at: Long, session: String, outcome: Outcome = Outcome.LANDED, source: String = "src-$at") =
        ClaimFact(
            claimId = "c-$at-${variant.trickId}",
            trickId = variant.trickId,
            contextId = variant.contextId,
            modifierIds = variant.modifierIds.reversed(),
            sessionId = session,
            evidence = ClaimEvidence("c-$at", source, at, session, outcome),
        )

    @Test
    fun `a snapshot is every landed variant, bagged first, then the most recently landed`() {
        val hour = 3_600_000L
        val facts = listOf(
            // Ollie: three distinct sessions, in the bag.
            fact(ollie, base, "s1"), fact(ollie, base + 2 * hour, "s2"), fact(ollie, base + 4 * hour, "s3"),
            // Kickflip: landed once, long ago.
            fact(kickflip, base - 100 * hour, "s0"),
            // Heelflip: landed once, recently.
            fact(heelflip, base + 10 * hour, "s4"),
            // Tre flip: only ever bailed. Not in the snapshot.
            fact(treflip, base + 11 * hour, "s4", Outcome.BAIL),
            // Modifiers given in any order are one variant.
            fact(v("kickflip", "flat", "fakie", "switch"), base + 12 * hour, "s5"),
        )
        val snapshot = BothBags.snapshotOf(Sport.SKATE, facts)
        assertEquals(
            listOf(
                BagEntry(ollie, true),
                BagEntry(v("kickflip", "flat", "fakie", "switch"), false),
                BagEntry(heelflip, false),
                BagEntry(kickflip, false),
            ),
            snapshot,
        )
        assertEquals(2, BothBags.snapshotOf(Sport.SKATE, facts, limit = 2).size)
    }
}
