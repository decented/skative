package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.core.EventDay
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A lesson at a park used to be drawn twice: once under "What's on", once
 * under "Coaching here" (both from [SpotDetailUiState.events]), with the
 * identical `LazyColumn` key -- which crashed the page on open (review round
 * 6, P1). [SpotDetailUiState.whatsOnEvents] is [SpotDetailUiState.events]
 * with [SpotDetailUiState.lessonsHere] subtracted, so the two lists that feed
 * the two sections share no address by construction.
 */
class SpotDetailUiStateTest {

    private fun event(id: String, type: String?) = SpotEvent(
        address = "31922:pubkey:$id",
        id = id,
        authorPubkey = "pubkey",
        title = id,
        whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 15)),
        type = type,
    )

    @Test
    fun `whats-on and coaching-here share no address`() {
        val jam = event("jam", EventVocabulary.TYPE_JAM)
        val lesson = event("beginners-lesson", EventVocabulary.TYPE_LESSON)
        val state = SpotDetailUiState(
            events = EventListing(
                upcoming = listOf(EventDay(LocalDate.of(2026, 9, 15), listOf(jam, lesson))),
                past = emptyList(),
            ),
        )

        val whatsOnAddresses = state.whatsOnEvents.flatMap { it.events }.map { it.address }.toSet()
        val lessonAddresses = state.lessonsHere.map { it.address }.toSet()

        assertTrue(lessonAddresses.isNotEmpty(), "the fixture must actually have a lesson")
        assertTrue(
            whatsOnAddresses.intersect(lessonAddresses).isEmpty(),
            "what's-on must not repeat an address already shown under Coaching here",
        )
        assertEquals(setOf(jam.address), whatsOnAddresses)
        assertEquals(setOf(lesson.address), lessonAddresses)
    }

    @Test
    fun `a day left with only a lesson is dropped, not drawn empty`() {
        val lesson = event("only-lesson", EventVocabulary.TYPE_LESSON)
        val state = SpotDetailUiState(
            events = EventListing(
                upcoming = listOf(EventDay(LocalDate.of(2026, 9, 15), listOf(lesson))),
                past = emptyList(),
            ),
        )

        assertTrue(state.whatsOnEvents.isEmpty())
    }

    @Test
    fun `a park with no lesson is unaffected`() {
        val jam = event("jam", EventVocabulary.TYPE_JAM)
        val demo = event("demo", EventVocabulary.TYPE_DEMO)
        val state = SpotDetailUiState(
            events = EventListing(
                upcoming = listOf(EventDay(LocalDate.of(2026, 9, 15), listOf(jam, demo))),
                past = emptyList(),
            ),
        )

        assertEquals(listOf(jam, demo), state.whatsOnEvents.single().events)
    }
}
