package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.RsvpAnswer
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.protocol.EventSchedule
import dev.forgesworn.skative.protocol.RsvpStatus
import dev.forgesworn.skative.protocol.SkativeEvent
import dev.forgesworn.skative.protocol.SkativeEventType
import dev.forgesworn.skative.protocol.SkativeSpot
import dev.forgesworn.skative.protocol.SkativeRsvp
import java.time.Instant
import java.time.LocalDate

/**
 * The local [SpotEvent] as the NIP-52 calendar event of decisions-v0.2 §13,
 * and back again.
 *
 * The same shape [SpotWire] has for spots, and for the same reason: the
 * protocol type is the wire and the core type is what the screens and the
 * database share, and neither should have to know the other's spelling.
 *
 * Two things this mapping is careful about:
 *
 * - the **schedule**. A date-based event's `start` is `YYYY-MM-DD` and a
 *   time-based one's is unix seconds, and the two never mix; the sealed types
 *   on both sides make that structural rather than a convention;
 * - **`official`** is not on the wire and is not read back from it. It is a
 *   fact about the author against the spot's verified owners *now*, which is
 *   the repository's to decide -- an event carrying its own "I am official"
 *   flag would be a claim anybody could make about themselves.
 */
object EventWire {

    fun toRecord(event: SpotEvent): SkativeEvent = SkativeEvent(
        id = event.id,
        title = event.title,
        schedule = event.whenIs.toSchedule(),
        type = SkativeEventType.fromTag(event.type),
        sports = event.sports,
        spotId = event.spotId,
        spotAddress = event.spotAddress,
        geohash = event.geohash,
        location = event.location,
        summary = event.summary,
        image = event.image,
        urls = event.urls,
        prices = event.prices.map { SkativeSpot.Price(it.label, it.amount, it.currency) },
        audiences = event.audiences,
        source = event.source,
        series = event.series,
        topic = event.topic,
        fundedBy = event.fundedBy,
        weatherDependent = event.weatherDependent,
        status = event.status,
        cancelReason = event.statusReason,
        description = event.description,
    )

    fun toEvent(
        record: SkativeEvent,
        authorPubkey: String,
        createdAt: Long,
        pending: Boolean = false,
    ): SpotEvent = SpotEvent(
        address = record.address(authorPubkey),
        id = record.id,
        authorPubkey = authorPubkey.lowercase(),
        title = record.title,
        whenIs = record.schedule.toWhen(),
        // The wire type is free text and the enum is what this build knows, so
        // an event another client calls "workshop" keeps its word rather than
        // silently becoming a session.
        type = record.type?.tagValue,
        sports = record.sports,
        spotId = record.spotId,
        spotAddress = record.spotAddress,
        geohash = record.geohash,
        location = record.location,
        summary = record.summary,
        image = record.image,
        urls = record.urls,
        prices = record.prices.map { SpotPrice(it.label, it.amount, it.currency) },
        // The audience vocabulary is closed in the app and free text on the
        // wire, so whatever arrived is kept: a chip that does not match is a
        // chip that does not select it, not a reason to lose the word.
        audiences = record.audiences,
        source = record.source,
        series = record.series,
        // §22: what a workshop is about, and who paid for it. Both free text
        // here for the same reason the type is -- a word this build does not
        // know is still a word the publisher meant.
        topic = record.topic,
        fundedBy = record.fundedBy,
        // §21b: the standing warning that this one is outdoors. A flag, not a
        // forecast -- when it actually rains the event is withdrawn (§18i).
        weatherDependent = record.weatherDependent,
        // §18i.2: the author's own word that their event is off. Read from
        // the record because only its author could have written it.
        status = record.status,
        statusReason = record.cancelReason,
        description = record.description,
        createdAt = createdAt,
        pending = pending,
    )

    /** The rider's answer as the kind 31925 of §13. */
    fun toRsvp(eventAddress: String, answer: RsvpAnswer, hostPubkey: String?, note: String = ""): SkativeRsvp =
        SkativeRsvp(
            eventAddress = eventAddress,
            status = checkNotNull(RsvpStatus.fromTag(answer.tagValue)) {
                "RsvpAnswer and RsvpStatus have drifted apart: ${answer.tagValue}"
            },
            hostPubkey = hostPubkey,
            note = note,
        )

    fun answerOf(status: RsvpStatus): RsvpAnswer? = RsvpAnswer.fromTag(status.tagValue)

    private fun EventWhen.toSchedule(): EventSchedule = when (this) {
        is EventWhen.OnDates -> EventSchedule.Dates(start.toString(), end?.toString())
        is EventWhen.AtTimes -> EventSchedule.Times(
            start = start.epochSecond,
            end = end?.epochSecond,
            startTzid = startZone,
            endTzid = endZone,
        )
    }

    private fun EventSchedule.toWhen(): EventWhen = when (this) {
        // The protocol parser has already refused anything that is not
        // `YYYY-MM-DD`, so the only way this throws is a bug there -- and a
        // date that will not parse must not become an event on the wrong day.
        is EventSchedule.Dates -> EventWhen.OnDates(LocalDate.parse(start), end?.let { LocalDate.parse(it) })
        is EventSchedule.Times -> EventWhen.AtTimes(
            start = Instant.ofEpochSecond(start),
            end = end?.let { Instant.ofEpochSecond(it) },
            startZone = startTzid,
            endZone = endTzid,
        )
    }
}
