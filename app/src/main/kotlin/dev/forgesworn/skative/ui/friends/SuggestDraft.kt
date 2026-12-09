package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.protocol.TrickSuggestion
import dev.forgesworn.skative.social.SentSuggestion
import dev.forgesworn.skative.social.SuggestionState
import dev.forgesworn.skative.social.SuggestionsRepository

/** Whether "Send" can go, and if not why (§36b "Sending"). */
sealed interface SendGate {
    data object Ready : SendGate

    /** No trick has been picked yet. */
    data object NeedsTrick : SendGate

    /** [waiting] suggestions are already waiting with this friend: the limit. */
    data class AtLimit(val waiting: Int) : SendGate
}

/**
 * What the rider has put in the "Suggest a trick" sheet so far.
 *
 * Pure, so the rules (a new sport starts again, a trick brings its first
 * context, the note stops at what the wire carries) are testable off a phone.
 * The trick is held as an id and the query separately: the field shows the
 * query while the rider types, and the chosen trick's name once picked.
 */
data class SuggestDraft(
    val sport: Sport,
    val query: String = "",
    val trickId: String? = null,
    val contextId: String = "",
    val modifierIds: Set<String> = emptySet(),
    val note: String = "",
) {
    /** A different sport: the trick, context and modifiers were another catalogue's, so they go; the note stays. */
    fun withSport(next: Sport): SuggestDraft =
        if (next == sport) this else SuggestDraft(sport = next, note = note)

    /** Typing in the trick field drops a chosen trick, unless the text is still its name. */
    fun withQuery(text: String, chosenName: String?): SuggestDraft =
        if (trickId != null && text != chosenName) {
            copy(query = text, trickId = null, contextId = "", modifierIds = emptySet())
        } else {
            copy(query = text)
        }

    /** Picks [trick] with its first context, and no modifiers. */
    fun withTrick(trick: Trick, catalogue: Catalogue): SuggestDraft = copy(
        query = trick.name,
        trickId = trick.id,
        contextId = defaultContext(trick, catalogue),
        modifierIds = emptySet(),
    )

    fun withContext(id: String): SuggestDraft = copy(contextId = id)

    fun withModifierToggled(id: String): SuggestDraft =
        copy(modifierIds = if (id in modifierIds) modifierIds - id else modifierIds + id)

    /** The note, cut to [TrickSuggestion.MAX_NOTE] characters (code points, as the wire counts them). */
    fun withNote(text: String): SuggestDraft = copy(note = cutNote(text))

    /** Characters left in the note. */
    val noteLeft: Int get() = TrickSuggestion.MAX_NOTE - note.codePointCount(0, note.length)

    fun gate(waiting: Int): SendGate = when {
        waiting >= SuggestionsRepository.MAX_WAITING_PER_FRIEND -> SendGate.AtLimit(waiting)
        trickId == null -> SendGate.NeedsTrick
        else -> SendGate.Ready
    }

    companion object {
        /** The trick's own first context, else the sport's first, else none. */
        fun defaultContext(trick: Trick, catalogue: Catalogue): String =
            trick.contexts.firstOrNull { catalogue.context(it) != null }
                ?: catalogue.contexts.firstOrNull()?.id
                ?: ""

        fun cutNote(text: String): String =
            if (text.codePointCount(0, text.length) <= TrickSuggestion.MAX_NOTE) text
            else text.substring(0, text.offsetByCodePoints(0, TrickSuggestion.MAX_NOTE))
    }
}

/** How a row in "Your suggestions to <name>" reads, apart from its words. */
sealed interface SentLine {
    data object Waiting : SentLine

    /** Sent more than a month ago and never answered. */
    data object NoWord : SentLine

    data class Landed(val onDate: String) : SentLine
    data object DidNotSend : SentLine
}

object SentSuggestions {

    /**
     * "Waiting" (or "No word yet" once it is stale), "Landed it on <date>", or (a send that never went out) "Didn't send".
     * [dateOf] turns the friend's landing time (ms) into the date to show.
     */
    fun lineFor(suggestion: SentSuggestion, dateOf: (Long) -> String): SentLine = when (suggestion.state) {
        SuggestionState.LANDED -> SentLine.Landed(dateOf(suggestion.landedAt ?: (suggestion.createdAt * 1000)))
        SuggestionState.FAILED -> SentLine.DidNotSend
        else -> if (suggestion.stale) SentLine.NoWord else SentLine.Waiting
    }
}
