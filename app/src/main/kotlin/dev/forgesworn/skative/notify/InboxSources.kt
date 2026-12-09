package dev.forgesworn.skative.notify

import dev.forgesworn.skative.core.GameWords
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.protocol.ClipOffer
import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.IncomingSuggestion
import dev.forgesworn.skative.social.SuggestionState
import dev.forgesworn.skative.social.VouchStorage

/**
 * Names for the notification lines: [dev.forgesworn.skative.social.Friend.displayName]
 * for a friend, the short npub form for anybody else (a public vouch can come
 * from a stranger).
 */
internal class NameLookup private constructor(private val byPubkey: Map<String, String>) {
    /** The friend's name, or null for somebody who is not (or is no longer) a friend. */
    fun friendName(pubkey: String): String? = byPubkey[pubkey.lowercase()]

    fun nameOf(pubkey: String): String =
        byPubkey[pubkey.lowercase()] ?: (Nip19.encodeNpub(pubkey.lowercase()).take(12) + "…")

    companion object {
        suspend fun of(friends: FriendsRepository) =
            NameLookup(friends.friends().associate { it.pubkey.lowercase() to it.displayName })
    }
}

/** Games where it is the rider's move and something has been played: "Your move in <word> with <name>". */
class GamesSource(
    private val games: suspend () -> List<GameWithState>,
    private val friends: FriendsRepository,
) : InboxSource {
    override suspend fun items(me: String, now: Long): List<InboxItem> {
        val names = NameLookup.of(friends)
        return games().mapNotNull { game ->
            val state = game.state
            // Nothing played yet means the rider's own fresh challenge (the
            // challenger sets first); there is nothing in it to be told about.
            val countedMoves = state.moves.count { it.counted }
            if (game.over || !state.isTurnOf(me) || countedMoves == 0) return@mapNotNull null
            InboxItem(
                key = "game:${game.id}:$countedMoves",
                title = InboxCopy.yourMove(names.nameOf(game.game.otherRider(me)), GameWords.displayName(game.game)),
                target = InboxTarget.Game(game.id),
            )
        }
    }
}

/** Pending clip offers: "<name> sent you a clip". */
class OffersSource(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
) : InboxSource {
    override suspend fun items(me: String, now: Long): List<InboxItem> {
        val names = NameLookup.of(friends)
        return db.clipOfferDao().pending(nowSeconds = now / 1000, expirySeconds = ClipOffer.EXPIRY_SECONDS)
            .map { offer ->
                InboxItem(
                    key = "offer:${offer.id}",
                    title = InboxCopy.sentClip(names.nameOf(offer.filmerPubkey)),
                    target = InboxTarget.Friends,
                )
            }
    }
}

/** Vouches from other riders on the rider's claims: "<name> vouched your <trick>". */
class VouchesSource(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
) : InboxSource {
    override suspend fun items(me: String, now: Long): List<InboxItem> {
        val names = NameLookup.of(friends)
        return db.vouchDao().onClaimsOf(me, LIMIT)
            .filter { VouchStorage.isActive(it, now / 1000) }
            .mapNotNull { vouch ->
                val claimId = vouch.claimAddress.substringAfterLast(':')
                // A vouch on a move in a game is the opponent accepting it by
                // moving; the game's own "your move" already says so.
                if (db.gameMoveDao().byClaim(claimId) != null) return@mapNotNull null
                val trick = db.claimDao().byId(claimId)?.claim?.label ?: return@mapNotNull null
                InboxItem(
                    key = "vouch:${vouch.id}",
                    title = InboxCopy.vouched(names.nameOf(vouch.voucherPubkey), trick),
                    target = InboxTarget.Friends,
                )
            }
    }

    private companion object {
        const val LIMIT = 200
    }
}

/**
 * Tricks friends have suggested that the rider has not looked at yet:
 * "<name> wants to see: <trick>". [incoming] is every open suggestion across
 * the rider's enabled sports, muted suggesters already left out upstream; only
 * the NEW ones are news. A suggester who is no longer a friend is "A friend".
 */
class SuggestionsSource(
    private val incoming: suspend () -> List<IncomingSuggestion>,
    private val friends: FriendsRepository,
    /** The variant as the catalogue names it ([dev.forgesworn.skative.core.ClaimLabel]). */
    private val label: suspend (IncomingSuggestion) -> String,
) : InboxSource {
    override suspend fun items(me: String, now: Long): List<InboxItem> {
        val names = NameLookup.of(friends)
        return incoming().filter { it.state == SuggestionState.NEW }.map { suggestion ->
            InboxItem(
                key = "suggestion:${suggestion.id}",
                title = InboxCopy.wantsToSee(names.friendName(suggestion.fromPubkey) ?: "A friend", label(suggestion)),
                target = InboxTarget.Bag,
            )
        }
    }
}
