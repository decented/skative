package dev.forgesworn.skative.protocol

/** Which half of the exchange a move is (decisions v0.2 §19). */
enum class SkateMoveRole(val tagValue: String) {
    /** The setter's trick. The other rider now has to match it. */
    SET("set"),

    /** The matcher's answer to a set. */
    MATCH("match"),
    ;

    companion object {
        fun fromTag(value: String?): SkateMoveRole? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }
    }
}

/**
 * How a move was made (decisions v0.2 §19, added 2026-09-09).
 *
 * The distinction is the whole of what the game can honestly say about
 * evidence, so it is on the wire rather than inferred: a clip out of the bag
 * may have taken any number of tries the opponent never sees, and a move
 * recorded and sent on the spot may not. Neither is cheating and neither wins
 * anything extra; the game view simply badges each move with which it was and
 * lets the two riders make of that what they like.
 */
enum class SkateMoveMode(val tagValue: String) {
    /** Picked out of the bag. "From the bag" on the badge. */
    COLLECTION("collection"),

    /** One take, recorded and sent the moment recording stopped. "Live" on the badge. */
    LIVE("live"),
    ;

    companion object {
        fun fromTag(value: String?): SkateMoveMode? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }
    }
}

/**
 * The four tags that turn an ordinary claim into a move in a game of SKATE
 * (decisions v0.2 §19).
 *
 * Pure functions over a tag list rather than fields on [SkativeClaim], for
 * [BrandTags]' reason and one of its own. The reason it shares: a caller
 * holding the tags of an event off a relay should be able to ask "is this a
 * move" without rebuilding the whole record. The reason of its own is the more
 * important: **a move is an ordinary claim and must stay one**. It goes in the
 * rider's Bag, it counts towards in-the-bag, a bail on a match lands in Fails
 * & Bails, and every screen that has ever read a claim reads a move with no
 * special case at all. Making the game a field of [SkativeClaim] would have
 * put a game concept in the middle of the one type the whole app depends on;
 * four tags on the side cost nothing and can be ignored by anything that does
 * not care.
 *
 * Deliberately outside [SkativeClaim.contentHash], like [SkativeClaim.outcome]
 * and the brand tags: a vouch is a statement about a trick at a place on a
 * date and which clip is the evidence, and "this was move 3 of a game" is not
 * a different claim about what happened. It also means the opponent's
 * watched-video vouch on a move binds to the same hash a vouch on any other
 * clip of that trick would, so a move that is later re-shared outside the game
 * keeps its vouches.
 */
object SkateMove {

    /** The game this claim is a move in: a [SkateGame.id]. */
    const val GAME: String = "game"

    /** Which move it is, counting from zero. */
    const val MOVE: String = "move"

    /** [SkateMoveRole]. */
    const val ROLE: String = "role"

    /** [SkateMoveMode]. */
    const val MODE: String = "mode"

    /** What [parse] found on a claim that is a move. */
    data class Move(
        val gameId: String,
        val index: Int,
        val role: SkateMoveRole,
        val mode: SkateMoveMode,
    )

    /**
     * The tags for one move.
     *
     * All four, always. A move with no mode tag would be a move the opponent's
     * device has to guess about, and the guess it would have to make -- "from
     * the bag", the weaker evidence -- is the one that reads as an accusation
     * when it is wrong.
     */
    fun tagsFor(move: Move): List<List<String>> = buildList {
        require(move.gameId.isNotBlank()) { "a move belongs to a game" }
        require(move.index >= 0) { "moves count from zero, got ${move.index}" }
        add(listOf(GAME, move.gameId))
        add(listOf(MOVE, move.index.toString()))
        add(listOf(ROLE, move.role.tagValue))
        add(listOf(MODE, move.mode.tagValue))
    }

    /**
     * Reads the four tags off an event's tag list, or null if it is not a
     * move.
     *
     * All four have to be there and be readable. A claim carrying `game` and
     * nothing else is not half a move: it is a claim this build cannot place
     * in a game, and placing it wrongly -- as move zero, as a set -- would
     * rewrite somebody's game from a malformed tag.
     */
    fun parse(tags: List<List<String>>): Move? {
        fun first(name: String): String? =
            tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

        val gameId = first(GAME) ?: return null
        val index = first(MOVE)?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val role = SkateMoveRole.fromTag(first(ROLE)) ?: return null
        val mode = SkateMoveMode.fromTag(first(MODE)) ?: return null
        return Move(gameId = gameId, index = index, role = role, mode = mode)
    }

    fun parse(event: NostrEvent): Move? = parse(event.tags)

    fun parse(rumor: UnsignedEvent): Move? = parse(rumor.tags)

    /**
     * The same rumor with the move's tags added.
     *
     * Applied to a rumor rather than folded into [SkativeClaim.toTags],
     * because the claim the rider keeps and the claim the opponent is sent are
     * the same claim: only the copy that goes out needs to say which game it
     * belongs to, and the local row already knows from the games table. The
     * `client` tag stays last, as it is everywhere else.
     */
    fun decorate(rumor: UnsignedEvent, move: Move): UnsignedEvent {
        val extra = tagsFor(move)
        val tags = buildList {
            rumor.tags.forEach { tag ->
                if (tag.firstOrNull() == "client") addAll(extra)
                add(tag)
            }
            if (rumor.tags.none { it.firstOrNull() == "client" }) addAll(extra)
        }
        return rumor.copy(tags = tags)
    }
}

/**
 * "Show me another angle": kind 30588, gift-wrapped to the opponent and
 * published nowhere else (decisions v0.2 §19).
 *
 * This is the whole of disagreement in Skative. §2's fourth resolution is that
 * MVP vouches are positive-only -- a friend who disagrees simply does not
 * vouch, and no negative attestation kind is published -- so a rider who
 * thinks a move was not what it looked like has exactly one thing they can do
 * with that thought inside the app: ask, privately, to see it again from
 * somewhere else.
 *
 * It is addressable so a second ask about the same move replaces the first
 * rather than nagging, and it names the move by index rather than by the
 * claim's coordinate because the index is what both devices agree on: the
 * coordinate of a Friends-tier move is a rumor id, and the two riders may not
 * hold the same one.
 */
data class AngleRequest(
    val gameId: String,
    val moveIndex: Int,
    /** Whatever the rider typed, which is the event content. May be empty. */
    val note: String = "",
) {

    /** One outstanding ask per move: the `d` tag is the game and the move together. */
    fun dTag(): String = "$gameId:$moveIndex"

    /** The addressable coordinate `30588:<asker>:<game>:<move>`. */
    fun address(askerPubkey: String): String = "$KIND:${askerPubkey.normaliseHex()}:${dTag()}"

    fun toTags(): List<List<String>> = buildList {
        require(gameId.isNotBlank()) { "an angle request belongs to a game" }
        require(moveIndex >= 0) { "moves count from zero, got $moveIndex" }
        add(listOf("d", dTag()))
        add(listOf(SkateMove.GAME, gameId))
        add(listOf(SkateMove.MOVE, moveIndex.toString()))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the opponent. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        /** Kind 30588, addressable. The number is [SkativeKinds.SKATE_ANGLE_REQUEST]'s. */
        const val KIND: Int = SkativeKinds.SKATE_ANGLE_REQUEST

        /** Returns null for anything that is not a well-formed ask. Never throws. */
        fun parse(event: NostrEvent): AngleRequest? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): AngleRequest? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): AngleRequest? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val gameId = first(SkateMove.GAME)
            val index = first(SkateMove.MOVE)?.toIntOrNull()?.takeIf { it >= 0 }
            if (gameId == null || index == null) null else AngleRequest(gameId, index, content)
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * "Left the game": kind 30589, gift-wrapped to the opponent alone, never
 * published anywhere else (§40, §35 session 3).
 *
 * The forfeit §19 left out. A game that is deleted outright while still
 * running would otherwise leave the opponent's app waiting on a move that is
 * never coming; this is the one notice that closes it on their side too.
 *
 * Addressable, like every kind in the 30000-39999 range -- it carries a `d`
 * tag naming the game, and nothing else to look it up by -- but only in the
 * sense of the kind number: it is gift-wrapped to the one opponent and
 * published nowhere in the clear, so there is never a second copy on a relay
 * for a later one to replace.
 */
data class GameLeft(
    val gameId: String,
) {

    fun toTags(): List<List<String>> = buildList {
        require(gameId.isNotBlank()) { "a left-game notice belongs to a game" }
        add(listOf("d", gameId))
        add(listOf(SkateMove.GAME, gameId))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the opponent. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** Kind 30589. The number is [SkativeKinds.SKATE_GAME_LEFT]'s. */
        const val KIND: Int = SkativeKinds.SKATE_GAME_LEFT

        fun parse(event: NostrEvent): GameLeft? =
            if (event.kind != KIND) null else parseTags(event.tags)

        fun parse(rumor: UnsignedEvent): GameLeft? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags)

        private fun parseTags(tags: List<List<String>>): GameLeft? {
            val gameId = tags.firstOrNull { it.size >= 2 && it[0] == SkateMove.GAME }?.get(1)?.takeIf { it.isNotEmpty() }
            return gameId?.let { GameLeft(it) }
        }
    }
}
