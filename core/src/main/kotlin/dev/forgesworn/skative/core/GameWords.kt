package dev.forgesworn.skative.core

/**
 * Which word a game of SKATE by post spells (decisions-v0.2 §19b).
 *
 * The word is the wire's `letters` tag and nothing new: this only decides what
 * the challenger is offered and what a challenge defaults to. A game is spelled
 * with the sport's own word -- SKATE, SCOOT, BIKE -- unless the rider picks
 * another; SKATIVE is offered and is never the default, and a rider's own word
 * is three to nine letters, A to Z.
 */
object GameWords {
    /** Offered in the challenge dialog, never chosen for the rider (§19b, marketing-v0.1 §2). */
    const val SKATIVE: String = "SKATIVE"

    /** Shortest own word: below this a game is over before it has begun. */
    const val MIN_CUSTOM: Int = 3

    /** Longest own word. Well inside the wire's [dev.forgesworn.skative.core.SkateGame] ceiling of 16. */
    const val MAX_CUSTOM: Int = 9

    /** The sport's own word: SKATE for skate, SCOOT for scooter, BIKE for BMX. */
    fun forSport(sport: Sport): String = when (sport) {
        Sport.SKATE -> "SKATE"
        Sport.SCOOTER -> "SCOOT"
        Sport.BMX -> "BIKE"
    }

    /** The three things the challenge dialog's chips can stand for. */
    enum class Choice { SPORT, SKATIVE, CUSTOM }

    /**
     * What a rider typed into "Your own...", made fit to keep.
     *
     * [text] is upper case, A to Z only and at most [MAX_CUSTOM] long.
     * [refused] is true when something other than a letter was typed, which is
     * what the one-line hint is for. Running past nine letters is not
     * "refused" -- the field simply stops taking them.
     */
    data class Typed(val text: String, val refused: Boolean)

    fun filterTyped(raw: String): Typed {
        val letters = StringBuilder()
        var refused = false
        for (ch in raw) {
            if (ch in 'a'..'z' || ch in 'A'..'Z') {
                if (letters.length < MAX_CUSTOM) letters.append(ch.uppercaseChar())
            } else {
                refused = true
            }
        }
        return Typed(letters.toString(), refused)
    }

    /** True for a word a rider may spell their own game with. */
    fun isValidCustom(word: String): Boolean =
        word.length in MIN_CUSTOM..MAX_CUSTOM && word.all { it in 'A'..'Z' }

    /**
     * The word to send for a dialog's [choice], or null while it is not
     * sendable (an own word that is too short or not letters).
     */
    fun resolve(choice: Choice, custom: String, sport: Sport): String? = when (choice) {
        Choice.SPORT -> forSport(sport)
        Choice.SKATIVE -> SKATIVE
        Choice.CUSTOM -> custom.takeIf(::isValidCustom)
    }

    /**
     * How a game's word reads wherever it is named ("SCOOT vs Ada", "Your
     * move in BIKE"): the game's own letters, as an older or other app wrote
     * them, never a constant. A blank tag falls back to SKATE, as the wire does.
     */
    fun displayName(game: SkateGame): String =
        game.letters.trim().ifEmpty { SkateGame.DEFAULT_LETTERS }
}
