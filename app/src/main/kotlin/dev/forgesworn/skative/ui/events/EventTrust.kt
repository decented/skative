package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.protocol.SkativeCalendar

/**
 * Who an event's words and links may reach (review M16).
 *
 * An event is something any stranger can publish into a region, so without
 * these rules the Events tab was a way to put a stranger's text and links in
 * front of a child. The coach-contact gate keyed on the event's own `type`,
 * which the publisher chooses: a lesson relabelled as a jam walked straight
 * through it.
 */
internal object EventTrust {

    /**
     * Whether this device has a reason to trust [event]'s author: the rider
     * themselves, a friend, the Skative calendar's own key, or a verified owner
     * of the spot it is at ([SpotEvent.official]).
     */
    fun trustedAuthor(event: SpotEvent, me: String, friends: Set<String>): Boolean {
        val author = event.authorPubkey.lowercase()
        return author == me.lowercase() ||
            author in friends ||
            SkativeCalendar.isCalendarKey(event.authorPubkey) ||
            event.official
    }

    /**
     * Whether a dependant ([contactAllowed] false) is kept from this event's
     * description and links: always for a stranger's event, whatever type it
     * claims to be, and for a coach's lesson as §21c always said.
     */
    fun gated(event: SpotEvent, contactAllowed: Boolean, trusted: Boolean): Boolean =
        !contactAllowed && (!trusted || event.isCoachContact)

    /** Whether the description is held back: a stranger's words, to a dependant. */
    fun textHidden(contactAllowed: Boolean, trusted: Boolean): Boolean = !contactAllowed && !trusted

    /**
     * Whether [url] may be offered as a link at all. `https` only: an event's
     * URL is whatever its publisher typed, and `intent:`, `tel:`, `sms:` or a
     * plain-text `http:` page are not things a tap on an event should open.
     */
    fun isOpenable(url: String): Boolean = url.trim().startsWith("https://", ignoreCase = true)

    /** The events whose authors the rider has not muted (NIP-51, §14). */
    fun withoutMuted(events: List<SpotEvent>, muted: Set<String>): List<SpotEvent> {
        if (muted.isEmpty()) return events
        val lower = muted.mapTo(HashSet()) { it.lowercase() }
        return events.filterNot { it.authorPubkey.lowercase() in lower }
    }
}
