package dev.forgesworn.skative.ui.home

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.Modifier
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.social.shortIdentifier
import dev.forgesworn.skative.social.IncomingSuggestion
import dev.forgesworn.skative.social.SuggestionState
import dev.forgesworn.skative.core.ModifierGroup
import dev.forgesworn.skative.core.Suggestion
import dev.forgesworn.skative.core.SuggestionKind
import dev.forgesworn.skative.core.Trick
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a suggestion card is called and what its menu offers. */
class SuggestionCardsTest {

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport("skate", "Skateboarding", 1, ""),
        contexts = listOf(
            Context("flat", "Flat", category = ContextCategory.FLAT),
            Context("ledge", "Ledge", category = ContextCategory.STREET),
        ),
        modifiers = listOf(
            Modifier("switch", "Switch", ModifierGroup.STANCE, 1, ""),
            Modifier("fakie-out", "Fakie out", ModifierGroup.LANDING, 1, ""),
        ),
        tricks = listOf(Trick("kickflip", "Kickflip", family = "flip", difficulty = 3, description = "", contexts = listOf("flat", "ledge"))),
        progressions = emptyList(),
    )

    private fun suggestion(
        kind: SuggestionKind,
        contextId: String = "ledge",
        modifierIds: List<String> = emptyList(),
    ) = Suggestion(
        kind = kind,
        trickId = "kickflip",
        trickName = "Kickflip",
        contextId = contextId,
        contextName = catalogue.context(contextId)!!.name,
        modifierIds = modifierIds,
        reason = "",
    )

    @Test
    fun `the title carries the modifiers and the context`() {
        assertEquals("Kickflip · Ledge", SuggestionCards.title(catalogue, suggestion(SuggestionKind.NEW_CONTEXT)))
        assertEquals(
            "Switch Kickflip · Flat",
            SuggestionCards.title(catalogue, suggestion(SuggestionKind.NEW_MODIFIER, "flat", listOf("switch"))),
        )
        assertEquals(
            "Switch Kickflip fakie out · Ledge",
            SuggestionCards.title(catalogue, suggestion(SuggestionKind.NEW_MODIFIER, "ledge", listOf("fakie-out", "switch"))),
        )
    }

    @Test
    fun `a suggestion can hide its trick, and its context unless that is flat`() {
        assertEquals(
            listOf(
                SuggestionAction.HideTrick("kickflip", "Kickflip"),
                SuggestionAction.HideContext("ledge", "Ledge"),
            ),
            SuggestionCards.actions(catalogue, suggestion(SuggestionKind.PROGRESSION)),
        )
        assertEquals(
            listOf(SuggestionAction.HideTrick("kickflip", "Kickflip")),
            SuggestionCards.actions(catalogue, suggestion(SuggestionKind.NEW_CONTEXT, "flat")),
        )
    }

    @Test
    fun `a working on card can only be stopped`() {
        assertEquals(
            listOf(SuggestionAction.StopWorking("kickflip", "ledge")),
            SuggestionCards.actions(catalogue, suggestion(SuggestionKind.WORKING_ON)),
        )
    }

    @Test
    fun `a card without a menu has no actions`() {
        val card = SuggestionCards.card(catalogue, suggestion(SuggestionKind.ALMOST_IN_BAG), withMenu = false)
        assertEquals(emptyList(), card.actions)
        assertEquals("Kickflip · Ledge", card.title)
        assertEquals(2, SuggestionCards.card(catalogue, suggestion(SuggestionKind.PROGRESSION), withMenu = true).actions.size)
    }

    // ---- friends' suggestions (§36b) ---------------------------------------

    private fun incoming(
        id: String,
        from: String = "sam",
        createdAt: Long = 100,
        state: SuggestionState = SuggestionState.NEW,
        sport: Sport = Sport.SKATE,
        note: String = "",
    ) = IncomingSuggestion(
        id = id, fromPubkey = from, sport = sport, trickId = "kickflip", contextId = "ledge",
        modifierIds = listOf("switch"), note = note, state = state, createdAt = createdAt,
    )

    private fun cards(vararg suggestions: IncomingSuggestion, names: Map<String, String> = mapOf("sam" to "Sam")) =
        SuggestionCards.friendCards(catalogue, Sport.SKATE, suggestions.toList(), names)

    @Test
    fun `at most two a sport, newest first`() {
        val result = cards(incoming("old", createdAt = 1), incoming("new", createdAt = 3), incoming("mid", createdAt = 2))

        assertEquals(listOf("new", "mid"), result.map { it.suggestion.id })
    }

    @Test
    fun `another sport's suggestion, and one no longer open, is not drawn`() {
        val result = cards(
            incoming("bmx", sport = Sport.BMX),
            incoming("gone", state = SuggestionState.DISMISSED),
            incoming("landed", state = SuggestionState.LANDED),
            incoming("open"),
        )
        assertEquals(listOf("open"), result.map { it.suggestion.id })
    }

    @Test
    fun `the card names the friend, the variant and the note, and a taken one reads taken`() {
        val taken = SuggestionCards.friendCardUi(cards(incoming("a", note = "bet you can", state = SuggestionState.TAKEN)).single(), "Sam wants to see:")

        assertEquals("Sam wants to see:", taken.title)
        assertEquals("Switch Kickflip on Ledge", taken.suggestion.reason)
        assertEquals("bet you can", taken.friend!!.note)
        assertEquals(true, taken.friend!!.taken)
        assertEquals(false, SuggestionCards.friendCardUi(cards(incoming("b")).single(), "t").friend!!.taken)
    }

    @Test
    fun `a new suggestion's menu is take it on, make it a game, dismiss, mute`() {
        val actions = cards(incoming("a")).single().actions

        assertEquals(
            listOf(
                SuggestionAction.TakeOn("a"),
                SuggestionAction.MakeGame("a", "sam", Sport.SKATE),
                SuggestionAction.DismissFriend("a"),
                SuggestionAction.MuteFriend("sam", "Sam"),
            ),
            actions,
        )
    }

    @Test
    fun `a taken suggestion is not offered take it on again`() {
        val actions = cards(incoming("a", state = SuggestionState.TAKEN)).single().actions

        assertEquals(listOf("MakeGame", "DismissFriend", "MuteFriend"), actions.map { it::class.simpleName })
    }

    @Test
    fun `someone who is no longer a friend still shows, by a fallback name, and cannot be made a game`() {
        val card = cards(incoming("a", from = "gone"), names = emptyMap()).single()

        assertEquals(shortIdentifier("gone"), card.friendName)
        assertEquals(listOf("TakeOn", "DismissFriend", "MuteFriend"), card.actions.map { it::class.simpleName })
    }

    @Test
    fun `friends' cards come ahead of working on`() {
        val working = SuggestionCards.card(catalogue, suggestion(SuggestionKind.WORKING_ON), withMenu = true)
        val progression = SuggestionCards.card(catalogue, suggestion(SuggestionKind.PROGRESSION), withMenu = true)
        val friends = cards(incoming("a"), incoming("b", createdAt = 200)).map { SuggestionCards.friendCardUi(it, "x") }

        val upNext = SuggestionCards.upNext(friends, listOf(working, progression))

        assertEquals(
            listOf(SuggestionKind.FRIEND_SUGGESTED, SuggestionKind.FRIEND_SUGGESTED, SuggestionKind.WORKING_ON, SuggestionKind.PROGRESSION),
            upNext.map { it.suggestion.kind },
        )
    }

    @Test
    fun `two friends suggesting the same variant are two rows with two keys`() {
        val both = cards(incoming("a", from = "sam"), incoming("b", from = "kit"), names = mapOf("sam" to "Sam", "kit" to "Kit"))
            .map { SuggestionCards.friendCardUi(it, "x") }

        assertEquals(2, both.map { it.rowKey }.toSet().size)
        assertEquals(both[0].suggestion.trickId, both[1].suggestion.trickId)
    }
}
