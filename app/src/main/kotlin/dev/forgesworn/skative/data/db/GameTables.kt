package dev.forgesworn.skative.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * The three tables a game of SKATE by post needs (decisions-v0.2 §19), and
 * their DAOs.
 *
 * In a file of their own rather than in `Entities.kt` and `Daos.kt`: those two
 * are the app's busiest shared files, and a feature that can keep its rows and
 * its queries side by side should. Nothing here is special to Room -- the
 * `@Database` list in [SkativeDatabase] still names each entity, which is the
 * one place that has to know.
 *
 * What is deliberately **not** here is the game itself. Whose turn it is, the
 * letters and the winner are [dev.forgesworn.skative.core.GameState]'s answer,
 * derived from these rows every time they are read, for the reason "in the
 * bag" is derived: a stored score is a second copy of the truth that can
 * disagree with the moves it came from.
 */
@Entity(tableName = "games")
data class GameEntity(
    /** The challenge's `d` tag, chosen by whoever opened the game. */
    @PrimaryKey val id: String,
    /** Who sent the challenge. They set first. */
    val challengerPubkey: String,
    val opponentPubkey: String,
    val sport: String,
    /** The word being spelled. Its length is the losing condition. */
    val letters: String,
    val tries: Int,
    /** [dev.forgesworn.skative.protocol.SkateGameMode]'s tag value: `any` or `live`. */
    val mode: String,
    /** Whatever the challenger wrote with it. */
    val note: String = "",
    /** The rumor's own `created_at`, in seconds: NIP-59 backdates the wrap, never the rumor. */
    val createdAt: Long,
    /** When this device first saw it, in millis. */
    val receivedAt: Long,
    /**
     * Whether this device opened the game.
     *
     * Not derivable from [challengerPubkey] alone once a rider changes
     * identity (§5): the pubkey that opened a game a month ago may not be the
     * one signing today, and a game the rider can no longer take a turn in
     * should still be readable rather than silently reassigned.
     */
    val mine: Boolean,
    /**
     * Set when the rider has dismissed the game locally.
     *
     * Never sent anywhere. §19 has no forfeit and no decline: a game goes
     * quiet, and after sixty days it is abandoned rather than lost. This is
     * only the rider saying they would rather not see it in the list.
     */
    val hidden: Boolean = false,
    /**
     * The pubkey that left the game, or null (§40, §35 session 3).
     *
     * Set on this device by [dev.forgesworn.skative.social.GamesRepository.onGameLeft]
     * when the *opponent* deletes their copy and forfeits; this device's own
     * leaving deletes the row outright rather than marking it, since there is
     * nothing left here to show. A game marked this way reads as finished
     * everywhere a turn or a badge is worked out, whatever
     * [dev.forgesworn.skative.core.GameState.finished] itself says.
     */
    val leftByPubkey: String? = null,
    /**
     * [dev.forgesworn.skative.protocol.SkatePickRule]'s tag value:
     * `setters-choice` or `both-bags` (§19a). Fixed at challenge time.
     */
    val pick: String = PICK_SETTERS_CHOICE,
) {
    companion object {
        const val PICK_SETTERS_CHOICE: String = "setters-choice"
    }
}

/**
 * One move: the part of an ordinary claim the game needs, copied at the moment
 * the move was filed (decisions-v0.2 §19).
 *
 * Keyed by the claim's **address** rather than by a move id, because that is
 * the one name both riders have for the same move: this device holds its own
 * moves as local claims and the opponent's as rumors, and neither side has the
 * other's claim row. The index is a column rather than the key so that a
 * duplicate index from a malformed rumor lands beside the real move and is
 * flagged by [dev.forgesworn.skative.core.GameState] rather than overwriting
 * it.
 *
 * The copy exists because the opponent's moves are claims on *their* device.
 * Nothing here is authoritative about the rider's own clip; the claim is.
 */
@Entity(
    tableName = "game_moves",
    primaryKeys = ["gameId", "claimAddress"],
    indices = [Index("gameId"), Index("claimId")],
)
data class GameMoveEntity(
    val gameId: String,
    /** `30580:<rider>:<d>`. For a Friends-tier move, the rumor's own coordinate. */
    val claimAddress: String,
    val moveIndex: Int,
    val riderPubkey: String,
    /** [dev.forgesworn.skative.protocol.SkateMoveRole]'s tag value: `set` or `match`. */
    val role: String,
    /** [dev.forgesworn.skative.protocol.SkateMoveMode]'s tag value: `collection` or `live`. */
    val mode: String,
    val sport: String,
    val trickId: String,
    val contextId: String,
    /** Comma-joined modifier ids, sorted, as everywhere else a variant is stored. */
    val modifierIds: String,
    val label: String,
    /** The wire's word for the outcome, read through a fallback: `landed`, `bail`, `fail`. */
    val outcome: String,
    /**
     * The capture time of the move's source video, which is what §19's
     * ordering evidence rests on. Null where nothing said.
     */
    val capturedAt: Long?,
    /** When the move was made, in millis. */
    val createdAt: Long,
    /** The local claim, for a move this device made. Null for the opponent's. */
    val claimId: String? = null,
    /**
     * The opponent's claim's [dev.forgesworn.skative.protocol.SkativeClaim.contentHash],
     * as it was sent.
     *
     * Kept here rather than looked up in `remote_claims` when the vouch is
     * issued, because the vouch is a statement about *the claim this rider
     * watched* and the cache it would otherwise be read from is a cache: it
     * can be trimmed, and a rider whose device had tidied it away would vouch
     * for nothing or, worse, for whatever had replaced it. Null on the
     * rider's own moves, which they do not vouch for.
     */
    val contentHash: String? = null,
    /**
     * Whether this device has issued the watched-video vouch for this move.
     *
     * §19 gives the vouch away with the answering move, so it is issued once
     * and only once: the same rumor arrives from every relay it reached, and a
     * rider should not collect five vouches for one trick.
     */
    val vouched: Boolean = false,
    /**
     * The move claim's `x` tag: the SHA-256 of the encrypted clip blob, which
     * seeds the next random pick in a both-bags game (§19a). The opponent's
     * moves carry it as they arrive; the rider's own get it from the upload
     * job, written just before the move goes out, and are null until then.
     */
    val clipHash: String? = null,
    /**
     * The encrypted blob this move uploaded for itself, with the key that
     * opens it: set only when the move's claim already holds a **clear**
     * (Public) blob on its own row (review 0.5.2, H2).
     *
     * A move always goes to the opponent encrypted. A Private or Friends
     * claim keeps the move's blob on the claim's own row, where a re-share
     * reuses it; a Public claim's row names the clear video, the only handle a
     * later Private or Delete has on it, so the move's ciphertext lives here
     * instead and the game's own deletion takes it down.
     */
    val blobSha256: String? = null,
    val blobUrl: String? = null,
    val stickerUrl: String? = null,
    val contentKeyHex: String? = null,
    /** The clip file's sha256 when [blobSha256] was uploaded, so a re-trim is detectable. */
    val publishedClipSha256: String? = null,
    /** The Blossom servers [blobUrl] and [stickerUrl] went to (review 0.5.2, M8); null falls back to the url's host. */
    val blobServer: String? = null,
    val stickerServer: String? = null,
)

/**
 * One rider's bag snapshot for one game played as a random trick from both
 * bags (decisions-v0.2 §19a, §35 session 10 part 3).
 *
 * Two rows per such game: the challenger's, which rode on the challenge, and
 * the opponent's, which they sent on accepting (kind 30592) -- or, on the
 * opponent's own phone, the copy they kept of what they sent. Each is exactly
 * what went over the wire, read back through the wire parser, so the two
 * phones build their pools from the same lists.
 *
 * A row may name a game this device does not hold yet: a bag that arrived
 * before its challenge (or before a restore brought the game back) is held
 * here, the way a move that arrives first is held in `remote_claims`. Nothing
 * reads it until the game exists, and then only if [ownerPubkey] is one of
 * that game's two riders.
 */
@Entity(tableName = "game_bags", primaryKeys = ["gameId", "ownerPubkey"])
data class GameBagEntity(
    val gameId: String,
    /** Whose bag, lower-cased: the seal's author for one that arrived. */
    val ownerPubkey: String,
    /** The entries, as JSON: `[{"t":trick,"c":context,"b":inTheBag,"m":[modifiers]}]`, in wire order. */
    val variantsJson: String,
    /**
     * The rumor's own `created_at`, in seconds: the moment the rider shared
     * it, fixed then so a retry is the same rumor. NIP-59 backdates the
     * wrap, never the rumor.
     */
    val createdAt: Long,
    /** When this device first saw it, in millis. */
    val receivedAt: Long,
    /**
     * Whether it counts as shared before its owner's first move (§19a plan,
     * item 6), decided from rumor times rather than arrival order:
     * true when no move of theirs held here was created before [createdAt].
     * Always true for the challenger's, which rode on the challenge.
     */
    val beforeFirstMove: Boolean,
)

/**
 * "Show me another angle": one outstanding ask per move per rider
 * (decisions-v0.2 §19).
 *
 * Stored so the move can say it has been questioned, and for no other reason.
 * It is never published, never counted, and never turns into anything else --
 * §2's fourth resolution means a doubt has exactly one shape in this app, and
 * this is it.
 */
@Entity(tableName = "game_angle_requests", primaryKeys = ["gameId", "moveIndex", "askerPubkey"])
data class GameAngleRequestEntity(
    val gameId: String,
    val moveIndex: Int,
    val askerPubkey: String,
    val note: String = "",
    /** The rumor's own `created_at`, in seconds. */
    val createdAt: Long,
)

@Dao
interface GameDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(game: GameEntity)

    @Query("SELECT * FROM games WHERE id = :id")
    suspend fun byId(id: String): GameEntity?

    @Query("SELECT * FROM games WHERE id = :id")
    fun observeOne(id: String): Flow<GameEntity?>

    @Query("SELECT * FROM games WHERE hidden = 0 ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<GameEntity>>

    @Query("UPDATE games SET hidden = :hidden WHERE id = :id")
    suspend fun setHidden(id: String, hidden: Boolean)

    /** The opponent forfeited by deleting their copy (§40). */
    @Query("UPDATE games SET leftByPubkey = :pubkey WHERE id = :id")
    suspend fun markLeft(id: String, pubkey: String)

    /** Deleting the game outright (§40): the row itself. */
    @Query("DELETE FROM games WHERE id = :id")
    suspend fun delete(id: String)

    /** For the export. */
    @Query("SELECT * FROM games")
    suspend fun all(): List<GameEntity>
}

@Dao
interface GameMoveDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(move: GameMoveEntity)

    @Query("SELECT * FROM game_moves WHERE gameId = :gameId ORDER BY moveIndex ASC")
    fun observeForGame(gameId: String): Flow<List<GameMoveEntity>>

    @Query("SELECT * FROM game_moves WHERE gameId = :gameId ORDER BY moveIndex ASC")
    suspend fun forGame(gameId: String): List<GameMoveEntity>

    /** Every move this device holds, for the games list's "whose turn" column. */
    @Query("SELECT * FROM game_moves ORDER BY gameId ASC, moveIndex ASC")
    fun observeAll(): Flow<List<GameMoveEntity>>

    @Query("SELECT * FROM game_moves WHERE claimId = :claimId LIMIT 1")
    suspend fun byClaim(claimId: String): GameMoveEntity?

    @Query("SELECT * FROM game_moves WHERE claimId = :claimId LIMIT 1")
    fun observeByClaim(claimId: String): Flow<GameMoveEntity?>

    @Query("UPDATE game_moves SET vouched = 1 WHERE gameId = :gameId AND claimAddress = :claimAddress")
    suspend fun markVouched(gameId: String, claimAddress: String)

    /** The rider's own move's blob hash, once the upload knows it (§19a). */
    @Query("UPDATE game_moves SET clipHash = :clipHash WHERE gameId = :gameId AND claimAddress = :claimAddress")
    suspend fun setClipHash(gameId: String, claimAddress: String, clipHash: String)

    /** A move's own encrypted blob, for a claim whose row holds a clear one (review 0.5.2, H2). */
    @Query(
        "UPDATE game_moves SET blobSha256 = :blobSha256, blobUrl = :blobUrl, stickerUrl = :stickerUrl, " +
            "contentKeyHex = :contentKeyHex, publishedClipSha256 = :publishedClipSha256, " +
            "blobServer = :blobServer, stickerServer = :stickerServer " +
            "WHERE gameId = :gameId AND claimAddress = :claimAddress",
    )
    suspend fun setMoveBlob(
        gameId: String,
        claimAddress: String,
        blobSha256: String?,
        blobUrl: String?,
        stickerUrl: String?,
        contentKeyHex: String?,
        publishedClipSha256: String?,
        blobServer: String?,
        stickerServer: String?,
    )

    /**
     * Takes a move back, for the one case there is: the rider deleted the clip
     * behind a move that never went out.
     *
     * Only ever an unsent one. A move the opponent already has is a move they
     * have already answered against, and forgetting it here would leave the
     * two phones counting different games.
     */
    @Query("DELETE FROM game_moves WHERE gameId = :gameId AND claimAddress = :claimAddress")
    suspend fun delete(gameId: String, claimAddress: String)

    /** Deleting the game outright (§40): every move it has. */
    @Query("DELETE FROM game_moves WHERE gameId = :gameId")
    suspend fun deleteForGame(gameId: String)

    /**
     * Which of [claimIds] are also a move in some game other than [gameId]
     * (review 2026-09-23, P1-2): the same clip picked as a move in a second
     * challenge is not exotic, and deleting the first game must never take
     * down a blob -- or a cached opponent video -- the second one still
     * needs.
     */
    @Query("SELECT DISTINCT claimId FROM game_moves WHERE claimId IN (:claimIds) AND gameId != :gameId")
    suspend fun claimIdsUsedElsewhere(claimIds: List<String>, gameId: String): List<String>

    /** For the export. */
    @Query("SELECT * FROM game_moves")
    suspend fun all(): List<GameMoveEntity>
}

/**
 * A tombstone: a game this device deleted outright, so a relay re-delivering
 * the challenge or a move it already answered cannot bring the game back
 * (§40 P1 fix, review 2026-09-23).
 *
 * [GameEntity.delete] removes the row it names, and a game id is a fresh
 * UUID every time ([dev.forgesworn.skative.social.GamesRepository.startGame]),
 * so a row here is never mistaken for a *different* game and never needs
 * clearing: once deleted, that id is retired for good, the same way it would
 * be if the game had simply never been challenged.
 */
@Entity(tableName = "deleted_games")
data class DeletedGameEntity(
    @PrimaryKey val gameId: String,
    /** When this device deleted it, in millis. */
    val deletedAt: Long,
)

/**
 * In the scrapbook export after all (§35 session 4, item 7c; this doc comment
 * previously said otherwise).
 *
 * A tombstone is this device's own bookkeeping, but a restore onto a phone
 * that never saw the delete -- a fresh install, or an older backup with the
 * game's row still in it -- has none of it, and a relay re-delivering the
 * challenge (or a move already answered) brings the game straight back. The
 * fix is the tombstone travelling with the backup, the same as everything
 * else a relay cannot hand back.
 */
@Dao
interface DeletedGameDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: DeletedGameEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM deleted_games WHERE gameId = :gameId)")
    suspend fun isDeleted(gameId: String): Boolean

    /** For the export (§35 session 4, item 7c). */
    @Query("SELECT * FROM deleted_games")
    suspend fun all(): List<DeletedGameEntity>
}

/**
 * A claim the rider deleted on this device (review 0.5.2, LOW
 * `RestorePlan.kt`): a merge restore skips a backup's copy of it, which
 * otherwise came back with its stale "published" state. Written in the same
 * transaction as the delete; kept to the [DeletedClaimDao.KEEP] newest.
 *
 * Not in the backup: a restore onto an empty scrapbook has nothing to
 * resurrect, and a deleted claim is in no backup made after the delete.
 */
@Entity(tableName = "deleted_claims")
data class DeletedClaimEntity(
    @PrimaryKey val claimId: String,
    /** When this device deleted it, in millis. */
    val deletedAt: Long,
)

@Dao
interface DeletedClaimDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: DeletedClaimEntity)

    /** Every id a merge restore must not bring back. */
    @Query("SELECT claimId FROM deleted_claims")
    suspend fun ids(): List<String>

    /** Keeps the [keep] newest, so the table cannot grow without end. */
    @Query(
        "DELETE FROM deleted_claims WHERE claimId NOT IN " +
            "(SELECT claimId FROM deleted_claims ORDER BY deletedAt DESC, claimId LIMIT :keep)",
    )
    suspend fun trim(keep: Int = KEEP)

    companion object {
        const val KEEP: Int = 10_000
    }
}

@Dao
interface GameBagDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bag: GameBagEntity)

    @Query("SELECT * FROM game_bags WHERE gameId = :gameId")
    suspend fun forGame(gameId: String): List<GameBagEntity>

    @Query("SELECT * FROM game_bags WHERE gameId = :gameId")
    fun observeForGame(gameId: String): Flow<List<GameBagEntity>>

    /** Every snapshot this device holds, for the games list. */
    @Query("SELECT * FROM game_bags ORDER BY gameId ASC")
    fun observeAll(): Flow<List<GameBagEntity>>

    /** Deleting the game outright (§40): both snapshots go with it. */
    @Query("DELETE FROM game_bags WHERE gameId = :gameId")
    suspend fun deleteForGame(gameId: String)

    /**
     * The bags [owner] sent for games this device does not hold, newest
     * first: held until their game turns up, and capped (§19a, deviation 6).
     */
    @Query(
        "SELECT * FROM game_bags WHERE ownerPubkey = :owner AND gameId NOT IN (SELECT id FROM games) " +
            "ORDER BY receivedAt DESC, gameId DESC",
    )
    suspend fun heldFrom(owner: String): List<GameBagEntity>

    @Query("DELETE FROM game_bags WHERE gameId = :gameId AND ownerPubkey = :owner")
    suspend fun delete(gameId: String, owner: String)

    /** For the export (§19a): a friend's snapshot arrived once, in the wrap that carried it. */
    @Query("SELECT * FROM game_bags")
    suspend fun all(): List<GameBagEntity>
}

@Dao
interface GameAngleRequestDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(request: GameAngleRequestEntity)

    @Query("SELECT * FROM game_angle_requests WHERE gameId = :gameId")
    fun observeForGame(gameId: String): Flow<List<GameAngleRequestEntity>>

    /** Deleting the game outright (§40): every outstanding ask it has. */
    @Query("DELETE FROM game_angle_requests WHERE gameId = :gameId")
    suspend fun deleteForGame(gameId: String)

    @Query("SELECT * FROM game_angle_requests")
    suspend fun all(): List<GameAngleRequestEntity>
}
