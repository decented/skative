package dev.forgesworn.skative.core

import kotlinx.serialization.Serializable

/**
 * Which moves a game will take (decisions-v0.2 §19).
 *
 * :core's own vocabulary rather than :protocol's, as [Visibility] and
 * [Outcome] are: what a tag says is a matter for the wire, and the domain
 * maps onto it at the edge.
 */
@Serializable
enum class GameMode {
    /** Either kind of move: from the bag, or recorded on the spot. */
    ANY,

    /** Record-and-send only. A clip from the bag is not a move in this game. */
    LIVE,
}

/**
 * Who chooses each set's trick (decisions-v0.2 §19a).
 *
 * Proposed at challenge time and fixed for the game, like [GameMode].
 */
@Serializable
enum class PickRule {
    /** The setter chooses, as skaters play it. */
    SETTERS_CHOICE,

    /**
     * The app picks each set at random from what both riders have, seeded so
     * nobody can know the next trick until the move before it has been filmed
     * and sent ([BothBags]).
     */
    BOTH_BAGS,
}

/** Which half of the exchange a move is (§19). */
@Serializable
enum class MoveRole {
    SET,
    MATCH,
}

/** How a move was made (§19, added 2026-09-09). */
@Serializable
enum class MoveMode {
    /** Picked out of the bag: any number of tries the opponent never saw. */
    COLLECTION,

    /** One take, sent the moment recording stopped. */
    LIVE,
}

/**
 * The terms of a game of SKATE by post (decisions-v0.2 §19).
 *
 * Everything here comes off the kind 30587 that opened it and never changes.
 * Everything that *does* change -- whose turn, the letters, who won -- is
 * [GameState], derived from the moves.
 */
@Serializable
data class SkateGame(
    val id: String,
    /** Who sent the challenge. They set first; see [GameState.derive]. */
    val challengerPubkey: String,
    val opponentPubkey: String,
    val sport: Sport,
    /** The word being spelled. Its length is the losing condition. */
    val letters: String = DEFAULT_LETTERS,
    /** How many attempts a matcher gets at one set (§19's rule tag). */
    val tries: Int = 1,
    val mode: GameMode = GameMode.ANY,
    /** Seconds since the epoch, as the rumor that opened the game was created. */
    val createdAt: Long,
    /** Who picks the sets (§19a). */
    val pick: PickRule = PickRule.SETTERS_CHOICE,
) {
    /** The two riders, challenger first. */
    val riders: List<String> get() = listOf(challengerPubkey.lowercase(), opponentPubkey.lowercase())

    fun otherRider(pubkey: String): String =
        if (pubkey.equals(challengerPubkey, ignoreCase = true)) {
            opponentPubkey.lowercase()
        } else {
            challengerPubkey.lowercase()
        }

    companion object {
        const val DEFAULT_LETTERS: String = "SKATE"

        /** §19: "a reminder after seven days of silence". */
        const val REMINDER_DAYS: Int = 7

        /** §19: "a game idle for sixty days is abandoned, not lost". */
        const val ABANDONED_DAYS: Int = 60
    }
}

/**
 * One move: an ordinary claim, seen as part of a game (decisions-v0.2 §19).
 *
 * The claim is the move -- there is no separate record of what was done -- so
 * everything here except [role], [mode] and [index] is a copy of what the
 * claim says, taken at the moment the move was filed. The copy exists because
 * the opponent's moves are claims on *their* device: this side has the rumor
 * it was sent and nothing else.
 */
@Serializable
data class SkateMove(
    val gameId: String,
    /** Counting from zero, in the order the two riders made them. */
    val index: Int,
    /** The `30580:<rider>:<d>` coordinate the move's claim is known by. */
    val claimAddress: String,
    val riderPubkey: String,
    val role: MoveRole,
    val mode: MoveMode,
    val variant: TrickVariantKey,
    val outcome: Outcome,
    /** The rendered trick name, so the game view needs no catalogue for the opponent's sport. */
    val label: String,
    /**
     * The capture time of the move's **source video** (§3), which is what
     * §19's ordering evidence rests on.
     *
     * Null where the move came from a build or a file that did not say. A
     * missing time is not a flag: it is an absence of evidence, and treating
     * it as evidence of fabrication would put a warning on every clip whose
     * metadata a messaging app stripped.
     */
    val capturedAt: Long? = null,
    /** When the move was made: the claim's `claimedAt`, or the rumor's `created_at` in millis. */
    val createdAt: Long,
    /** The local claim, for a move this device made. Null for the opponent's. */
    val claimId: String? = null,
    /**
     * The claim's `x` tag: the SHA-256 of the encrypted clip blob, the one
     * hash both phones hold for a move (§19a's seed).
     *
     * The opponent's moves carry it as they arrive. The rider's own carry it
     * only once their upload has run; until then it is null, and a pick
     * seeded from this move waits ([GameState.pickWaitingOnUpload]).
     */
    val clipHash: String? = null,
)

/** What is wrong with a move, if anything (decisions-v0.2 §19). */
@Serializable
enum class MoveFlag {
    /**
     * It was not this rider's turn, or the move called itself the wrong half
     * of the exchange. Ignored: the game carries on as though it had not
     * arrived, and the move is still shown.
     */
    OUT_OF_TURN,

    /**
     * A match on a different trick variant is not a match (§19). Ignored for
     * the same reason and shown for the same reason.
     */
    WRONG_TRICK,

    /**
     * The move's source capture time predates the move it answers.
     *
     * **Shown, and counted.** §19 asks the app to say so plainly and not
     * oversell it: footage that existed before the challenge arrived is not
     * proof of anything by itself -- a phone's clock can be wrong, a file can
     * be re-encoded -- and a rule that silently voided moves on a timestamp
     * would make the app the referee, which §19 is explicit it is not.
     */
    OUT_OF_ORDER,

    /**
     * A clip from the bag in a game the challenger opened as live-only.
     *
     * Ignored, and refused before it is ever sent by the device that would
     * send it: this flag is for a move that arrives from a build that does
     * not know the rule.
     */
    NOT_LIVE,

    /**
     * A set on a trick other than the one the game picked (§19a).
     *
     * **Shown, and counted**, like [OUT_OF_ORDER]. An older Skative ignores
     * the pick rule and plays setter's choice, and a set it sends must count
     * the same on both phones or the two would derive different games -- the
     * one thing §19 forbids. So the pick is advice the app gives and the flag
     * is the record that it was not taken.
     */
    OFF_PICK,
}

/** Where a game stands on §19a's random pick. */
enum class PickStatus {
    /** Setter's choice: the game was never proposed as both-bags. */
    OFF,

    /** Proposed as both-bags; the opponent has neither shared their bag nor moved. */
    AWAITING_BAG,

    /**
     * Proposed as both-bags, but the opponent moved without having shared a
     * bag first -- an older Skative, which plays setter's choice. Setter's
     * choice for the game.
     */
    DECLINED,

    /** Both bags are in and the pool has something in it: every set is picked. */
    ACTIVE,

    /** Both bags are in and the two riders have nothing landed in common. */
    UNPLAYABLE,
}

/** One move with the game's reading of it. */
data class DerivedMove(
    val move: SkateMove,
    /** Whether the game took it into account. False for anything flagged out of turn or wrong. */
    val counted: Boolean,
    val flags: Set<MoveFlag> = emptySet(),
    /** The rider who took a letter for this move, if one did. */
    val letterTo: String? = null,
    /**
     * The index of the opponent's move that accepted this one (§19:
     * "answering a move with your own move accepts it"). Null while it is
     * still waiting.
     */
    val acceptedByIndex: Int? = null,
    /**
     * For a counted set in a both-bags game, the trick the game picked for it
     * (§19a). Null when the game is not picking, or the pick could not yet be
     * worked out on this phone.
     */
    val pick: TrickVariantKey? = null,
) {
    val accepted: Boolean get() = acceptedByIndex != null
}

/**
 * A game of SKATE, as the moves so far make it (decisions-v0.2 §19).
 *
 * Derived, never stored, for the reason "in the bag" is: the moves are the
 * facts and everything else is a reading of them, so two devices holding the
 * same moves reach the same game without either of them being the referee.
 * Nothing here writes anything.
 */
data class GameState(
    val game: SkateGame,
    val moves: List<DerivedMove>,
    /** Letters taken, by rider, lower-cased pubkey. */
    val lettersByRider: Map<String, Int>,
    /** Whose move it is. Null when the game is over. */
    val turn: String?,
    /** What that move has to be. Null when the game is over. */
    val turnRole: MoveRole?,
    /** The trick a match must answer, when one is owed. */
    val setVariant: TrickVariantKey? = null,
    /** Its rendered name, for the screen that has to say what is being asked for. */
    val setLabel: String? = null,
    /** How many of the game's [SkateGame.tries] the current matcher has already used. */
    val triesUsed: Int = 0,
    val finished: Boolean = false,
    val winner: String? = null,
    val loser: String? = null,
    /**
     * The last counted move nobody has answered yet.
     *
     * §19's acceptance rule read backwards: this is the move whose opponent
     * has not yet accepted it, which is exactly the move the next move will
     * accept and vouch for.
     */
    val pendingAcceptance: SkateMove? = null,
    /** Where the game stands on §19a's random pick. */
    val pickStatus: PickStatus = PickStatus.OFF,
    /** The pool the picks come from, when [pickStatus] is [PickStatus.ACTIVE] or [PickStatus.UNPLAYABLE]. */
    val pickPool: BothBags.Pool? = null,
    /**
     * The trick the next set has to be, when a set is owed and the game is
     * picking: "The trick is …".
     */
    val pickedVariant: TrickVariantKey? = null,
    /** How many earlier sets this game the same trick was picked for: 1 is "second time this game". */
    val pickRepeatCount: Int = 0,
    /**
     * The next pick seeds from this rider's own last move, whose clip hash is
     * not known here until the upload has run.
     */
    val pickWaitingOnUpload: Boolean = false,
) {
    /** The game is picking its sets (§19a). */
    val pickActive: Boolean get() = pickStatus == PickStatus.ACTIVE

    /** The index the next move will be filed under, as [GameState.derive]'s callers assign it. */
    val nextIndex: Int get() = moves.size

    fun lettersFor(pubkey: String): Int = lettersByRider[pubkey.lowercase()] ?: 0

    /** "S K _ _ _": the scoreboard, one rider's side of it. */
    fun scoreboardFor(pubkey: String): String =
        game.letters.mapIndexed { index, letter ->
            if (index < lettersFor(pubkey)) letter.toString() else "_"
        }.joinToString(" ")

    fun isTurnOf(pubkey: String): Boolean = turn?.equals(pubkey, ignoreCase = true) == true

    /** The last move by somebody other than [pubkey], for "show me another angle". */
    fun lastMoveBy(pubkey: String): SkateMove? =
        moves.lastOrNull { it.move.riderPubkey.equals(pubkey, ignoreCase = true) }?.move

    /**
     * The move a new move by [pubkey] would accept, and so vouch for (§19).
     *
     * Null when the pending move is the rider's own -- a rider does not vouch
     * for themselves -- or when there is nothing outstanding.
     */
    fun acceptedBy(pubkey: String): SkateMove? =
        pendingAcceptance?.takeIf { !it.riderPubkey.equals(pubkey, ignoreCase = true) }

    companion object {

        /**
         * The game as [movesInOrder] make it.
         *
         * The rules, as skaters play them and as §19 writes them down:
         *
         * - the **challenger sets first**. Somebody has to and there is no
         *   roll to win by post, and the challenger is the one who already
         *   chose a trick if the game came out of a clip;
         * - the setter lands a trick, and the matcher must land the *same
         *   trick variant* -- trick, context and modifiers as tagged. A match
         *   on anything else is not a match at all ([MoveFlag.WRONG_TRICK]),
         *   not a failed one: nobody takes a letter for filming the wrong
         *   trick;
         * - a matcher who does not land it takes a letter, unless the game
         *   allows more tries and they have one left;
         * - the setter who bails their own set passes the set over, and takes
         *   nothing: you cannot get a letter on your own trick;
         * - a landed match leaves the setter setting again, which is what
         *   makes a run of tricks possible;
         * - the whole word spelled and the game is over.
         *
         * Anything out of turn is ignored and shown ([MoveFlag.OUT_OF_TURN]),
         * because a game by post is a thing two phones with no signal both
         * write to, and the alternative -- letting a late arrival rewrite the
         * game -- is worse than showing it greyed with a reason.
         *
         * Moves are read in [SkateMove.index] order. The same move delivered
         * twice by two relays is one move -- they are deduplicated by the
         * claim they are -- and two *different* moves claiming one index is
         * the collision a game by post can genuinely produce: both phones are
         * offline, both make move 4, and both are right about what they knew.
         * The tie is broken the same way on both phones -- index, then the
         * claim's own coordinate, which is arbitrary and total -- and the
         * loser is shown as [MoveFlag.OUT_OF_TURN] rather than silently
         * dropped, because a move a rider actually filmed disappearing off
         * their own game with no explanation is the worse of the two
         * failures.
         *
         * No clock comes into it. [SkateMove.createdAt] is not the same
         * quantity on the two phones: a rider's own move carries the moment
         * they filed the claim, while the opponent's carries the moment their
         * outbox found signal and published the gift wrap, which for a game
         * played in a car park is hours or days later. Sorting on it made the
         * two phones grey out different moves and hand the turn to different
         * riders, and it handed the collision to whichever peer backdated
         * their wrap. [SkateMove.claimAddress] is
         * `30580:<lower-case rider>:<claim d>`, built identically on both
         * sides from the claim itself, so it is the one tie-break both phones
         * already agree on.
         */
        /**
         * Whether a move was filmed before the move it answers, asked at the
         * only granularity the two can honestly be compared at: the day.
         *
         * A move made on this phone knows the second the camera rolled. A move
         * that arrived over the wire knows only `performed`, a date, because a
         * Friends claim publishes the day and not the time (§4) -- so the two
         * phones playing the same game were comparing a real time against
         * midnight, in opposite directions. An honest same-day exchange came
         * up "filmed before the move it answers" on the phone whose own move
         * was the local one and clean on the other, which is precisely the
         * disagreement §19 says must not happen: both phones derive the same
         * game from the same moves or the app is the referee.
         *
         * So: same day is never out of order, whichever side is asking. The
         * flag only fires where a whole day separates them, which is all the
         * evidence there ever was on the wire.
         */
        private fun filmedBefore(move: Long, answered: Long, zone: java.time.ZoneId): Boolean =
            SessionGrouper.localDate(move, zone) < SessionGrouper.localDate(answered, zone)

        fun derive(
            game: SkateGame,
            movesInOrder: List<SkateMove>,
            zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
            challengerBag: BagSnapshot? = null,
            opponentBag: BagSnapshot? = null,
        ): GameState {
            val ordered = movesInOrder
                // The same claim twice is one move: two relays delivering the
                // same rumor must not play it twice.
                .distinctBy { it.claimAddress }
                .sortedWith(compareBy({ it.index }, { it.claimAddress }))
            // Which indexes have been spoken for, so a second move claiming a
            // taken one is flagged rather than dropped.
            val taken = mutableSetOf<Int>()

            val pickStatus = pickStatus(game, ordered, challengerBag, opponentBag)
            val pool = if (pickStatus == PickStatus.ACTIVE || pickStatus == PickStatus.UNPLAYABLE) {
                BothBags.pool(challengerBag!!, opponentBag!!)
            } else {
                null
            }
            val picking = pickStatus == PickStatus.ACTIVE
            // The last counted move, whose clip seeds the next pick.
            var lastCounted: SkateMove? = null
            // Every pick made so far, in order, for "third time this game".
            val picks = mutableListOf<TrickVariantKey>()

            var setter = game.challengerPubkey.lowercase()
            var matcher = game.opponentPubkey.lowercase()
            var awaiting = MoveRole.SET
            var currentSet: SkateMove? = null
            var triesUsed = 0
            var finished = false
            var loser: String? = null

            val letters = mutableMapOf(setter to 0, matcher to 0)
            val derived = mutableListOf<DerivedMove>()
            // The counted moves' positions in [derived], so acceptance can be
            // filled in afterwards: a move is accepted by the opponent's next
            // move, which is not known until that move has been read.
            val countedPositions = mutableListOf<Int>()

            for (move in ordered) {
                val rider = move.riderPubkey.lowercase()
                val flags = mutableSetOf<MoveFlag>()
                val expected = if (awaiting == MoveRole.SET) setter else matcher

                when {
                    finished -> flags += MoveFlag.OUT_OF_TURN
                    // Checked before the index is spoken for: a move by the
                    // wrong rider, or the wrong half, must not take a place
                    // from the move that was due there.
                    rider != expected -> flags += MoveFlag.OUT_OF_TURN
                    move.role != awaiting -> flags += MoveFlag.OUT_OF_TURN
                    // Somebody else's move already holds this place in the
                    // game. Both riders' phones pick the same winner.
                    !taken.add(move.index) -> flags += MoveFlag.OUT_OF_TURN
                    game.mode == GameMode.LIVE && move.mode != MoveMode.LIVE -> flags += MoveFlag.NOT_LIVE
                    awaiting == MoveRole.MATCH && currentSet?.variant != move.variant ->
                        flags += MoveFlag.WRONG_TRICK
                }

                if (flags.isNotEmpty()) {
                    derived += DerivedMove(move = move, counted = false, flags = flags)
                    continue
                }

                // Ordering is evidence, and only evidence (§19). The move it
                // answers is the last counted move *by the other rider*: with
                // tries above one a rider's previous attempt is their own, and
                // a move does not answer itself. If this one was filmed before
                // the move it answers was, the app says so on it and counts it
                // anyway.
                val answers = countedPositions
                    .asReversed()
                    .map { derived[it].move }
                    .firstOrNull { !it.riderPubkey.equals(rider, ignoreCase = true) }
                val out = answers?.capturedAt != null && move.capturedAt != null &&
                    filmedBefore(move.capturedAt, answers.capturedAt, zone)
                if (out) flags += MoveFlag.OUT_OF_ORDER

                // The pick (§19a), advisory: a set on another trick is
                // flagged and counted, so an older build that never heard of
                // the rule derives the same letters as this one.
                var pick: TrickVariantKey? = null
                if (picking && move.role == MoveRole.SET) {
                    pick = seedFor(game, lastCounted)?.let { BothBags.pick(pool!!, it, move.index) }
                    if (pick != null) {
                        picks += pick
                        if (pick != move.variant) flags += MoveFlag.OFF_PICK
                    }
                }

                var letterTo: String? = null
                if (move.role == MoveRole.SET) {
                    if (move.outcome == Outcome.LANDED) {
                        currentSet = move
                        awaiting = MoveRole.MATCH
                        triesUsed = 0
                    } else {
                        // The set passes over. Nobody takes a letter for
                        // missing their own set.
                        val wasSetter = setter
                        setter = matcher
                        matcher = wasSetter
                        currentSet = null
                        awaiting = MoveRole.SET
                        triesUsed = 0
                    }
                } else {
                    if (move.outcome == Outcome.LANDED) {
                        currentSet = null
                        awaiting = MoveRole.SET
                        triesUsed = 0
                    } else {
                        triesUsed += 1
                        if (triesUsed >= game.tries) {
                            val taken = (letters[matcher] ?: 0) + 1
                            letters[matcher] = taken
                            letterTo = matcher
                            currentSet = null
                            awaiting = MoveRole.SET
                            triesUsed = 0
                            if (taken >= game.letters.length) {
                                finished = true
                                loser = matcher
                            }
                        }
                    }
                }

                countedPositions += derived.size
                derived += DerivedMove(move = move, counted = true, flags = flags, letterTo = letterTo, pick = pick)
                lastCounted = move
            }

            // Acceptance, filled in once the whole sequence is known: a
            // counted move is accepted by the next counted move made by the
            // other rider (§19). A rider answering their own move -- which
            // happens with tries above one -- accepts nothing.
            countedPositions.forEachIndexed { position, index ->
                val mine = derived[index].move
                val accepting = countedPositions
                    .drop(position + 1)
                    .map { derived[it].move }
                    .firstOrNull { !it.riderPubkey.equals(mine.riderPubkey, ignoreCase = true) }
                if (accepting != null) derived[index] = derived[index].copy(acceptedByIndex = accepting.index)
            }

            val pending = countedPositions.lastOrNull()
                ?.let { derived[it] }
                ?.takeIf { !it.accepted }
                ?.move

            // The next set's pick, when one is owed.
            val owesPick = picking && !finished && awaiting == MoveRole.SET
            val nextSeed = if (owesPick) seedFor(game, lastCounted) else null
            val nextPick = nextSeed?.let { BothBags.pick(pool!!, it, derived.size) }

            return GameState(
                game = game,
                moves = derived,
                lettersByRider = letters.toMap(),
                turn = if (finished) null else if (awaiting == MoveRole.SET) setter else matcher,
                turnRole = if (finished) null else awaiting,
                setVariant = currentSet?.variant,
                setLabel = currentSet?.label,
                triesUsed = triesUsed,
                finished = finished,
                winner = loser?.let { game.otherRider(it) },
                loser = loser,
                pendingAcceptance = pending,
                pickStatus = pickStatus,
                pickPool = pool,
                pickedVariant = nextPick,
                pickRepeatCount = nextPick?.let { p -> picks.count { it == p } } ?: 0,
                pickWaitingOnUpload = owesPick && nextSeed == null,
            )
        }

        /**
         * The seed for the set after [previous] (§19a): the game id for the
         * first set, and otherwise the clip hash of the last counted move --
         * which nobody knows until that move has been filmed and sent. Null
         * when the hash is not known on this phone yet.
         */
        private fun seedFor(game: SkateGame, previous: SkateMove?): String? =
            if (previous == null) game.id else previous.clipHash?.lowercase()

        /**
         * Whether the game is picking (§19a, plan item 6).
         *
         * Both snapshots must be in, each must be its rider's, and the
         * opponent's must count as having come before their first move. A
         * game whose opponent moved without one is played by an older
         * Skative, which plays setter's choice, and this phone plays the same
         * game it does. Until the opponent does either, the game is waiting
         * on them.
         */
        private fun pickStatus(
            game: SkateGame,
            moves: List<SkateMove>,
            challengerBag: BagSnapshot?,
            opponentBag: BagSnapshot?,
        ): PickStatus {
            if (game.pick != PickRule.BOTH_BAGS) return PickStatus.OFF
            val challenger = challengerBag?.takeIf { it.ownerPubkey.equals(game.challengerPubkey, ignoreCase = true) }
            val opponent = opponentBag?.takeIf { it.ownerPubkey.equals(game.opponentPubkey, ignoreCase = true) }
            if (challenger != null && opponent != null && opponent.beforeFirstMove) {
                return if (BothBags.pool(challenger, opponent).isEmpty) PickStatus.UNPLAYABLE else PickStatus.ACTIVE
            }
            val opponentMoved = moves.any { it.riderPubkey.equals(game.opponentPubkey, ignoreCase = true) }
            return if (opponentMoved || opponent != null) PickStatus.DECLINED else PickStatus.AWAITING_BAG
        }
    }
}

/**
 * Whether a game has gone quiet, and how quiet (decisions-v0.2 §19: "a
 * reminder after seven days of silence; a game idle for sixty days is
 * abandoned, not lost").
 *
 * Derived at read rather than stored and swept, for [GameState]'s reason: the
 * facts are the moves and their times, and a stored "abandoned" flag is a
 * second copy that can disagree with them -- and would need a worker running
 * on a phone that may not be switched on for a month to stay right.
 */
object GameSilence {

    /** How long a game has been waiting, in whole days. */
    fun idleDays(lastActivityMillis: Long, nowMillis: Long): Int {
        val elapsed = nowMillis - lastActivityMillis
        return if (elapsed <= 0) 0 else (elapsed / DAY_MILLIS).toInt()
    }

    /** Seven days of silence: the game is worth a nudge. */
    fun needsReminder(lastActivityMillis: Long, nowMillis: Long): Boolean =
        idleDays(lastActivityMillis, nowMillis) >= SkateGame.REMINDER_DAYS &&
            !isAbandoned(lastActivityMillis, nowMillis)

    /**
     * Sixty days: the game is abandoned.
     *
     * Abandoned, **not lost**: nothing is deleted and nothing is refused. The
     * word is a heading in the games list, and a move that arrives on day
     * ninety picks the game straight back up.
     */
    fun isAbandoned(lastActivityMillis: Long, nowMillis: Long): Boolean =
        idleDays(lastActivityMillis, nowMillis) >= SkateGame.ABANDONED_DAYS

    private const val DAY_MILLIS: Long = 24L * 60 * 60 * 1000
}
