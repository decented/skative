package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Context
import dev.forgesworn.skative.core.ContextCategory
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.protocol.TrickSuggestion
import dev.forgesworn.skative.social.SentSuggestion
import dev.forgesworn.skative.social.SuggestionState
import dev.forgesworn.skative.social.SuggestionsRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The "Suggest a trick" sheet's rules, and how a sent suggestion reads (§36b). */
class SuggestDraftTest {

    private val catalogue = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport("skate", "Skateboarding", 1, ""),
        contexts = listOf(
            Context("flat", "Flat", category = ContextCategory.FLAT),
            Context("ledge", "Ledge", category = ContextCategory.STREET),
        ),
        modifiers = emptyList(),
        tricks = listOf(
            Trick("kickflip", "Kickflip", family = "flip", difficulty = 3, description = "", contexts = listOf("ledge", "flat")),
            Trick("ollie", "Ollie", family = "pop", difficulty = 1, description = "", contexts = emptyList()),
            Trick("ghost", "Ghost", family = "pop", difficulty = 1, description = "", contexts = listOf("nowhere")),
        ),
        progressions = emptyList(),
    )

    private val draft = SuggestDraft(Sport.SKATE)

    @Test
    fun `a trick brings its first context and no modifiers`() {
        val picked = draft.withModifierToggled("switch").withTrick(catalogue.trick("kickflip")!!, catalogue)

        assertEquals("kickflip", picked.trickId)
        assertEquals("Kickflip", picked.query)
        assertEquals("ledge", picked.contextId)
        assertTrue(picked.modifierIds.isEmpty())
    }

    @Test
    fun `a trick with no contexts of its own takes the sports first`() {
        assertEquals("flat", draft.withTrick(catalogue.trick("ollie")!!, catalogue).contextId)
        assertEquals("flat", draft.withTrick(catalogue.trick("ghost")!!, catalogue).contextId)
    }

    @Test
    fun `typing something else un-picks the trick, typing its own name does not`() {
        val picked = draft.withTrick(catalogue.trick("kickflip")!!, catalogue).withModifierToggled("switch")

        assertEquals("kickflip", picked.withQuery("Kickflip", "Kickflip").trickId)
        val retyped = picked.withQuery("Kick", "Kickflip")
        assertNull(retyped.trickId)
        assertEquals("", retyped.contextId)
        assertTrue(retyped.modifierIds.isEmpty())
    }

    @Test
    fun `a different sport starts the trick again and keeps the note`() {
        val picked = draft.withTrick(catalogue.trick("kickflip")!!, catalogue).withNote("go on")
        val other = picked.withSport(Sport.BMX)

        assertEquals(Sport.BMX, other.sport)
        assertNull(other.trickId)
        assertEquals("go on", other.note)
        assertEquals(picked, picked.withSport(Sport.SKATE))
    }

    @Test
    fun `modifiers toggle on and off`() {
        val on = draft.withModifierToggled("switch").withModifierToggled("fakie-out")
        assertEquals(setOf("switch", "fakie-out"), on.modifierIds)
        assertEquals(setOf("fakie-out"), on.withModifierToggled("switch").modifierIds)
    }

    @Test
    fun `the note stops at what the wire carries`() {
        val long = "x".repeat(TrickSuggestion.MAX_NOTE + 30)
        val cut = draft.withNote(long)

        assertEquals(TrickSuggestion.MAX_NOTE, cut.note.length)
        assertEquals(0, cut.noteLeft)
        assertEquals(TrickSuggestion.MAX_NOTE - 3, draft.withNote("abc").noteLeft)
    }

    @Test
    fun `the note counts an emoji once and never splits it`() {
        val text = "🛹".repeat(TrickSuggestion.MAX_NOTE + 5)
        val cut = draft.withNote(text)

        assertEquals(TrickSuggestion.MAX_NOTE, cut.note.codePointCount(0, cut.note.length))
        assertEquals(0, cut.noteLeft)
    }

    @Test
    fun `send waits for a trick`() {
        assertEquals(SendGate.NeedsTrick, draft.gate(waiting = 0))
        assertEquals(SendGate.Ready, draft.withTrick(catalogue.trick("kickflip")!!, catalogue).gate(waiting = 0))
    }

    @Test
    fun `send is refused at the limit however ready the draft is, and says how many are waiting`() {
        val ready = draft.withTrick(catalogue.trick("kickflip")!!, catalogue)
        val limit = SuggestionsRepository.MAX_WAITING_PER_FRIEND

        assertEquals(SendGate.Ready, ready.gate(limit - 1))
        assertEquals(SendGate.AtLimit(limit), ready.gate(limit))
        assertEquals(SendGate.AtLimit(limit + 1), ready.gate(limit + 1))
        assertEquals(SendGate.AtLimit(limit), draft.gate(limit))
    }

    private fun sent(state: SuggestionState, landedAt: Long? = null, stale: Boolean = false) = SentSuggestion(
        id = "s", toPubkey = "f", sport = Sport.SKATE, trickId = "kickflip", contextId = "flat",
        modifierIds = emptyList(), note = "", state = state, createdAt = 100, landedAt = landedAt, stale = stale,
    )

    @Test
    fun `a sent row says waiting, landed with a date, or that it never went`() {
        val date = { ms: Long -> "day-$ms" }

        assertEquals(SentLine.Waiting, SentSuggestions.lineFor(sent(SuggestionState.SENT), date))
        assertEquals(SentLine.Landed("day-5000"), SentSuggestions.lineFor(sent(SuggestionState.LANDED, 5000), date))
        assertEquals(SentLine.Landed("day-100000"), SentSuggestions.lineFor(sent(SuggestionState.LANDED, null), date))
        assertEquals(SentLine.DidNotSend, SentSuggestions.lineFor(sent(SuggestionState.FAILED), date))
        assertEquals(SentLine.NoWord, SentSuggestions.lineFor(sent(SuggestionState.SENT, stale = true), date))
    }
}
