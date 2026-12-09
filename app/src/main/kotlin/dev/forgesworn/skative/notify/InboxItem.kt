package dev.forgesworn.skative.notify

import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.ui.nav.SkativeDestinations
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.route

/**
 * Where tapping a notification lands the rider (§25d).
 *
 * A game, the Friends tab (offers and vouches both live there), the Bag
 * (where a suggestion's trick would be), and a friend's clip. It travels as a
 * short string in a MainActivity intent extra, so it has a wire form.
 */
sealed interface InboxTarget {
    data class Game(val gameId: String) : InboxTarget
    data object Friends : InboxTarget
    data object Bag : InboxTarget

    /**
     * One friend's clip, by its claim address (navigation overhaul §3): the
     * Feed's rows at that clip when the feed holds it, else that clip on its
     * own. Nothing posts one yet; the route is fixed here so the first
     * notification that does lands where every other way into a friend's
     * clip does.
     */
    data class FriendClip(val address: String) : InboxTarget

    /**
     * Whether a tap on this target has to say whose notification it was
     * (navigation overhaul review, P2-3).
     *
     * A game, the Friends tab and the Bag are the logged-in rider's own data,
     * so a tap without an owner is taken as theirs. A clip is a relay fetch
     * of somebody else's claim, and the launcher activity takes extras from
     * any app: one with no owner did not come from a notification this app
     * posted, and is dropped.
     */
    val requiresOwner: Boolean get() = this is FriendClip

    /** The extra's value. */
    fun encode(): String = when (this) {
        is Game -> "game:$gameId"
        Friends -> "friends"
        Bag -> "bag"
        is FriendClip -> "clip:$address"
    }

    /** The nav route this opens, and whether it is one of the bottom-bar tabs. */
    fun destination(): Destination = when (this) {
        is Game -> Destination(SkativeDestinations.game(gameId), tab = false)
        Friends -> Destination(SkativeDestinations.FRIENDS, tab = true)
        Bag -> Destination(SkativeDestinations.BAG, tab = true)
        is FriendClip -> Destination(PlayerDeck.friends(address).route(), tab = false)
    }

    data class Destination(val route: String, val tab: Boolean)

    companion object {
        /** The MainActivity intent extra a notification's tap carries. */
        const val EXTRA = "dev.forgesworn.skative.INBOX_TARGET"

        /** The rider the notification was posted for; a tap by anybody else is dropped. */
        const val OWNER_EXTRA = "dev.forgesworn.skative.INBOX_OWNER"

        /**
         * What a tap may act on: the decoded [value], unless it is a target
         * that [requiresOwner] and [owner] is missing. Null for anything else.
         */
        fun admit(value: String?, owner: String?): InboxTarget? {
            val target = decode(value) ?: return null
            if (target.requiresOwner && owner.isNullOrBlank()) return null
            return target
        }

        /** Null for anything this build does not recognise: an extra is untrusted input like any other. */
        fun decode(value: String?): InboxTarget? = when {
            value == null -> null
            value == "friends" -> Friends
            value == "bag" -> Bag
            value.startsWith("game:") && value.length > "game:".length -> Game(value.removePrefix("game:"))
            // Only a well-formed claim address: the player is opened on it.
            value.startsWith("clip:") -> value.removePrefix("clip:")
                .takeIf { SkativeClaim.parseAddress(it)?.first == SkativeClaim.KIND }
                ?.let(::FriendClip)
            else -> null
        }
    }
}

/**
 * One thing that is new for the rider since they last looked, as the
 * notification would say it.
 *
 * [key] is stable for the same thing and different for the next thing:
 * `game:<id>:<move count>`, `offer:<id>`, `vouch:<id>`, `suggestion:<id>`.
 * That is all the ledger ever remembers.
 */
data class InboxItem(
    val key: String,
    /** The whole line: names are already resolved. */
    val title: String,
    val target: InboxTarget,
)

/**
 * Somewhere the inbox check looks for things to tell the rider about.
 *
 * [InboxNotifier] is given a list of these and knows nothing about what any
 * of them reads, so a new kind of thing is one new implementation and one
 * entry in the list the container builds.
 */
interface InboxSource {
    /** What is currently waiting for [me] (lower-case pubkey), whether or not it was told before. */
    suspend fun items(me: String, now: Long): List<InboxItem>
}

/** How many held gift wraps are waiting for [me]: counted without opening any. */
fun interface HeldWrapCounter {
    suspend fun count(me: String): Int
}

/** The words of the notifications that are not one item's own. */
object InboxCopy {
    const val CHANNEL_NAME = "From friends"

    /** All the lock screen shows of any inbox notification. */
    const val LOCK_SCREEN = "Something new in Skative"

    /** [word] is the game's own (§19b): SKATE, SCOOT, BIKE, or whatever the challenger chose. */
    fun yourMove(friendName: String, word: String) = "Your move in $word with $friendName"
    fun sentClip(friendName: String) = "$friendName sent you a clip"
    fun vouched(friendName: String, trick: String) = "$friendName vouched your $trick"

    /** For the suggestions source, when it lands: "<name> wants to see: <trick>". */
    fun wantsToSee(friendName: String, trick: String) = "$friendName wants to see: $trick"

    fun summary(count: Int) = "$count new things in Skative"

    const val HELD_WRAPS = "Something from a friend is waiting. Open Skative, with My Signet on, to see it."
}
