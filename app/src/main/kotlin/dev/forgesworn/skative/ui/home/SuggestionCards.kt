package dev.forgesworn.skative.ui.home

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.Suggestion
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.SuggestionKind
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.social.IncomingSuggestion
import dev.forgesworn.skative.social.SuggestionState
import dev.forgesworn.skative.social.SuggestionsRepository

/** What the overflow menu on a suggestion card can do. */
sealed interface SuggestionAction {
    /** "Not interested in the kickflip": the trick never comes back as a suggestion. */
    data class HideTrick(val trickId: String, val trickName: String) : SuggestionAction

    /** "No ledge near me": the obstacle never comes back as a suggestion. */
    data class HideContext(val contextId: String, val contextName: String) : SuggestionAction

    /** "Stop working on this": clears the goal. */
    data class StopWorking(val trickId: String, val contextId: String) : SuggestionAction

    /** A friend's suggestion, "Take it on": sets the goal and marks it taken. */
    data class TakeOn(val suggestionId: String) : SuggestionAction

    /** "Make it a game": opens the challenge dialog for the friend, and marks it taken. */
    data class MakeGame(val suggestionId: String, val friendPubkey: String, val sport: Sport) : SuggestionAction

    /** "Dismiss": quietly; nothing is sent. */
    data class DismissFriend(val suggestionId: String) : SuggestionAction

    /** "Mute <name> for suggestions": hides their open ones and drops their next. */
    data class MuteFriend(val friendPubkey: String, val friendName: String) : SuggestionAction
}

/** What a friend's suggestion card says beyond its variant. */
data class FriendSuggestionUi(
    val suggestionId: String,
    val friendPubkey: String,
    val friendName: String,
    /** The note, without quotes; blank for none. */
    val note: String,
    /** Taken on, or made a game: the card reads "You're on it." */
    val taken: Boolean,
)

/** A suggestion as the Bag draws it: its title, and the menu it offers (empty means no menu). */
data class SuggestionCardUi(
    val suggestion: Suggestion,
    val title: String,
    val actions: List<SuggestionAction> = emptyList(),
    /** Set for a friend's suggestion, which has its own words. */
    val friend: FriendSuggestionUi? = null,
) {
    /**
     * Two friends can suggest the same variant, so a friend's card is keyed
     * by the suggestion itself, never by its trick.
     */
    val rowKey: String get() = friend?.let { "friend|${it.suggestionId}" } ?: suggestion.rowKey
}

object SuggestionCards {

    /**
     * "Switch Kickflip · Flat": the variant named as [ClaimLabel] names it
     * everywhere else, with the context after a dot as the card always had.
     */
    fun title(catalogue: Catalogue, suggestion: Suggestion): String {
        val contextName = catalogue.context(suggestion.contextId)?.name ?: suggestion.contextId
        val variant = ClaimLabel.build(catalogue, suggestion.trickId, suggestion.contextId, suggestion.modifierIds)
            .removeSuffix(" on $contextName")
        return "$variant · ${suggestion.contextName}"
    }

    fun actions(catalogue: Catalogue, suggestion: Suggestion): List<SuggestionAction> {
        if (suggestion.kind == SuggestionKind.WORKING_ON) {
            return listOf(SuggestionAction.StopWorking(suggestion.trickId, suggestion.contextId))
        }
        val flat = catalogue.context(suggestion.contextId)?.category == ContextCategory.FLAT
        return buildList {
            add(SuggestionAction.HideTrick(suggestion.trickId, suggestion.trickName))
            if (!flat) add(SuggestionAction.HideContext(suggestion.contextId, suggestion.contextName))
        }
    }

    /** [withMenu] is false for "almost in the bag" and the starters, which keep no menu. */
    fun card(catalogue: Catalogue, suggestion: Suggestion, withMenu: Boolean) = SuggestionCardUi(
        suggestion = if (suggestion.reason == "A step up from what's in your bag.") {
            suggestion.copy(reason = "")
        } else suggestion,
        title = title(catalogue, suggestion),
        actions = if (withMenu) actions(catalogue, suggestion) else emptyList(),
    )

    /**
     * The cards for what friends have suggested (§36b): newest first and at
     * most [SuggestionsRepository.CARDS_PER_SPORT] for [sport]'s own, whatever
     * the store handed over. [names] holds the friends the rider has now; a
     * suggestion from someone who is no longer one still shows with a distinguishable identifier,
     * but cannot be made into a game.
     */
    fun friendCards(
        catalogue: Catalogue,
        sport: Sport,
        incoming: List<IncomingSuggestion>,
        names: Map<String, String>,
    ): List<FriendCard> = incoming
        .filter { it.sport == sport && it.state in OPEN }
        .sortedByDescending { it.createdAt }
        .take(SuggestionsRepository.CARDS_PER_SPORT)
        .map { suggestion ->
            val name = names.entries.firstOrNull { it.key.equals(suggestion.fromPubkey, ignoreCase = true) }?.value
                ?: shortIdentifier(suggestion.fromPubkey)
            FriendCard(
                suggestion = suggestion,
                friendName = name,
                variant = ClaimLabel.build(catalogue, suggestion.trickId, suggestion.contextId, suggestion.modifierIds),
                actions = friendActions(suggestion, name, isFriend = names.keys.any { it.equals(suggestion.fromPubkey, ignoreCase = true) }),
            )
        }

    /** The menu: Take it on (until it is taken), Make it a game, Dismiss, Mute <name>. */
    fun friendActions(suggestion: IncomingSuggestion, friendName: String, isFriend: Boolean): List<SuggestionAction> =
        buildList {
            if (suggestion.state == SuggestionState.NEW) add(SuggestionAction.TakeOn(suggestion.id))
            if (isFriend) add(SuggestionAction.MakeGame(suggestion.id, suggestion.fromPubkey, suggestion.sport))
            add(SuggestionAction.DismissFriend(suggestion.id))
            add(SuggestionAction.MuteFriend(suggestion.fromPubkey, friendName))
        }

    /** A friend's card as the Bag draws it; [title] is "<name> wants to see:". */
    fun friendCardUi(card: FriendCard, title: String): SuggestionCardUi {
        val s = card.suggestion
        return SuggestionCardUi(
            suggestion = Suggestion(
                kind = SuggestionKind.FRIEND_SUGGESTED,
                trickId = s.trickId,
                trickName = card.variant,
                contextId = s.contextId,
                contextName = "",
                modifierIds = s.modifierIds,
                reason = card.variant,
            ),
            title = title,
            actions = card.actions,
            friend = FriendSuggestionUi(
                suggestionId = s.id,
                friendPubkey = s.fromPubkey,
                friendName = card.friendName,
                note = s.note,
                taken = s.state == SuggestionState.TAKEN,
            ),
        )
    }

    /** Up next: friends' cards first, then the rest as [Recommendations][dev.forgesworn.skative.core.Recommendations] ordered them (working on leads). */
    fun upNext(friends: List<SuggestionCardUi>, rest: List<SuggestionCardUi>): List<SuggestionCardUi> = friends + rest

    private val OPEN = setOf(SuggestionState.NEW, SuggestionState.TAKEN)
}

/** One friend's suggestion with its words worked out, before it is drawn. */
data class FriendCard(
    val suggestion: IncomingSuggestion,
    val friendName: String,
    /** "Switch Kickflip on Flat": the variant as [ClaimLabel] names it. */
    val variant: String,
    val actions: List<SuggestionAction>,
)
