package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * §21c's contact gate was wired only on the spot page's "Coaching here" list
 * (`SpotDetailViewModel.contactAllowed`, honoured in `SpotDetailScreen`); a
 * coach's actual booking route -- §21b's "a coach publishes a lesson as a
 * NIP-52 event at a spot" -- carried an ungated `urls` link and an ungated
 * "Open <host>" button, one tap away via Spots -> Events -> the listing
 * (review round 6, P2).
 *
 * [EventDetailUiState.contactGated] is now what [EventDetailViewModel]
 * derives from `FeedGateway.coachContact` and [SpotEvent.isCoachContact],
 * and what the screen reads before showing any of `event.urls`, the "Open
 * <host>" button or the source chip. Alongside the existing
 * `DependantRsvpTest`, this is the other half of §21c.
 */
class DependantContactTest {

    private fun event(type: String?, topic: String? = null) = SpotEvent(
        address = "31922:pubkey:id",
        id = "id",
        authorPubkey = "pubkey",
        title = "A session",
        whenIs = EventWhen.OnDates(LocalDate.of(2026, 9, 15)),
        type = type,
        topic = topic,
        urls = listOf("https://coach.example.com/book"),
    )

    @Test
    fun `a lesson under a stage that does not allow contact exposes no outbound link`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_LESSON),
            contactAllowed = false,
        )

        assertTrue(state.contactGated)
    }

    @Test
    fun `a coach-education workshop is gated the same way`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_WORKSHOP, topic = EventVocabulary.TOPIC_COACHING),
            contactAllowed = false,
        )

        assertTrue(state.contactGated, "workshop with topic = coaching is a coach's booking route too")
    }

    @Test
    fun `a workshop about something other than coaching is not gated`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_WORKSHOP, topic = EventVocabulary.TOPIC_ART),
            contactAllowed = false,
        )

        assertFalse(state.contactGated)
    }

    @Test
    fun `a jam is never gated, whatever the identity`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_JAM),
            contactAllowed = false,
        )

        assertFalse(state.contactGated)
    }

    @Test
    fun `a lesson is not gated once contact is allowed`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_LESSON),
            contactAllowed = true,
        )

        assertFalse(state.contactGated)
    }

    @Test
    fun `no event loaded yet is never gated`() {
        val state = EventDetailUiState(event = null, contactAllowed = false)

        assertFalse(state.contactGated)
    }

    // ---- review M16: the type is the publisher's choice -------------------

    @Test
    fun `a stranger's jam is gated for a dependant, words and links both`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_JAM),
            contactAllowed = false,
            authorTrusted = false,
        )

        assertTrue(state.contactGated, "a lesson relabelled as a jam is still a stranger's link")
        assertTrue(state.descriptionHidden)
    }

    @Test
    fun `a stranger's jam is shown whole once contact is allowed`() {
        val state = EventDetailUiState(
            event = event(type = EventVocabulary.TYPE_JAM),
            contactAllowed = true,
            authorTrusted = false,
        )

        assertFalse(state.contactGated)
        assertFalse(state.descriptionHidden)
    }

    @Test
    fun `a friend or verified owner's jam is not hidden from a dependant`() {
        val friend = "f".repeat(64)
        val jam = event(type = EventVocabulary.TYPE_JAM).copy(authorPubkey = friend)
        assertTrue(EventTrust.trustedAuthor(jam, me = "a".repeat(64), friends = setOf(friend)))
        assertTrue(EventTrust.trustedAuthor(jam.copy(authorPubkey = "b".repeat(64), official = true), "a".repeat(64), emptySet()))
        assertFalse(EventTrust.trustedAuthor(jam.copy(authorPubkey = "b".repeat(64)), "a".repeat(64), setOf(friend)))
    }

    @Test
    fun `only https links are offered`() {
        assertTrue(EventTrust.isOpenable("https://coach.example.com/book"))
        assertFalse(EventTrust.isOpenable("http://coach.example.com/book"))
        assertFalse(EventTrust.isOpenable("intent://scan#Intent;scheme=zxing;end"))
        assertFalse(EventTrust.isOpenable("tel:0123"))
        assertFalse(EventTrust.isOpenable("coach.example.com"))
    }

    @Test
    fun `a muted host's events are not listed`() {
        val muted = "c".repeat(64)
        val events = listOf(event(type = EventVocabulary.TYPE_JAM).copy(authorPubkey = muted.uppercase()), event(type = null))

        assertEquals(listOf("pubkey"), EventTrust.withoutMuted(events, setOf(muted)).map { it.authorPubkey })
    }
}
