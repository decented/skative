package dev.forgesworn.skative.protocol

/**
 * Which moves a game will take (decisions v0.2 §19, "two ways to make a
 * move").
 *
 * The challenger names it when the game opens and it does not change: an
 * opponent accepts a live-only game on those terms or not at all, and a game
 * whose rule could be relaxed halfway through is not a rule.
 */
enum class SkateGameMode(val tagValue: String) {
    /** Either kind of move: a clip out of the bag, or one recorded on the spot. */
    ANY("any"),

    /** Record-and-send only. A clip from the bag is not a move in this game. */
    LIVE("live"),
    ;

    companion object {
        /**
         * Unknown or absent reads as [ANY].
         *
         * The permissive default is the safe one here, unusually: a build that
         * has never heard of a future stricter mode would otherwise silently
         * hold the rider to a rule it cannot describe, and a rider whose moves
         * are all refused with no reason given has no way back. The game view
         * says which mode it is playing under, so a rider can always see what
         * this device believes.
         */
        fun fromTag(value: String?): SkateGameMode =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) } ?: ANY
    }
}

/**
 * Who picks each set's trick (decisions v0.2 §19a).
 *
 * Proposed at challenge time and fixed for the game, as [SkateGameMode] is.
 */
enum class SkatePickRule(val tagValue: String) {
    /** The setter chooses. The default, and what an absent tag means. */
    SETTERS_CHOICE("setters-choice"),

    /**
     * A random trick from what both riders have: the challenge carries the
     * challenger's snapshot as `v` tags ([BagSnapshotTags]) and the
     * opponent answers with theirs ([GameBag]).
     */
    BOTH_BAGS("both-bags"),
    ;

    companion object {
        /**
         * Unknown or absent reads as [SETTERS_CHOICE], [SkateGameMode.fromTag]'s
         * permissive default for its reason: the pick is advice both phones
         * derive, never a rule that refuses a move.
         */
        fun fromTag(value: String?): SkatePickRule =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) } ?: SETTERS_CHOICE
    }
}

/**
 * A game of SKATE by post: kind 30587, addressable, gift-wrapped to one
 * opponent (decisions v0.2 §19).
 *
 * This event opens the game and says nothing else. It carries the rules --
 * which word is being spelled, how many tries a match gets, whether the game
 * is live-only -- and the two identities, and that is all: **a game is
 * derived, not stored**. Whose turn it is, the letters on each side and who
 * won are computed from the ordered moves the way "in the bag" is computed
 * from claims, so nothing here has to agree with anything and no device is
 * the referee.
 *
 * Three shape decisions worth stating.
 *
 * **It is not a claim, and it is not an offer.** A challenge is neither a
 * statement about a trick nor a handover of a file; it is a proposal of terms.
 * So it is its own kind, with no `x`, no `url` and nothing to download.
 *
 * **The moves are ordinary claims.** Nothing about a move needs a new kind:
 * it is a rider saying they did a trick, on video, which is exactly what a
 * kind 30580 is. What makes it a move is four tags ([SkateMove]), which is
 * why they live in an object of their own and can be read off any claim.
 *
 * **The challenger sets first.** Somebody has to, there is no roll to win by
 * post, and the challenger is the one who chose the trick when they sent the
 * challenge from a clip. The rule lives in `GameState.derive`, not here --
 * this event does not name a setter, because the setter changes hands as the
 * game goes on.
 *
 * [parse] never throws: challenges arrive from relays, one wrap at a time,
 * and one bad one must not stop the inbox. The caller must still check the
 * sender the wrap reports against who the game says it is from -- a `p` tag
 * says who it is *for*, and only the seal says who it is from.
 */
data class SkateGame(
    /** The `d` tag: the game's id, chosen by the challenger. */
    val id: String,
    /** `p`: the opponent, and the one recipient of the wrap. */
    val opponentPubkey: String,
    /** Catalogue sport id: `skate`, `scooter`, `bmx`. */
    val sport: String,
    /**
     * `letters`: the word being spelled, default `SKATE`.
     *
     * A tag rather than a constant because SKATE is not the only word skaters
     * play -- a quick game is BS or SK8 -- and because the length of it *is*
     * the losing condition, so hard-coding five would be hard-coding the rule.
     */
    val letters: String = DEFAULT_LETTERS,
    /** `tries`: how many attempts a matcher gets at one set. Default one. */
    val tries: Int = DEFAULT_TRIES,
    /** `mode`: the game's own rule about what counts as a move. */
    val mode: SkateGameMode = SkateGameMode.ANY,
    /** Whatever the challenger wrote with it, which is the event content. */
    val note: String = "",
    /** `pick`: who picks the sets (§19a). Only written when it is not setter's choice. */
    val pick: SkatePickRule = SkatePickRule.SETTERS_CHOICE,
    /**
     * The challenger's bag snapshot, as `v` tags, for a [SkatePickRule.BOTH_BAGS]
     * game; empty otherwise. Sent as [BagSnapshotTags.fit] leaves it.
     */
    val bag: List<BagVariant> = emptyList(),
) {

    /** The addressable coordinate `30587:<challenger>:<d>`. */
    fun address(challengerPubkey: String): String = "$KIND:${challengerPubkey.normaliseHex()}:$id"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", id))
        require(SHA256_HEX.matches(opponentPubkey)) { "the opponent is a pubkey in hex, got '$opponentPubkey'" }
        add(listOf("p", opponentPubkey.normaliseHex()))
        add(listOf("sport", sport))
        require(letters.isNotBlank()) { "a game has to be spelling something" }
        add(listOf(LETTERS_TAG, letters))
        require(tries >= 1) { "a match gets at least one try, got $tries" }
        add(listOf(TRIES_TAG, tries.toString()))
        add(listOf(MODE_TAG, mode.tagValue))
        if (pick != SkatePickRule.SETTERS_CHOICE) {
            add(listOf(PICK_TAG, pick.tagValue))
            addAll(BagSnapshotTags.toTags(bag))
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the opponent. Never signed as it stands: §19 is a NIP-59 delivery. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        /** Kind 30587, addressable, per decisions v0.2 §19. The number is [SkativeKinds.SKATE_GAME]'s. */
        const val KIND: Int = SkativeKinds.SKATE_GAME

        /** The word, unless the challenger says otherwise. */
        const val DEFAULT_LETTERS: String = "SKATE"

        /** §19: "the number of tries per match is a rule tag on the game (default one)". */
        const val DEFAULT_TRIES: Int = 1

        /** A ceiling, so a malformed tag cannot make a game that never ends. */
        const val MAX_TRIES: Int = 9

        /** As many letters as a word may have, for the same reason [MAX_TRIES] exists. */
        const val MAX_LETTERS: Int = 16

        const val LETTERS_TAG: String = "letters"
        const val TRIES_TAG: String = "tries"
        const val MODE_TAG: String = "mode"
        const val PICK_TAG: String = "pick"

        /** Returns null for anything that is not a well-formed challenge. Never throws. */
        fun parse(event: NostrEvent): SkateGame? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        /** The same, for the challenge as it arrives: a NIP-59 rumor. */
        fun parse(rumor: UnsignedEvent): SkateGame? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): SkateGame? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")
            val opponent = first("p")?.takeIf { SHA256_HEX.matches(it) }
            val sport = first("sport")

            if (id == null || opponent == null || sport == null) {
                null
            } else {
                SkateGame(
                    id = id,
                    opponentPubkey = opponent.normaliseHex(),
                    sport = sport,
                    // A word longer than the ceiling is truncated rather than
                    // fatal: the game is still a game, and a challenge that
                    // vanishes is worse than one played to five letters when
                    // somebody typed a paragraph.
                    letters = first(LETTERS_TAG)?.take(MAX_LETTERS) ?: DEFAULT_LETTERS,
                    tries = first(TRIES_TAG)?.toIntOrNull()?.coerceIn(1, MAX_TRIES) ?: DEFAULT_TRIES,
                    mode = SkateGameMode.fromTag(first(MODE_TAG)),
                    note = content,
                    pick = SkatePickRule.fromTag(first(PICK_TAG)),
                ).let { game ->
                    if (game.pick == SkatePickRule.SETTERS_CHOICE) game else game.copy(bag = BagSnapshotTags.parse(tags))
                }
            }
        } catch (_: Exception) {
            null
        }

        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    }
}
