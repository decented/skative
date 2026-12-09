package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.BagEntry
import dev.forgesworn.skative.core.BagSnapshot
import dev.forgesworn.skative.core.BothBags
import dev.forgesworn.skative.core.GameMode
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.PickRule
import dev.forgesworn.skative.core.PickStatus
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.core.SkateMove
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.DeletedGameEntity
import dev.forgesworn.skative.data.db.GameAngleRequestEntity
import dev.forgesworn.skative.data.db.GameBagEntity
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.AngleRequest
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.GameBag
import dev.forgesworn.skative.protocol.GameLeft
import dev.forgesworn.skative.protocol.SkateGameMode
import dev.forgesworn.skative.protocol.SkatePickRule
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.UnsignedEvent
import androidx.room.withTransaction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID
import dev.forgesworn.skative.protocol.SkateGame as WireGame
import dev.forgesworn.skative.protocol.SkateMove as WireMove

/** A game and the state its moves make, ready for a list row or a screen. */
data class GameWithState(
    val game: SkateGame,
    val state: GameState,
    /** True when the rider signed the challenge, whichever side they are on now. */
    val mine: Boolean,
    /** The last thing that happened, in millis: a move, or the challenge itself. */
    val lastActivityAt: Long,
    /**
     * The pubkey that left the game, or null (§40).
     *
     * Never set by this device leaving -- that deletes the row -- only by the
     * opponent's forfeit arriving. Read this before [state]'s own `finished`
     * wherever a turn or a badge is worked out: a game left this way is over
     * even though nothing about its letters says so.
     */
    val leftByPubkey: String? = null,
    /**
     * The two snapshots a both-bags game is picked from (§19a), each only
     * once this device holds it. The opponent's says whether it counts as
     * shared before their first move.
     */
    val challengerBag: BagSnapshot? = null,
    val opponentBag: BagSnapshot? = null,
) {
    val id: String get() = game.id

    /** Over, whether because the letters say so or because somebody left. */
    val over: Boolean get() = state.finished || leftByPubkey != null
}

/**
 * The three things a game of SKATE can receive off the wire (§19).
 *
 * An interface so [FeedSync] can hand a rumor over without depending on the
 * whole repository, and so a test of the inbox can watch what it was handed
 * without a database behind it.
 */
interface GameInbox {
    /** A challenge, kind 30587. */
    suspend fun onChallenge(rumor: UnsignedEvent, sender: String, createdAt: Long)

    /** A move: an ordinary claim carrying §19's four tags. */
    suspend fun onMove(claim: SkativeClaim, move: WireMove.Move, sender: String, createdAt: Long)

    /** "Show me another angle", kind 30588. */
    suspend fun onAngleRequest(rumor: UnsignedEvent, sender: String, createdAt: Long)

    /** "Left the game", kind 30589 (§40). */
    suspend fun onGameLeft(rumor: UnsignedEvent, sender: String, createdAt: Long)

    /** "Accept and share": the opponent's bag snapshot, kind 30592 (§19a). */
    suspend fun onGameBag(rumor: UnsignedEvent, sender: String, createdAt: Long)
}

/**
 * The game of SKATE by post: everything that reads or writes a game
 * (decisions-v0.2 §19).
 *
 * Three things about the shape are deliberate.
 *
 * **Nothing here decides a game.** Whose turn it is and who won come from
 * [GameState.derive], which is pure and lives in :core; this class only puts
 * rows in front of it and queues what has to go out. A repository that
 * *decided* would be a referee, and §19 does not have one -- both phones
 * derive the same game from the same moves or the disagreement is visible.
 *
 * **A move is made in two halves, and the local half lands first.** The claim
 * is the rider's own and is saved by the ordinary scrapbook path; this adds
 * the row that says it was a move and queues the rumor to the opponent. If
 * the queue never drains, the rider still has their clip, in their bag,
 * tagged with the trick they did -- which is what a move is anyway.
 *
 * **Accepting is not a button.** §19 gives the opponent's last move its
 * watched-video vouch in the same breath as answering it, so [makeMove]
 * queues that vouch and marks the move vouched. There is nothing else to
 * press, and a rider who does not want to accept a move simply does not move.
 */
class GamesRepository(
    private val db: SkativeDatabase,
    private val scrapbook: ScrapbookRepository,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    private val now: () -> Long = System::currentTimeMillis,
    /** The rider's in-the-bag rule, for the snapshot a both-bags game shares (§19a). */
    private val progression: suspend () -> ProgressionSettings = { ProgressionSettings() },
) : GameInbox {

    // ---- reading -----------------------------------------------------------

    /** Every game this device knows, newest activity first. */
    fun observeGames(): Flow<List<GameWithState>> =
        combine(
            db.gameDao().observeAll(),
            db.gameMoveDao().observeAll(),
            db.gameBagDao().observeAll(),
        ) { games, moves, bags ->
            val byGame = moves.groupBy { it.gameId }
            val bagsByGame = bags.groupBy { it.gameId }
            games
                .map { row -> row.withState(byGame[row.id].orEmpty(), bagsByGame[row.id].orEmpty()) }
                .sortedByDescending { it.lastActivityAt }
        }

    fun observeGame(gameId: String): Flow<GameWithState?> =
        combine(
            db.gameDao().observeOne(gameId),
            db.gameMoveDao().observeForGame(gameId),
            db.gameBagDao().observeForGame(gameId),
        ) { row, moves, bags -> row?.withState(moves, bags) }

    /** The asks outstanding on this game, so a move can say it has been questioned. */
    fun observeAngleRequests(gameId: String): Flow<List<GameAngleRequestEntity>> =
        db.gameAngleRequestDao().observeForGame(gameId)

    /** The game a claim is a move in, for the player's overlay and the clip sheet (§19). */
    fun observeMoveForClaim(claimId: String): Flow<GameMoveEntity?> =
        db.gameMoveDao().observeByClaim(claimId)

    suspend fun game(gameId: String): GameWithState? {
        val row = db.gameDao().byId(gameId) ?: return null
        return row.withState(db.gameMoveDao().forGame(gameId), db.gameBagDao().forGame(gameId))
    }

    /** The rider this device is playing as, lower-cased; empty when logged out. */
    fun me(): String = signers.activePubkey.value.orEmpty().lowercase()

    // ---- starting a game ---------------------------------------------------

    /**
     * Opens a game against [opponentPubkey] and queues the challenge.
     *
     * The id is minted here and the row written before anything is queued, for
     * the reason a clip offer's is: the screen has to be able to say "this game
     * exists" the moment the rider taps, and a Retry a second later must not
     * open a second game.
     */
    suspend fun startGame(
        opponentPubkey: String,
        sport: Sport,
        // Null is the sport's own word -- SKATE, SCOOT, BIKE (§19b) -- never
        // a constant: a scooter rider's game is not "a game of SKATE".
        letters: String? = null,
        tries: Int = 1,
        mode: GameMode = GameMode.ANY,
        note: String = "",
        pick: PickRule = PickRule.SETTERS_CHOICE,
    ): String {
        val me = signers.requirePubkey().lowercase()
        val id = UUID.randomUUID().toString()
        val createdAt = now()
        // The challenger's snapshot rides on the challenge (§19a), so it is
        // written before the challenge is queued: the job reads it from here,
        // and what is kept is exactly what the opponent will read.
        val bag = if (pick == PickRule.BOTH_BAGS) GameBags.encode(GameBags.asSent(mySnapshot(sport))) else null
        db.withTransaction {
            if (bag != null) {
                db.gameBagDao().upsert(
                    GameBagEntity(
                        gameId = id,
                        ownerPubkey = me,
                        variantsJson = bag,
                        createdAt = createdAt / 1000,
                        receivedAt = createdAt,
                        beforeFirstMove = true,
                    ),
                )
            }
            db.gameDao().upsert(
                GameEntity(
                    id = id,
                    challengerPubkey = me,
                    opponentPubkey = opponentPubkey.lowercase(),
                    sport = sport.id,
                    letters = letters?.takeIf { it.isNotBlank() } ?: GameWords.forSport(sport),
                    tries = tries.coerceAtLeast(1),
                    mode = mode.wire().tagValue,
                    note = note,
                    createdAt = createdAt / 1000,
                    receivedAt = createdAt,
                    mine = true,
                    pick = pick.wire().tagValue,
                ),
            )
            publisher.publishGame(id)
        }
        return id
    }

    /** The rider's own snapshot in [sport]: every variant they have landed, bagged first (§19a). */
    suspend fun mySnapshot(sport: Sport): List<BagEntry> =
        BothBags.snapshotOf(sport, scrapbook.observeClaims(sport).first().map { it.toFact() }, progression())

    /**
     * What the pool would be if the rider accepted [game] and shared their
     * bag: for the opponent's accept button, which is disabled with a reason
     * when the two have nothing landed in common (§19a plan, item 4). Null
     * when there is nothing to accept.
     */
    suspend fun previewShare(game: GameWithState): BothBags.Pool? {
        val me = me()
        if (refuseShare(game, me) != null) return null
        val challenger = game.challengerBag ?: return null
        val mine = BagSnapshot(me, GameBags.toCore(game.game.sport, GameBags.asSent(mySnapshot(game.game.sport))))
        return BothBags.pool(challenger, mine)
    }

    /** Why the rider cannot accept and share their bag for this game. Null means they can. */
    fun refuseShare(game: GameWithState, me: String): String? = when {
        game.game.pick != PickRule.BOTH_BAGS -> "This game is setter's choice."
        game.over -> "That game is over."
        !game.game.opponentPubkey.equals(me, ignoreCase = true) -> "Only the rider who was challenged shares a bag."
        game.opponentBag != null -> "You have already shared your bag for this game."
        game.state.moves.any { it.move.riderPubkey.equals(me, ignoreCase = true) } ->
            "You have already moved in this game."
        game.challengerBag == null -> "The challenge came without a bag."
        else -> null
    }

    /**
     * "Accept and share" (§19a): keeps the rider's snapshot for this game and
     * queues it to the challenger as kind 30592.
     *
     * The rumor's time is fixed now and kept on the row, so a retry is the
     * same rumor -- and it is what the challenger's phone compares against
     * the rider's first move to decide the bag came first (it always does
     * here: the rider cannot move in a both-bags game before this).
     */
    suspend fun shareBag(gameId: String) {
        val me = signers.requirePubkey().lowercase()
        val current = game(gameId) ?: throw IllegalStateException("That game is gone.")
        refuseShare(current, me)?.let { throw IllegalStateException(it) }
        val mine = GameBags.asSent(mySnapshot(current.game.sport))
        val pool = BothBags.pool(
            current.challengerBag!!,
            BagSnapshot(me, GameBags.toCore(current.game.sport, mine)),
        )
        if (pool.isEmpty) throw IllegalStateException("You two have nothing landed in common yet.")
        val at = now()
        // The row and its job together or not at all (review P2-1): a row
        // with no job reads as shared here and never reaches the challenger.
        db.withTransaction {
            db.gameBagDao().upsert(
                GameBagEntity(
                    gameId = gameId,
                    ownerPubkey = me,
                    variantsJson = GameBags.encode(mine),
                    createdAt = at / 1000,
                    receivedAt = at,
                    beforeFirstMove = true,
                ),
            )
            publisher.publishGameBag(gameId)
        }
    }

    /**
     * Opens a game whose first move is a clip the rider already has (§19's
     * "Set this as a SKATE challenge").
     *
     * The word is the clip's sport's own (§19b) unless [letters] says otherwise.
     *
     * The clip becomes move 0 with `mode` = `collection`, which is honest: it
     * came out of the bag, and the opponent's screen says so. The sport is the
     * clip's, not a choice -- a game is played in one sport and the set has
     * already decided which.
     */
    suspend fun startGameFromClip(
        opponentPubkey: String,
        claimId: String,
        letters: String? = null,
        tries: Int = 1,
        note: String = "",
    ): String {
        val detail = scrapbook.claim(claimId) ?: throw IllegalStateException("That clip is gone.")
        val gameId = startGame(
            opponentPubkey = opponentPubkey,
            sport = detail.claim.sport,
            letters = letters,
            tries = tries,
            // Never live-only: the set is already a clip out of the bag, and a
            // game whose own first move breaks its rule is not a rule.
            mode = GameMode.ANY,
            note = note,
        )
        makeMove(gameId, claimId, MoveMode.COLLECTION)
        return gameId
    }

    // ---- making a move -----------------------------------------------------

    /** Why a claim cannot be this game's next move. Null means it can. */
    fun refuseMove(state: GameState, variant: TrickVariantKey, mode: MoveMode, me: String): String? = when {
        state.finished -> "That game is over."
        !state.isTurnOf(me) -> "It is not your move."
        state.game.mode == GameMode.LIVE && mode != MoveMode.LIVE ->
            "This game is live only — record the move rather than picking one."
        state.turnRole == MoveRole.MATCH && state.setVariant != variant ->
            "You have to match ${state.setLabel ?: "the trick that was set"}."
        // §19a: the opponent accepts and shares before playing. The
        // challenger may set without waiting -- an older Skative never
        // shares, and it is the challenger's move first.
        state.pickStatus == PickStatus.AWAITING_BAG && state.game.opponentPubkey.equals(me, ignoreCase = true) ->
            "Accept and share your bag first, or leave the game."
        // A set whose seed never came -- the other rider's move carried no
        // clip hash, so another client sent it -- is setter's choice: no
        // pick, so nothing to refuse (review P3-5).
        state.pickActive && state.turnRole == MoveRole.SET && state.pickedVariant != null &&
            state.pickedVariant != variant -> "The game picked a different trick."
        else -> null
    }

    /**
     * Files an existing claim of the rider's own as the game's next move.
     *
     * Returns the move's index. Throws with something a rider can read when the
     * move is not allowed -- the screen only offers legal moves, so reaching
     * this is a race with the opponent's move arriving, and saying so is
     * better than filing a move the opponent's device will ignore.
     */
    suspend fun makeMove(gameId: String, claimId: String, mode: MoveMode): Int {
        val current = game(gameId) ?: throw IllegalStateException("That game is gone.")
        val detail = scrapbook.claim(claimId) ?: throw IllegalStateException("That clip is gone.")
        val claim = detail.claim
        val me = signers.requirePubkey().lowercase()

        refuseMove(current.state, claim.variantKey, mode, me)?.let { throw IllegalStateException(it) }

        val index = current.state.moves.size
        val role = current.state.turnRole ?: MoveRole.SET
        val address = "${SkativeClaim.KIND}:$me:${claim.id}"

        // What this move accepts, worked out before the row is written: after
        // it, the pending move is this one.
        val accepts = current.state.acceptedBy(me)

        db.gameMoveDao().upsert(
            GameMoveEntity(
                gameId = gameId,
                claimAddress = address,
                moveIndex = index,
                riderPubkey = me,
                role = role.wire().tagValue,
                mode = mode.wire().tagValue,
                sport = claim.sport.id,
                trickId = claim.trickId,
                contextId = claim.contextId,
                modifierIds = claim.modifierIds.sorted().joinToString(","),
                label = claim.label,
                outcome = ClaimMapping.wireOutcome(claim.outcome).tagValue,
                capturedAt = detail.source?.capturedAt ?: claim.performedAt,
                createdAt = claim.claimedAt,
                claimId = claim.id,
                vouched = false,
            ),
        )

        publisher.publishGameMove(gameId = gameId, claimId = claim.id, moveIndex = index)

        // §19: answering a move accepts it, and issues the watched-video vouch
        // in the same breath. Queued rather than published inline, because a
        // move is often made in a car park with no signal.
        accepts?.let { accepted -> vouchFor(gameId, accepted) }
        return index
    }

    /**
     * The watched-video vouch §19 gives away with an answering move.
     *
     * Bound to the hash of the claim the **opponent actually made**, read off
     * the remote copy this device was sent: the rider is saying they watched
     * that video, and a hash worked out from anything else would have them
     * vouching for a claim they never saw. A move with no stored copy -- which
     * cannot happen for a move that has been answered, and is survivable if it
     * somehow does -- is left unvouched rather than vouched for nothing.
     *
     * Once, and only once: the vouched flag is set beside the queue entry, so
     * the same move answered again after a retry does not collect a second.
     */
    private suspend fun vouchFor(gameId: String, accepted: SkateMove) {
        val stored = db.gameMoveDao().forGame(gameId)
            .firstOrNull { it.claimAddress == accepted.claimAddress } ?: return
        if (stored.vouched) return
        val hash = stored.contentHash
            ?: db.remoteClaimDao().byAddress(accepted.claimAddress)?.contentHash
            ?: return
        publisher.vouch(
            claimAddress = accepted.claimAddress,
            claimantPubkey = accepted.riderPubkey,
            claimContentHash = hash,
            method = dev.forgesworn.skative.protocol.VouchMethod.WATCHED_VIDEO,
            clean = false,
            // Gift-wrapped, which [PublishGate.wrapVouch] now decides: the
            // claim it names is a Friends-tier move in a private game, and a
            // public attestation would publish both the existence of the clip
            // and the fact that these two are playing.
        )
        db.gameMoveDao().markVouched(gameId, accepted.claimAddress)
    }

    /** "Show me another angle" on one of the opponent's moves (§19). */
    suspend fun askForAngle(gameId: String, moveIndex: Int, note: String = "") {
        val me = signers.requirePubkey().lowercase()
        db.gameAngleRequestDao().upsert(
            GameAngleRequestEntity(
                gameId = gameId,
                moveIndex = moveIndex,
                askerPubkey = me,
                note = note,
                createdAt = now() / 1000,
            ),
        )
        publisher.publishAngleRequest(gameId, moveIndex, note)
    }

    /** Takes a finished or unwanted game out of the list. Sends nothing (§19 has no forfeit). */
    suspend fun hide(gameId: String) = db.gameDao().setHidden(gameId, true)

    /** How many clips [delete] kept and dropped, for the confirmation to say plainly. */
    data class GameDeleteSummary(val ownMovesKept: Int, val opponentMovesRemoved: Int)

    /**
     * Deletes a game outright, not only hides it (§40).
     *
     * Removes the game, its moves and the opponent's cached move videos from
     * this phone -- their content keys live only in those `remote_claims`
     * rows, so removing the row is what makes the clip gone here. The
     * rider's **own** move clips are never touched: a move is always filed
     * from an existing claim ([makeMove] requires one), so every one of them
     * is already a claim sitting in the Bag, and deleting the game leaves it
     * exactly where it was.
     *
     * If the game is not already over, queues one gift-wrapped "left the
     * game" forfeit to the opponent, and queues a BUD-02 delete of the
     * Blossom blobs the rider's own moves uploaded -- but only the ones this
     * game put there alone. A move's claim the rider also published
     * independently (Friends or Public), or replayed as a move in a second
     * game, keeps its blob (review 2026-09-23, P1-2): deleting a game must
     * never silently take down a share -- or another game -- the rider never
     * asked to withdraw.
     *
     * A tombstone in `deleted_games` is written last, after every other row
     * is gone (review 2026-09-23, P1-1): `FeedSync` re-fetches the last 200
     * gift wraps on every start with no `since`, so without one a relay
     * re-delivering the challenge -- or a move already answered -- brought
     * the game straight back, moves and all.
     */
    suspend fun delete(gameId: String): GameDeleteSummary {
        val row = db.gameDao().byId(gameId) ?: return GameDeleteSummary(0, 0)
        val moves = db.gameMoveDao().forGame(gameId)
        val me = signers.requirePubkey().lowercase()
        val withState = row.withState(moves, db.gameBagDao().forGame(gameId))

        val ownClaimIds = moves
            .filter { it.riderPubkey.equals(me, ignoreCase = true) }
            .mapNotNull { it.claimId }
            .distinct()
        val opponentAddresses = moves
            .filter { !it.riderPubkey.equals(me, ignoreCase = true) }
            .map { it.claimAddress }
            .distinct()

        val opponent = if (!withState.over) withState.game.otherRider(me) else null

        // A claim the rider replayed as a move in a second, still-running
        // game keeps its blob and its ClaimPublication row untouched.
        val stillNeeded = if (ownClaimIds.isEmpty()) {
            emptySet()
        } else {
            db.gameMoveDao().claimIdsUsedElsewhere(ownClaimIds, gameId).toSet()
        }
        val blobs = ownClaimIds.filterNot { it in stillNeeded }.flatMap { claimId ->
            val published = db.claimPublicationDao().byId(claimId) ?: return@flatMap emptyList()
            if (published.visibility != Visibility.PRIVATE.name) return@flatMap emptyList()
            // Cleared here, not only asked of the server: a row left
            // pointing at a hash Blossom no longer has is a hash
            // PublishGate.reusableBlob would hand straight back out on the
            // next Friends share or game move made from this same claim.
            db.claimPublicationDao().setBlob(claimId, null, null, null, null, null)
            UnpublishPlan.allBlobs(published)
        }
        // A move made from a Public claim kept its encrypted blob on its own
        // row (review 0.5.2, H2). That blob is this move's alone -- no share
        // and no other game reuses it -- so it always goes with the game.
        val moveBlobs = moves
            .filter { it.riderPubkey.equals(me, ignoreCase = true) && it.blobSha256 != null }
            .flatMap { move ->
                listOfNotNull(
                    move.blobSha256?.lowercase()?.let { UnpublishPlan.BlobTarget(it, UnpublishPlan.blobServer(move.blobServer, move.blobUrl)) },
                    move.stickerUrl?.let(BlossomAuth::hashFromUrl)
                        ?.let { UnpublishPlan.BlobTarget(it, UnpublishPlan.blobServer(move.stickerServer, move.stickerUrl)) },
                )
            }
        publisher.deleteGame(gameId, opponent, (blobs + moveBlobs).distinctBy { it.hash })

        // Only a remote_claims row that is still, right now, a move of this
        // game: the same row is what the general Friends feed reads, so a
        // friend who has since re-shared that claim plainly -- or moved it
        // into a different game -- must not have it taken out from under
        // them just because this game is going.
        val removable = stillCurrentMoveAddresses(opponentAddresses, gameId)
        db.remoteClaimDao().deleteByAddresses(removable)
        db.gameAngleRequestDao().deleteForGame(gameId)
        db.gameBagDao().deleteForGame(gameId)
        db.gameMoveDao().deleteForGame(gameId)
        db.gameDao().delete(gameId)
        db.deletedGameDao().upsert(DeletedGameEntity(gameId, now()))

        return GameDeleteSummary(ownMovesKept = ownClaimIds.size, opponentMovesRemoved = removable.size)
    }

    /**
     * Of [addresses], the ones whose `remote_claims` row is still, right
     * now, a move of [gameId] (review 2026-09-23, P2).
     *
     * Every Friends-tier claim from a friend lands in `remote_claims`
     * through the one generic path (`FeedSync.onWrappedClaim`) whether or
     * not it carries §19's move tags, and a move's row is exactly the row
     * the Friends feed reads too. So the row itself is re-read, not assumed:
     * if its stored rumor no longer parses as a move of *this* game --
     * because the friend has since shared the same claim plainly, or it was
     * overwritten by a move in a different game -- it is not this game's to
     * take away.
     */
    private suspend fun stillCurrentMoveAddresses(addresses: List<String>, gameId: String): List<String> =
        addresses.filter { address ->
            val row = db.remoteClaimDao().byAddress(address) ?: return@filter false
            val json = runCatching { Json.parseToJsonElement(row.eventJson).jsonObject }.getOrNull()
                ?: return@filter false
            val (rumor, _) = runCatching { UnsignedEvent.rumorFromJson(json) }.getOrNull() ?: return@filter false
            WireMove.parse(rumor)?.gameId == gameId
        }

    /**
     * "Left the game" (kind 30589, §40): the opponent deleted their copy of
     * a still-running game.
     *
     * Marks the row rather than deleting it -- this rider's own copy, moves
     * and clips are theirs regardless of what the opponent did with theirs,
     * and the game screen has something to show: "Sam left the game."
     * Refused unless the sender is this game's other rider, for
     * [onChallenge]'s reason: a wrap can be addressed by anyone to anyone.
     */
    override suspend fun onGameLeft(rumor: UnsignedEvent, sender: String, createdAt: Long) {
        val left = GameLeft.parse(rumor) ?: return
        val row = db.gameDao().byId(left.gameId) ?: return
        val from = sender.lowercase()
        if (from != row.challengerPubkey.lowercase() && from != row.opponentPubkey.lowercase()) return
        db.gameDao().markLeft(left.gameId, from)
    }

    // ---- what arrives ------------------------------------------------------

    /**
     * A challenge, gift-wrapped from a friend (kind 30587).
     *
     * The checks are [FeedSync.onClipOffer]'s, for the same reasons: anyone can
     * address a gift wrap to anyone, so the friend list is the only filter that
     * means anything, and a challenge addressed to somebody else is not this
     * rider's game to play. A game this device already knows is left alone --
     * a relay re-delivering the challenge must not reset the terms out from
     * under moves that have already been played against them.
     */
    override suspend fun onChallenge(rumor: UnsignedEvent, sender: String, createdAt: Long) {
        ingestGame(rumor, sender, createdAt)
    }

    override suspend fun onMove(claim: SkativeClaim, move: WireMove.Move, sender: String, createdAt: Long) {
        ingestMove(claim, move, sender, createdAt)
    }

    override suspend fun onAngleRequest(rumor: UnsignedEvent, sender: String, createdAt: Long) {
        ingestAngleRequest(rumor, sender, createdAt)
    }

    override suspend fun onGameBag(rumor: UnsignedEvent, sender: String, createdAt: Long) {
        ingestGameBag(rumor, sender, createdAt)
    }

    suspend fun ingestGame(rumor: UnsignedEvent, sender: String, createdAt: Long): Boolean {
        val wire = WireGame.parse(rumor) ?: return false
        val me = me()
        if (!wire.opponentPubkey.equals(me, ignoreCase = true)) return false
        if (sender.equals(me, ignoreCase = true)) return false
        if (Sport.fromIdOrNull(wire.sport) == null) return false
        if (db.gameDao().byId(wire.id) != null) return false
        // A deleted game stays deleted (review 2026-09-23, P1-1): FeedSync
        // re-fetches the last 200 gift wraps with no `since` on every start,
        // so a relay re-delivering this same challenge must not open it a
        // second time.
        if (db.deletedGameDao().isDeleted(wire.id)) return false

        // The game and the challenger's bag together (review P3-1): a game
        // whose bag was lost would strand the opponent on "accept".
        db.withTransaction {
            db.gameDao().upsert(
                GameEntity(
                    id = wire.id,
                    challengerPubkey = sender.lowercase(),
                    opponentPubkey = me,
                    sport = wire.sport,
                    letters = wire.letters,
                    tries = wire.tries,
                    mode = wire.mode.tagValue,
                    note = wire.note,
                    createdAt = createdAt,
                    receivedAt = now(),
                    mine = false,
                    pick = wire.pick.tagValue,
                ),
            )
            // The challenger's snapshot (§19a), exactly as it arrived: their
            // phone kept the same list, read back through the same parser.
            if (wire.pick == SkatePickRule.BOTH_BAGS) {
                db.gameBagDao().upsert(
                    GameBagEntity(
                        gameId = wire.id,
                        ownerPubkey = sender.lowercase(),
                        variantsJson = GameBags.encode(wire.bag),
                        createdAt = createdAt,
                        receivedAt = now(),
                        beforeFirstMove = true,
                    ),
                )
            }
        }
        fileMovesThatArrivedFirst(wire.id, sender.lowercase())
        return true
    }

    /**
     * The opponent's bag snapshot (kind 30592, §19a), arriving on the
     * challenger's phone.
     *
     * Refused unless it is addressed to this rider, comes from somebody else,
     * and -- when the game is known -- this rider opened a both-bags game
     * against the sender. A bag for a game this device does not hold (yet)
     * is **held**: the row is kept, and nothing reads it until a game exists
     * whose opponent is its owner ([snapshotsFor]), and only the newest
     * [MAX_HELD_BAGS] per sender are kept. A snapshot is fixed once shared:
     * a re-delivery never replaces it, and of two different ones the earliest
     * is kept.
     *
     * Whether it came before the sender's first move is decided from rumor
     * times, never arrival order (NIP-59 backdates wraps, never rumors): see
     * [snapshotsFor]. The value stored here is that reading at arrival.
     */
    suspend fun ingestGameBag(rumor: UnsignedEvent, sender: String, createdAt: Long): Boolean {
        val bag = GameBag.parse(rumor) ?: return false
        val me = me()
        val from = sender.lowercase()
        if (!bag.challengerPubkey.equals(me, ignoreCase = true)) return false
        if (from == me) return false
        if (db.deletedGameDao().isDeleted(bag.gameId)) return false
        val row = db.gameDao().byId(bag.gameId)
        if (row != null) {
            if (!row.challengerPubkey.equals(me, ignoreCase = true)) return false
            if (!row.opponentPubkey.equals(from, ignoreCase = true)) return false
            if (!row.pick.equals(SkatePickRule.BOTH_BAGS.tagValue, ignoreCase = true)) return false
        }
        // Two bags from one rider -- a second phone of theirs, say -- keep
        // the earliest, by rumor time and then rumor id, whichever arrives
        // first, so every phone keeps the same one (review P2-2).
        val kept = db.gameBagDao().forGame(bag.gameId).firstOrNull { it.ownerPubkey.equals(from, ignoreCase = true) }
        if (kept != null && !GameBags.sharedEarlier(bag, createdAt, kept, from)) return false
        val moves = db.gameMoveDao().forGame(bag.gameId)
        db.gameBagDao().upsert(
            GameBagEntity(
                gameId = bag.gameId,
                ownerPubkey = from,
                variantsJson = GameBags.encode(bag.variants),
                createdAt = createdAt,
                receivedAt = now(),
                beforeFirstMove = sharedBeforeFirstMove(from, createdAt, moves.map { it.riderPubkey to it.createdAt }),
            ),
        )
        // Held for a game not here: any friend can send these, so only the
        // newest few per sender are kept (§19a, deviation 6).
        if (row == null) {
            db.gameBagDao().heldFrom(from).drop(MAX_HELD_BAGS).forEach { db.gameBagDao().delete(it.gameId, it.ownerPubkey) }
        }
        return true
    }

    /**
     * The opponent's moves that got here before their challenge did (§19).
     *
     * Two ways this happens and neither is exotic. A gift wrap is backdated by
     * up to two days (NIP-59), so the relay hands them over in whatever order
     * the randomised timestamps fall in; and "Set this as a SKATE challenge"
     * queues the challenge and the first move back to back, so they go out
     * together and arrive together. [ingestMove] refuses a move for a game
     * this device has never heard of -- rightly, because it is still an
     * ordinary claim and belongs in the friends feed either way -- and until
     * this it stayed one for good: the challenge arrived, the game opened with
     * no moves in it, and the rider was invited to answer a set they could not
     * see.
     *
     * So when a game does open, the claims already stored from that rider are
     * read back and the ones tagged for it are filed. Only the challenger's,
     * because the rider's own moves are written locally when they are made,
     * and [ingestMove] applies the same checks it always does.
     */
    private suspend fun fileMovesThatArrivedFirst(gameId: String, challenger: String) {
        for (row in db.remoteClaimDao().byAuthor(challenger)) {
            val json = runCatching { Json.parseToJsonElement(row.eventJson).jsonObject }.getOrNull() ?: continue
            // A move arrives Friends-tier, so the row keeps the rumor with its
            // author on it; a public 30580 stored the same way simply will not
            // read as one and is skipped.
            val (rumor, author) = runCatching { UnsignedEvent.rumorFromJson(json) }.getOrNull() ?: continue
            if (!author.equals(challenger, ignoreCase = true)) continue
            val move = WireMove.parse(rumor) ?: continue
            if (move.gameId != gameId) continue
            val claim = SkativeClaim.parse(rumor) ?: continue
            ingestMove(claim, move, author, rumor.createdAt)
        }
    }

    /**
     * A move, which arrives as an ordinary Friends-tier claim carrying §19's
     * four tags.
     *
     * The claim itself has already been stored by [FeedSync]; this only files
     * it as a move. It is refused unless the sender is one of the game's two
     * riders and the move is theirs to make -- a wrap from a third party
     * naming somebody else's pubkey would otherwise put a stranger's clip in
     * the middle of two people's game.
     */
    suspend fun ingestMove(claim: SkativeClaim, tags: WireMove.Move, sender: String, createdAt: Long): Boolean {
        // A deleted game stays deleted (review 2026-09-23, P1-1): checked
        // ahead of the row lookup so a move for a game a relay is in the
        // middle of re-delivering -- challenge and moves together -- is
        // refused even if the challenge itself lands first.
        if (db.deletedGameDao().isDeleted(tags.gameId)) return false
        val row = db.gameDao().byId(tags.gameId) ?: return false
        val from = sender.lowercase()
        if (from != row.challengerPubkey.lowercase() && from != row.opponentPubkey.lowercase()) return false
        // The claim's coordinate names its author; a move signed by one rider
        // and claiming to be another's is not a move.
        val address = claim.address(from)
        // What this device already knows about the move, because a re-delivery
        // must not undo it: the vouch this rider gave when they answered it is
        // theirs, it has already gone out, and a relay handing the move over a
        // second time would otherwise blank the record of it and offer to
        // vouch again for a video they watched last week.
        val known = db.gameMoveDao().forGame(tags.gameId).firstOrNull { it.claimAddress == address }

        db.gameMoveDao().upsert(
            GameMoveEntity(
                gameId = tags.gameId,
                claimAddress = address,
                moveIndex = tags.index,
                riderPubkey = from,
                role = tags.role.tagValue,
                mode = tags.mode.tagValue,
                sport = claim.sport,
                trickId = claim.trick,
                contextId = claim.context.orEmpty(),
                modifierIds = claim.modifiers.sorted().joinToString(","),
                label = claim.label ?: claim.trick,
                outcome = claim.outcome.tagValue,
                // A Friends claim publishes the date and not the time (§4), so
                // this is as fine-grained as the ordering evidence can be from
                // the other side of the wire. Midnight local, which is what
                // `performed` has always meant.
                capturedAt = claim.performed?.let { dev.forgesworn.skative.core.SessionGrouper.startOfDay(it) },
                createdAt = createdAt * 1000,
                claimId = null,
                // What the vouch this move earns will bind to (§19), taken
                // from the claim as it arrived rather than from a cache that
                // may be trimmed before the rider gets round to answering.
                contentHash = claim.contentHash(),
                vouched = known?.vouched ?: false,
                // The seed for the next pick (§19a): the blob hash the claim
                // names, the one hash both phones hold for this move.
                clipHash = claim.clipHash?.lowercase(),
            ),
        )
        return true
    }

    /** "Show me another angle" arriving from the opponent (kind 30588). */
    suspend fun ingestAngleRequest(rumor: UnsignedEvent, sender: String, createdAt: Long): Boolean {
        val ask = AngleRequest.parse(rumor) ?: return false
        // A deleted game stays deleted (review 2026-09-23, P1-1).
        if (db.deletedGameDao().isDeleted(ask.gameId)) return false
        val row = db.gameDao().byId(ask.gameId) ?: return false
        val from = sender.lowercase()
        if (from != row.challengerPubkey.lowercase() && from != row.opponentPubkey.lowercase()) return false

        db.gameAngleRequestDao().upsert(
            GameAngleRequestEntity(
                gameId = ask.gameId,
                moveIndex = ask.moveIndex,
                askerPubkey = from,
                note = ask.note,
                createdAt = createdAt,
            ),
        )
        return true
    }

    // ---- mapping -----------------------------------------------------------

    private fun GameEntity.withState(moves: List<GameMoveEntity>, bags: List<GameBagEntity>): GameWithState {
        val game = toDomain()
        val domainMoves = moves.map { it.toDomain(game.sport) }
        val (challengerBag, opponentBag) = snapshotsFor(game, bags, domainMoves, me())
        val state = GameState.derive(game, domainMoves, challengerBag = challengerBag, opponentBag = opponentBag)
        return GameWithState(
            game = game,
            state = state,
            mine = mine,
            lastActivityAt = domainMoves.maxOfOrNull { it.createdAt } ?: (createdAt * 1000),
            leftByPubkey = leftByPubkey,
            challengerBag = challengerBag,
            opponentBag = opponentBag,
        )
    }

    companion object {
        /** The most bags one sender can have held here for games this device does not know. */
        const val MAX_HELD_BAGS: Int = 50
    }
}

/**
 * The two snapshots [GameState.derive] picks from (§19a), out of whatever
 * `game_bags` rows this device holds for [game].
 *
 * Each row counts only as its owner's -- the challenger's or the opponent's
 * -- so a held bag from anybody else is never read. The opponent's counts as
 * shared before their first move when, on this phone:
 *
 * - it is this rider's own (they cannot move before sharing, and every
 *   move of theirs goes out only after the bag has: [Publisher]), or
 * - none of the opponent's moves held here was created before it -- rumor
 *   times, which both phones hold the same, rather than the order the relays
 *   happened to deliver them in. A bag delivered after the move it preceded
 *   still counts, so the two phones converge.
 */
internal fun snapshotsFor(
    game: SkateGame,
    bags: List<GameBagEntity>,
    moves: List<SkateMove>,
    me: String,
): Pair<BagSnapshot?, BagSnapshot?> {
    if (game.pick != PickRule.BOTH_BAGS) return null to null
    val challengerRow = bags.firstOrNull { it.ownerPubkey.equals(game.challengerPubkey, ignoreCase = true) }
    val opponentRow = bags.firstOrNull { it.ownerPubkey.equals(game.opponentPubkey, ignoreCase = true) }
    val opponent = opponentRow?.let { row ->
        val before = if (row.ownerPubkey.equals(me, ignoreCase = true)) {
            row.beforeFirstMove
        } else {
            sharedBeforeFirstMove(row.ownerPubkey, row.createdAt, moves.map { it.riderPubkey to it.createdAt })
        }
        GameBags.snapshot(row, game.sport, before)
    }
    return challengerRow?.let { GameBags.snapshot(it, game.sport, beforeFirstMove = true) } to opponent
}

/**
 * Whether a bag shared at [bagCreatedAt] (rumor seconds) by [owner] came
 * before every move of theirs in [moves] (rider, rumor millis).
 */
internal fun sharedBeforeFirstMove(owner: String, bagCreatedAt: Long, moves: List<Pair<String, Long>>): Boolean =
    moves.none { (rider, at) -> rider.equals(owner, ignoreCase = true) && at < bagCreatedAt * 1000 }

internal fun GameEntity.toDomain(): SkateGame = SkateGame(
    id = id,
    challengerPubkey = challengerPubkey.lowercase(),
    opponentPubkey = opponentPubkey.lowercase(),
    // A sport this build has never heard of would be a crash in the games
    // list; the first sport is a wrong label on a game the rider cannot play
    // anyway, which is the survivable half of the choice.
    sport = Sport.fromIdOrNull(sport) ?: Sport.entries.first(),
    letters = letters,
    tries = tries,
    mode = if (mode.equals(SkateGameMode.LIVE.tagValue, ignoreCase = true)) GameMode.LIVE else GameMode.ANY,
    createdAt = createdAt,
    pick = if (SkatePickRule.fromTag(pick) == SkatePickRule.BOTH_BAGS) PickRule.BOTH_BAGS else PickRule.SETTERS_CHOICE,
)

internal fun GameMoveEntity.toDomain(sport: Sport): SkateMove = SkateMove(
    gameId = gameId,
    index = moveIndex,
    claimAddress = claimAddress,
    riderPubkey = riderPubkey.lowercase(),
    role = if (role.equals(SkateMoveRole.MATCH.tagValue, ignoreCase = true)) MoveRole.MATCH else MoveRole.SET,
    mode = if (mode.equals(SkateMoveMode.LIVE.tagValue, ignoreCase = true)) MoveMode.LIVE else MoveMode.COLLECTION,
    variant = TrickVariantKey.of(
        Sport.fromIdOrNull(this.sport) ?: sport,
        trickId,
        contextId,
        modifierIds.split(",").filter { it.isNotBlank() },
    ),
    // The wire's word through the same fallback every cached remote outcome
    // uses: a move naming an outcome this build has never heard of is landed
    // rather than a crash in the middle of somebody's game (§20a).
    outcome = ClaimMapping.localOutcome(ClaimOutcome.fromTag(outcome) ?: ClaimOutcome.LANDED),
    label = label,
    capturedAt = capturedAt,
    createdAt = createdAt,
    claimId = claimId,
    clipHash = clipHash?.lowercase(),
)

internal fun GameMode.wire(): SkateGameMode = when (this) {
    GameMode.ANY -> SkateGameMode.ANY
    GameMode.LIVE -> SkateGameMode.LIVE
}

internal fun PickRule.wire(): SkatePickRule = when (this) {
    PickRule.SETTERS_CHOICE -> SkatePickRule.SETTERS_CHOICE
    PickRule.BOTH_BAGS -> SkatePickRule.BOTH_BAGS
}

internal fun MoveRole.wire(): SkateMoveRole = when (this) {
    MoveRole.SET -> SkateMoveRole.SET
    MoveRole.MATCH -> SkateMoveRole.MATCH
}

internal fun MoveMode.wire(): SkateMoveMode = when (this) {
    MoveMode.COLLECTION -> SkateMoveMode.COLLECTION
    MoveMode.LIVE -> SkateMoveMode.LIVE
}

/** The outcome the game view badges a move with, for a row that has only the stored token. */
internal fun GameMoveEntity.localOutcome(): Outcome =
    ClaimMapping.localOutcome(ClaimOutcome.fromTag(outcome) ?: ClaimOutcome.LANDED)
