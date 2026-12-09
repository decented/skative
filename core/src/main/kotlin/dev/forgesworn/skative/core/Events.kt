package dev.forgesworn.skative.core

import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The closed vocabularies the Events tab filters on (decisions-v0.2 §13).
 *
 * Free text on the wire, like a spot's `kind`: an event published by another
 * calendar client may say "workshop", and it is still shown -- it just does
 * not match a chip, because a chip is a promise about what it selects.
 */
object EventVocabulary {

    const val TYPE_COMP = "comp"
    const val TYPE_JAM = "jam"
    const val TYPE_DEMO = "demo"
    const val TYPE_LESSON = "lesson"
    const val TYPE_SESSION = "session"

    /**
     * §22's sixth type: something taught that is not riding tuition.
     *
     * A skateboarding design-and-engineering day, deck painting, skatepark
     * consultation training, a course on how to become a coach. Riding tuition
     * stays [TYPE_LESSON]; the difference is whether anybody gets on a board
     * to learn the thing.
     */
    const val TYPE_WORKSHOP = "workshop"

    /** The six names, in the order the chips are shown. */
    val types: List<String> = listOf(TYPE_COMP, TYPE_JAM, TYPE_DEMO, TYPE_LESSON, TYPE_SESSION, TYPE_WORKSHOP)

    const val TOPIC_ENGINEERING = "engineering"
    const val TOPIC_BUILD = "build"
    const val TOPIC_ART = "art"
    const val TOPIC_DESIGN = "design"
    const val TOPIC_COACHING = "coaching"
    const val TOPIC_OFFICIATING = "officiating"
    const val TOPIC_INCLUSION = "inclusion"

    /**
     * What a workshop is about (§22), in the order the chips are shown.
     *
     * A closed list, and deliberately a short one: §22's whole argument is
     * that these need "somewhere to go without a taxonomy nobody will
     * maintain". One topic per event, and **absent when uncertain** -- a chip
     * is a promise about what it selects, and a workshop filed under the wrong
     * one is worse for the rider looking for it than one filed under none.
     */
    val topics: List<String> = listOf(
        TOPIC_ENGINEERING,
        TOPIC_BUILD,
        TOPIC_ART,
        TOPIC_DESIGN,
        TOPIC_COACHING,
        TOPIC_OFFICIATING,
        TOPIC_INCLUSION,
    )

    /**
     * The topic chip's words.
     *
     * Said as a rider would say them rather than as the tag spells them:
     * "Board building" is what the thing is called, and "Build" on its own is
     * a word about concrete on a screen that also lists skatepark design.
     */
    fun topicLabel(value: String): String = when (value.lowercase()) {
        TOPIC_ENGINEERING -> "Engineering & STEM"
        TOPIC_BUILD -> "Board building"
        TOPIC_ART -> "Art & film"
        TOPIC_DESIGN -> "Skatepark design"
        TOPIC_COACHING -> "Coach education"
        TOPIC_OFFICIATING -> "Judging & officiating"
        TOPIC_INCLUSION -> "Inclusion & access"
        else -> label(value)
    }

    const val AUDIENCE_BEGINNERS = "beginners"
    const val AUDIENCE_WOMEN = "women"
    const val AUDIENCE_ADULTS = "adults"
    const val AUDIENCE_KIDS = "kids"
    const val AUDIENCE_MIXED = "mixed"

    /**
     * Who a session is for: decisions-v0.2 §18a's `audience` tag.
     *
     * The one filter a beginners' night or a women's night exists to be found
     * by, and the reason §18 populates the calendar at all -- a rider who has
     * never dropped in is not looking for "a session", they are looking for a
     * session that will have them.
     */
    val audiences: List<String> = listOf(
        AUDIENCE_BEGINNERS,
        AUDIENCE_WOMEN,
        AUDIENCE_ADULTS,
        AUDIENCE_KIDS,
        AUDIENCE_MIXED,
    )

    /**
     * §21c's contact gate, in the one sentence every screen that hits it
     * shows: the spot page's "Coaching here", and (review round 6, P2) a
     * lesson or a coach-education workshop reached through Events.
     *
     * One constant rather than the sentence typed out at each call site, so
     * the two screens cannot drift into saying it two different ways.
     */
    const val CONTACT_GATED_BY_SIGNET =
        "Contact links are turned off for this identity by My Signet."

    fun label(value: String): String = value.replace('-', ' ').replaceFirstChar { it.uppercase() }

    /**
     * The audience chip's words.
     *
     * "Women & girls" rather than "Women", because that is what the sessions
     * themselves are called and a fourteen-year-old reading "Women" would
     * reasonably think it was not for her. Anything this build does not know
     * falls back to [label] rather than disappearing: §18a's vocabulary is
     * closed here and free text on the wire.
     */
    fun audienceLabel(value: String): String = when (value.lowercase()) {
        AUDIENCE_BEGINNERS -> "Beginners"
        AUDIENCE_WOMEN -> "Women & girls"
        AUDIENCE_ADULTS -> "Adults"
        AUDIENCE_KIDS -> "Kids"
        AUDIENCE_MIXED -> "Mixed"
        else -> label(value)
    }
}

/**
 * Whether the rider is coming, as the app holds it.
 *
 * Mirrors NIP-52's three answers rather than collapsing them to a yes/no: a
 * head count that cannot tell "no" from "maybe" is a head count a park cannot
 * order pizza on.
 */
enum class RsvpAnswer(val tagValue: String, val label: String) {
    GOING("accepted", "Going"),
    MAYBE("tentative", "Maybe"),
    NOT_GOING("declined", "Not going"),
    ;

    companion object {
            fun fromTag(value: String?): RsvpAnswer? = entries.firstOrNull { it.tagValue == value }
    }
}

/**
 * When an event happens.
 *
 * Two shapes, because NIP-52 has two kinds and the difference is real. A jam
 * "on Saturday the 12th" ([OnDates]) is on Saturday the 12th wherever the
 * reader is standing -- it carries no time of day and no zone, and rendering
 * it through a zone would put it on the 11th for somebody. A session at
 * 18:00 ([AtTimes]) is an *instant*, and a rider reading it in Madrid has to
 * see 19:00 or they will miss it.
 *
 * Modelling this as one class with nullable everything would let a caller
 * build the record that means both, which is the record that means nothing.
 */
sealed interface EventWhen {

    /** Kind 31922: whole days. [end] is exclusive, as NIP-52 requires. */
    data class OnDates(val start: LocalDate, val end: LocalDate? = null) : EventWhen

    /** Kind 31923: instants, with the zones the publisher meant them in. */
    data class AtTimes(
        val start: Instant,
        val end: Instant? = null,
        val startZone: String? = null,
        val endZone: String? = null,
    ) : EventWhen
}

/**
 * A venue's word that an event is off (decisions-v0.2 §18i.2).
 *
 * The wire form is `dev.forgesworn.skative.protocol.EventCancellation`, a kind
 * 31000 attestation; this is the domain shape the database and the screens
 * share. Deliberately **not** a field on the event it is about: §18i's whole
 * point is that the cancellation ranks above the crawler's copy "without
 * touching its signature", so the two are two records, and which one a rider
 * is shown is decided at read time by [EventCancellations].
 */
data class EventCancellation(
    /** The coordinate of the event being called off. */
    val eventAddress: String,
    /** Who signed it. Whether they are allowed to is [EventCancellations]'. */
    val attesterPubkey: String,
    /** "The coach is off sick." Optional, per §18i. */
    val reason: String? = null,
    /** Seconds since the epoch, as the attestation was published. */
    val createdAt: Long = 0,
)

/**
 * Which cancellations count (decisions-v0.2 §18i.2).
 *
 * One rule, and it is the whole feature: **an attestation counts only when its
 * attester is a verified owner of the spot the event is at**, and that is
 * checked now rather than when it arrived. Same shape as [SpotEvent.official]
 * and for the same reason -- a park that verifies tomorrow has last week's
 * cancellation believed, and a park that loses its claim stops being able to
 * strike out other people's listings retroactively.
 *
 * §18i's third piece is the other half: "Riders never cancel. A rider's report
 * is not trusted; friends tell each other in person." That is not a separate
 * check here; it falls straight out of this one, because a rider is not a
 * verified owner of anything.
 *
 * An event with no `spot` cannot be cancelled this way at all. There is no
 * spot to be the verified owner of, so there is nobody whose word about it
 * would count -- and a listing with no place is exactly the one a stranger
 * could most easily forge a venue for.
 */
object EventCancellations {

    /**
     * The cancellation to show for [event], or null.
     *
     * [ownersBySpot] maps a spot id to the pubkeys verified as owning it.
     * Newest wins among several owners: two owners of one park (a council and
     * the trust that runs it, in `SpotOwnerEntity`'s example) can both speak
     * for it, and the last word is the current one.
     */
    fun verifiedCancellation(
        event: SpotEvent,
        attestations: List<EventCancellation>,
        ownersBySpot: Map<String, List<String>>,
    ): EventCancellation? {
        val spotId = event.spotId?.takeIf { it.isNotBlank() } ?: return null
        val owners = ownersBySpot[spotId].orEmpty()
        if (owners.isEmpty()) return null
        return attestations
            .filter { it.eventAddress.equals(event.address, ignoreCase = true) }
            .filter { attestation -> owners.any { it.equals(attestation.attesterPubkey, ignoreCase = true) } }
            .maxByOrNull { it.createdAt }
    }

    /**
     * Whether [pubkey] may offer to cancel [event] at all (§18i.3).
     *
     * Two ways in, and they are the two §18i names. The event's own author may
     * always call their own event off -- that is the republish with `status` =
     * `cancelled`, and nobody else could sign it anyway. Otherwise the pubkey
     * has to be a verified owner of the spot the event is at, which is what
     * lets a park pull a listing the crawler published about their park.
     *
     * A rider looking at somebody else's event matches neither and is shown no
     * such action, which is the rule stated as code rather than as a comment
     * on a screen.
     */
    fun mayCancel(event: SpotEvent, pubkey: String, ownersBySpot: Map<String, List<String>>): Boolean {
        if (pubkey.isBlank()) return false
        if (event.authorPubkey.equals(pubkey, ignoreCase = true)) return true
        val spotId = event.spotId?.takeIf { it.isNotBlank() } ?: return false
        return ownersBySpot[spotId].orEmpty().any { it.equals(pubkey, ignoreCase = true) }
    }
}

/**
 * One NIP-52 calendar event as the app holds it (decisions-v0.2 §13).
 *
 * The wire form is `dev.forgesworn.skative.protocol.SkativeEvent`; this is the
 * domain shape the screens and the database share, in the same relationship
 * [Spot] has to `SkativeSpot`.
 */
data class SpotEvent(
    /** The addressable coordinate `31922:<pubkey>:<d>`: one event per author per id. */
    val address: String,
    /** The `d` tag. */
    val id: String,
    val authorPubkey: String,
    val title: String,
    val whenIs: EventWhen,
    /** comp | jam | demo | lesson | session, or something another client uses. */
    val type: String? = null,
    val sports: List<String> = emptyList(),
    val spotId: String? = null,
    val spotAddress: String? = null,
    /** The event's geohash at precision 8, taken from the spot it happens at. */
    val geohash: String? = null,
    /** Free text, for an event with no spot record: an address, a car park. */
    val location: String? = null,
    val summary: String? = null,
    val image: String? = null,
    val urls: List<String> = emptyList(),
    val prices: List<SpotPrice> = emptyList(),
    /** Who it is for: §18a's `audience`, empty when the publisher did not say. */
    val audiences: List<String> = emptyList(),
    /** The public page an aggregated listing was taken from (§18a). */
    val source: String? = null,
    /** The recurring session this is one occurrence of (§18a); a grouping, never a rule. */
    val series: String? = null,
    /** What a workshop is about (§22's `topic`), or null when nobody said. */
    val topic: String? = null,
    /**
     * Who paid for it (§22's `funded_by`), or null.
     *
     * Not a topic. A council-, Sport England- or UKSPF-funded programme is an
     * event with a topic like any other; this is the separate fact that
     * somebody else is paying, and it is what turns a free event into a line a
     * parent can act on.
     */
    val fundedBy: String? = null,
    /**
     * Outdoors, and at the mercy of the sky (§21b's `weather` = `dependent`).
     *
     * Not a forecast and not a cancellation: it is the venue's or the coach's
     * standing warning that this one may be called off at short notice, and it
     * is what a rider needs before they get on a bus. When it actually rains,
     * the event is withdrawn or marked cancelled the ordinary way (§18i).
     */
    val weatherDependent: Boolean = false,
    val description: String = "",
    /** Seconds since the epoch, as the event was published. */
    val createdAt: Long = 0,
    /** Queued but not yet on a relay: the rider is offline, or the outbox has not run. */
    val pending: Boolean = false,
    /**
     * Published by a verified owner of the spot it happens at: §13's
     * "Official".
     *
     * Not stored on the event. It is a fact about the *author* against the
     * spot's owners at read time, so a park that verifies tomorrow retro-marks
     * its own events rather than needing them republished.
     */
    val official: Boolean = false,
    /**
     * Published by the pinned calendar key (§18b): read off somebody's public
     * page by the aggregator rather than announced by whoever is running it.
     *
     * Derived at read time exactly as [official] is, and for the same reason:
     * it is a fact about the *author*, and an event carrying its own "I am the
     * calendar" flag would be a claim anybody could make.
     */
    val fromCalendar: Boolean = false,
    /**
     * The `status` tag as its author published it (§18i.2).
     *
     * Only the author can write this, because only the author can replace
     * their own addressable event -- which is exactly why it is trustworthy on
     * its own and needs no derivation, unlike [cancellation].
     */
    val status: String? = null,
    /** The `reason` tag, when [status] carries one. */
    val statusReason: String? = null,
    /**
     * A verified owner's kind 31000 saying this is off (§18i.2).
     *
     * Derived at read time by [EventCancellations], never stored on the event
     * and never read off it: an event carrying its own "I am cancelled" from a
     * stranger's attestation would be a claim anybody could make about
     * anybody's jam.
     */
    val cancellation: EventCancellation? = null,
) {
    val dateBased: Boolean get() = whenIs is EventWhen.OnDates

    /**
     * Off, by either of §18i's two paths.
     *
     * The venue's own event republished with `status` = `cancelled`, or a
     * verified owner's attestation over somebody else's listing. The screens
     * show both the same way, because to a rider standing in the car park they
     * mean the same thing.
     */
    val cancelled: Boolean
        get() = cancellation != null || status?.equals(STATUS_CANCELLED, ignoreCase = true) == true

    /** Why it is off, from whichever path said so. Null when nobody gave one. */
    val cancelReason: String?
        get() = cancellation?.reason?.takeIf { it.isNotBlank() }
            ?: statusReason?.takeIf { it.isNotBlank() && cancelled }

    /**
     * Nothing on this record places it on a map (§18c).
     *
     * The **cell**, and only the cell. "Near me" is a geohash prefix, so an
     * event with no `g` matches no prefix however much else it carries -- an
     * event that names a spot but no cell would otherwise be neither near nor
     * elsewhere, which is to say gone the moment a rider turned the toggle
     * on. Everything the app itself publishes for a spot carries that spot's
     * cell (`AddEventViewModel`), so this is about records from other
     * clients, and the honest thing to do with one is show it under
     * "Elsewhere" rather than lose it.
     */
    val unplaced: Boolean get() = geohash.isNullOrBlank()

    /**
     * Whether this event *is* a coach's booking route (§21b, §21c): riding
     * tuition, or a workshop specifically about coaching (§22).
     *
     * §21c's contact gate was wired only on the spot page's own "Coaching
     * here" list; a coach's actual lesson, reached Spots → Events → the
     * listing, carried an ungated link and button (review round 6, P2). This
     * is only the classification -- whether the gate applies is
     * `FeedGateway.coachContact`, read by the screen.
     */
    val isCoachContact: Boolean
        get() = type?.equals(EventVocabulary.TYPE_LESSON, ignoreCase = true) == true ||
            (
                type?.equals(EventVocabulary.TYPE_WORKSHOP, ignoreCase = true) == true &&
                    topic?.equals(EventVocabulary.TOPIC_COACHING, ignoreCase = true) == true
                )

    companion object {
        /** The one `status` value the app acts on, mirroring `SkativeEvent`. */
        const val STATUS_CANCELLED: String = "cancelled"
    }
}

/**
 * The one link a rider is pointed at for an aggregated event.
 *
 * §18a puts `source` on every aggregated listing and never on a rider's or
 * owner's own event, so it is the link to trust first. `urls` is whatever the
 * page itself listed and may be empty, may have several, or -- for a record
 * this build did not aggregate -- may be all there is.
 */
object EventLink {

    /** `source`, or the first of `urls` when there is no `source`; null when the event named neither. */
    fun primary(event: SpotEvent): String? = event.source ?: event.urls.firstOrNull()
}

/**
 * Reading an [EventWhen]: which day it is listed under, when it stops being
 * something to turn up to, and how it is written on a screen.
 *
 * Pure, and every function that could depend on where the reader is takes the
 * zone explicitly, because "today" is the one thing about a calendar that a
 * test must be able to pin.
 */
object EventTimes {

    /**
     * How long an open-ended event stays upcoming.
     *
     * NIP-52 lets a time-based event omit its end, and most do. Something with
     * no end never expires, so it would sit at the top of the Events tab for
     * ever -- three hours is about as long as a jam runs, and the event drops
     * into "past" after that rather than haunting the list.
     */
    const val OPEN_ENDED_SECONDS: Long = 3 * 60 * 60

    /**
     * Our own day and month names rather than the platform's.
     *
     * The JDK and Android disagree about en-GB September -- one says "Sep",
     * the other "Sept" -- and the difference travels with the CLDR version, so
     * a screen would read differently on two phones and a test could only ever
     * pin whichever the build machine had. Three letters, fixed here, is the
     * one spelling every device shows.
     */
    private val MONTHS: Map<java.time.Month, String> = java.time.Month.entries.associateWith {
        listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")[it.value - 1]
    }

    private val WEEKDAYS: Map<java.time.DayOfWeek, String> = java.time.DayOfWeek.entries.associateWith {
        listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")[it.value - 1]
    }

    private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.UK)

    /** "Sat 12 Sep 2026". */
    private fun day(date: LocalDate): String =
        "${WEEKDAYS.getValue(date.dayOfWeek)} ${date.dayOfMonth} ${MONTHS.getValue(date.month)} ${date.year}"

    /** "Sat 12", for the first half of a range that shares a month and a year. */
    private fun dayNoMonth(date: LocalDate): String =
        "${WEEKDAYS.getValue(date.dayOfWeek)} ${date.dayOfMonth}"

    /** The date the event is listed under, in the reader's zone. */
    fun listedOn(whenIs: EventWhen, zone: ZoneId): LocalDate = when (whenIs) {
        is EventWhen.OnDates -> whenIs.start
        is EventWhen.AtTimes -> whenIs.start.atZone(zone).toLocalDate()
    }

    /**
     * The last day a rider could turn up, in the reader's zone.
     *
     * NIP-52's `end` is exclusive, so a 12th-to-14th event is over on the
     * 13th. A time-based event's last day is the day its end falls on -- a
     * Friday-to-Sunday comp is on on the Sunday -- except that an end in the
     * small hours belongs to the day before: a session that runs past
     * midnight is still Friday's session, which is the reading [listedOn]
     * takes.
     */
    fun lastDay(whenIs: EventWhen, zone: ZoneId): LocalDate = when (whenIs) {
        is EventWhen.OnDates ->
            whenIs.end?.minusDays(1)?.takeIf { it.isAfter(whenIs.start) } ?: whenIs.start

        is EventWhen.AtTimes -> {
            val first = listedOn(whenIs, zone)
            val end = whenIs.end?.atZone(zone)
            val day = when {
                end == null -> first
                !end.toLocalTime().isAfter(SMALL_HOURS_END) -> end.toLocalDate().minusDays(1)
                else -> end.toLocalDate()
            }
            if (day.isAfter(first)) day else first
        }
    }

    /** An end at or before this clock time counts as the night before's. */
    private val SMALL_HOURS_END: java.time.LocalTime = java.time.LocalTime.of(6, 0)

    /**
     * Every day the event is on, first to last.
     *
     * A three-day comp is on on the Sunday as much as the Friday, and
     * anything that draws a day at a time -- the month grid's dots, the map's
     * timeline -- has to say so. The diary is the exception and files an
     * event once, under [listedOn], because a list that repeated a weekender
     * on three days would read as three events.
     */
    fun daysListedOn(whenIs: EventWhen, zone: ZoneId): List<LocalDate> {
        val first = listedOn(whenIs, zone)
        val last = lastDay(whenIs, zone)
        return generateSequence(first) { it.plusDays(1) }.takeWhile { !it.isAfter(last) }.toList()
    }

    /**
     * When the event stops being upcoming.
     *
     * A date-based event runs to the end of its last day *in the reader's
     * zone*, which is the only reading under which "there is a jam today" is
     * true all day. NIP-52's `end` is exclusive, so a 12th-to-14th event is
     * over at the start of the 14th.
     */
    fun endsAt(whenIs: EventWhen, zone: ZoneId): Instant = when (whenIs) {
        is EventWhen.OnDates ->
            (whenIs.end ?: whenIs.start.plusDays(1)).atStartOfDay(zone).toInstant()

        is EventWhen.AtTimes -> whenIs.end ?: whenIs.start.plusSeconds(OPEN_ENDED_SECONDS)
    }

    fun isPast(whenIs: EventWhen, now: Instant, zone: ZoneId): Boolean = !endsAt(whenIs, zone).isAfter(now)

    /**
     * One number both kinds sort by.
     *
     * A date-based event has no instant, so its key is midnight UTC on its
     * start date. That can put it a few hours out against a time-based event
     * on the same day for a reader far from UTC -- which is a *sorting*
     * imprecision inside one day, never a claim about when anything happens,
     * and the alternative (a key that depends on the reader's zone) could not
     * be stored in a database column at all.
     */
    fun sortKey(whenIs: EventWhen): Long = when (whenIs) {
        is EventWhen.OnDates -> whenIs.start.atStartOfDay(ZoneId.of("UTC")).toEpochSecond()
        is EventWhen.AtTimes -> whenIs.start.epochSecond
    }

    /** The same for the end, or null when the record gave none. */
    fun endSortKey(whenIs: EventWhen): Long? = when (whenIs) {
        is EventWhen.OnDates -> whenIs.end?.atStartOfDay(ZoneId.of("UTC"))?.toEpochSecond()
        is EventWhen.AtTimes -> whenIs.end?.epochSecond
    }

    /**
     * The "when" line, in the reader's own zone for a time-based event and in
     * plain dates for a date-based one.
     *
     * A multi-day date range collapses the repeated month and year
     * ("Sat 12 – Sun 13 Sep 2026"); a time range that stays inside one day
     * writes the day once ("Sat 12 Sep 2026, 18:00–20:00") and one that
     * crosses midnight writes both, because "18:00–01:00" on one line has
     * caught somebody out at every park that ever ran a late session.
     */
    fun render(whenIs: EventWhen, zone: ZoneId): String = when (whenIs) {
        is EventWhen.OnDates -> {
            // `end` is exclusive: the last day a rider can turn up is the day before.
            val last = whenIs.end?.minusDays(1)?.takeIf { it.isAfter(whenIs.start) }
            if (last == null) {
                day(whenIs.start)
            } else if (last.month == whenIs.start.month && last.year == whenIs.start.year) {
                "${dayNoMonth(whenIs.start)} – ${day(last)}"
            } else {
                "${day(whenIs.start)} – ${day(last)}"
            }
        }

        is EventWhen.AtTimes -> {
            val start = whenIs.start.atZone(zone)
            val end = whenIs.end?.atZone(zone)
            val head = "${day(start.toLocalDate())}, ${TIME.format(start)}"
            when {
                end == null -> head
                end.toLocalDate() == start.toLocalDate() -> "$head–${TIME.format(end)}"
                else -> "$head – ${day(end.toLocalDate())}, ${TIME.format(end)}"
            }
        }
    }

    /** What [render] shows, ready for the phone's own calendar app (§35 session 3, review). */
    data class CalendarInsert(val startMillis: Long, val endMillis: Long, val allDay: Boolean)

    /**
     * The times an `Intent.ACTION_INSERT` against `CalendarContract` wants
     * (§35 session 3, review).
     *
     * A date-based event (kind 31922) is handed to the calendar app as
     * midnight UTC to midnight UTC on the day after its last day, with
     * `EXTRA_ALL_DAY` -- that is the one shape Android's own calendar
     * provider reads as "all day", in every zone the phone might be in,
     * rather than as an instant that drifts a jam onto the wrong day west of
     * Greenwich. A time-based event (kind 31923) is simply its own instants;
     * an open end gets [OPEN_ENDED_SECONDS], the same "runs about three
     * hours" this app already assumes for when a live event drops out of
     * "upcoming".
     */
    fun calendarInsert(whenIs: EventWhen): CalendarInsert = when (whenIs) {
        is EventWhen.OnDates -> {
            val start = whenIs.start.atStartOfDay(java.time.ZoneOffset.UTC)
            val end = (whenIs.end ?: whenIs.start.plusDays(1)).atStartOfDay(java.time.ZoneOffset.UTC)
            CalendarInsert(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli(), allDay = true)
        }

        is EventWhen.AtTimes -> {
            val start = whenIs.start
            val end = whenIs.end ?: minOf(start.plusSeconds(OPEN_ENDED_SECONDS), Instant.ofEpochMilli(Long.MAX_VALUE))
            CalendarInsert(start.toEpochMilli(), end.toEpochMilli(), allDay = false)
        }
    }
}

/**
 * What it costs, and who paid for it (decisions-v0.2 §22).
 *
 * **Funding is not a topic.** A council-, Sport England- or UKSPF-funded
 * programme is an event with a topic like any other; what the funder buys is
 * the price, and the honest way to say that is the price line itself: "Free ·
 * funded by Hertfordshire County Council". That is the sentence a parent acts
 * on, and it names who to thank.
 *
 * A funded event that still charges says both, in that order: the money first,
 * because the rider is asking what it costs, then who is subsidising it.
 */
object EventFunding {

    /**
     * The price line for [event], or null when there is nothing to say.
     *
     * "Free" rather than "£0.00", because a printed price of zero is not a
     * price -- and an event with no `price` tag at all and a funder is free
     * too, which is what §22's "price 0 (or absent)" means.
     */
    fun priceLine(event: SpotEvent): String? {
        val funder = event.fundedBy?.trim()?.takeIf { it.isNotEmpty() }
        val priced = event.prices.filterNot { isFree(it) }
        return when {
            priced.isNotEmpty() && funder != null ->
                priced.joinToString(" · ") { render(it) } + " · funded by $funder"

            priced.isNotEmpty() -> priced.joinToString(" · ") { render(it) }
            funder != null -> "Free · funded by $funder"
            event.prices.isNotEmpty() -> "Free"
            else -> null
        }
    }

    /** Whether a printed price is no price at all: "0", "0.00", "£0", "free". */
    fun isFree(price: SpotPrice): Boolean {
        val amount = price.amount.trim().removePrefix("£").removePrefix("$").removePrefix("€").trim()
        if (amount.equals("free", ignoreCase = true)) return true
        return amount.toDoubleOrNull()?.let { it <= 0.0 } == true
    }

    private fun render(price: SpotPrice): String = "${price.label}: ${price.amount} ${price.currency}"
}

/**
 * What a weather-dependent event says on a card and on its detail
 * (decisions-v0.2 §21b).
 *
 * Two sentences, and the difference between them is whether it happens again.
 * A one-off gets the warning: **"Weather dependent: may be cancelled at short
 * notice"**. A series gets the shape of the thing plus the warning: **"Every
 * Tuesday, weather dependent"** -- because a rider looking at a recurring
 * outdoor session is deciding whether it is worth building a week around, and
 * that is a different question from whether to get on a bus this afternoon.
 *
 * The weekday comes from the occurrence's own start, in the reader's zone,
 * because that is the only day any of these records carries: NIP-52 has no
 * recurrence, and §18a's aggregator expands a series into one event per
 * occurrence. So this states the day this one is on, which for a weekly series
 * is the day they all are.
 */
object EventWeather {

    /** What a one-off outdoors event says. */
    const val WARNING: String = "Weather dependent: may be cancelled at short notice"

    /** The short form, for a card with a row of chips already on it. */
    const val SHORT: String = "Weather dependent"

    /**
     * The line to put under [event], or null when there is nothing to say.
     *
     * Null and not an empty string: a caller that has to test the result
     * anyway should not also have to know that "" means "no warning".
     */
    fun line(event: SpotEvent, zone: ZoneId): String? {
        if (!event.weatherDependent) return null
        // The series id itself is never shown: it is `<source>:<venue>:<slug>`
        // and means nothing to a rider. Its presence is the whole signal.
        if (event.series.isNullOrBlank()) return WARNING
        val weekday = weekdayOf(event, zone) ?: return WARNING
        return "Every $weekday, weather dependent"
    }

    /** The day this occurrence falls on, in the reader's zone. */
    private fun weekdayOf(event: SpotEvent, zone: ZoneId): String? {
        val date = when (val whenIs = event.whenIs) {
            is EventWhen.OnDates -> whenIs.start
            is EventWhen.AtTimes -> whenIs.start.atZone(zone).toLocalDate()
        }
        return date.dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, Locale.UK)
    }
}

/** One day of the Events tab: the date, and what is on. */
data class EventDay(val date: LocalDate, val events: List<SpotEvent>)

/**
 * What the Events tab shows: the days ahead, and what has already happened
 * (decisions-v0.2 §13).
 *
 * Upcoming first, grouped by the day they are on, because a rider opening the
 * tab is asking "what is on" and the answer is a diary. What has happened is
 * kept but collapsed: a park's past jams are the evidence that it runs jams,
 * and deleting them from the screen would make an active park look dead.
 */
data class EventListing(
    val upcoming: List<EventDay>,
    val past: List<SpotEvent>,
    /**
     * Upcoming events that have not said where they are (§18c).
     *
     * Empty unless the caller asked for them. "Near me" is a geohash prefix
     * and an event with neither a cell nor a spot matches no prefix, so it
     * would vanish the moment a rider turned the toggle on -- which is how a
     * venue the aggregator could not geocode disappears from the one screen
     * it was crawled for. The screen shows these under a last "Elsewhere"
     * header instead: honest about not knowing where, rather than silent.
     */
    val elsewhere: List<SpotEvent> = emptyList(),
) {

    companion object {

        /**
         * The days ahead and what has passed, with each day ranked by §18b.
         *
         * [friendPubkeys] and [isCalendarKey] are passed in rather than read
         * off the event, because both are facts about the reader (whose
         * friends?) and the build (which key?) rather than about the event.
         * Given neither, this is §13's plain chronological listing.
         */
        fun of(
            events: List<SpotEvent>,
            now: Instant,
            zone: ZoneId,
            friendPubkeys: Set<String> = emptySet(),
            isCalendarKey: (String) -> Boolean = { false },
        ): EventListing {
            val (past, upcoming) = events.partition { EventTimes.isPast(it.whenIs, now, zone) }
            val days = upcoming
                .sortedWith(compareBy({ EventTimes.sortKey(it.whenIs) }, { it.title.lowercase() }))
                .groupBy { EventTimes.listedOn(it.whenIs, zone) }
                .map { (date, onThatDay) ->
                    EventDay(
                        date,
                        EventRanking.order(
                            onThatDay,
                            friendPubkeys = friendPubkeys,
                            isCalendarKey = isCalendarKey,
                        ),
                    )
                }
                .sortedBy { it.date }
            return EventListing(
                upcoming = days,
                past = past.sortedByDescending { EventTimes.sortKey(it.whenIs) },
            )
        }

        /**
         * The upcoming events with no location at all, in time order (§18c).
         *
         * Separate from [of] rather than a fourth field it always fills,
         * because these only need a header of their own while "near me" is
         * narrowing the rest of the list. Off the toggle they are ordinary
         * events on ordinary days.
         */
        fun elsewhere(events: List<SpotEvent>, now: Instant, zone: ZoneId): List<SpotEvent> = events
            .filter { it.unplaced && !EventTimes.isPast(it.whenIs, now, zone) }
            .sortedWith(compareBy({ EventTimes.sortKey(it.whenIs) }, { it.title.lowercase() }))

        /**
         * What is on in a window of [days] starting at [from]: the map's
         * timeline (decisions-v0.2 §18d).
         *
         * A date-based event counts on **every** day it covers, because a
         * three-day comp is on on the Sunday as much as the Friday and a pin
         * that vanished on the Saturday would be a lie about the weekend. A
         * time-based one counts on the day it starts, in the reader's zone --
         * a session that runs past midnight is still Friday's session.
         */
        fun window(events: List<SpotEvent>, from: LocalDate, days: Int, zone: ZoneId): List<SpotEvent> {
            if (days <= 0) return emptyList()
            val last = from.plusDays((days - 1).toLong())
            return events.filter { event -> covers(event.whenIs, from, last, zone) }
        }

        private fun covers(whenIs: EventWhen, from: LocalDate, to: LocalDate, zone: ZoneId): Boolean =
            !EventTimes.listedOn(whenIs, zone).isAfter(to) && !EventTimes.lastDay(whenIs, zone).isBefore(from)

        /**
         * The sport and type chips.
         *
         * ANDed across the two kinds and ORed within one, which is what a rider
         * ticking "scooter" and "jam" means. An event that lists *no* sport passes
         * a sport chip, exactly as a spot does in [SpotFilters] and for the same
         * reason: most events nobody has got round to tagging are still events,
         * and hiding them would empty the tab. A type chip has no such escape --
         * an event with no type or an unfamiliar one is not a jam, and a rider who
         * ticked "jam" is asking for jams.
         */
        fun filter(
            events: List<SpotEvent>,
            sports: Set<String>,
            types: Set<String>,
            audiences: Set<String> = emptySet(),
            topics: Set<String> = emptySet(),
        ): List<SpotEvent> =
            events.filter { event ->
                (
                    sports.isEmpty() || event.sports.isEmpty() ||
                        event.sports.any { sport -> sports.any { it.equals(sport, ignoreCase = true) } }
                    ) &&
                    (types.isEmpty() || types.any { it.equals(event.type.orEmpty(), ignoreCase = true) }) &&
                    matchesAudience(event, audiences) &&
                    matchesTopic(event, topics)
            }

        /**
         * The topic chips (§22).
         *
         * A type chip's rule, not a sport chip's: a workshop with no topic is
         * not an engineering workshop, and a rider who ticked "Engineering &
         * STEM" is asking for the ones that said so. §22 leaves an uncertain
         * topic absent rather than guessing, and this is the other end of that
         * bargain -- absent means the chips do not claim it.
         */
        private fun matchesTopic(event: SpotEvent, topics: Set<String>): Boolean =
            topics.isEmpty() || topics.any { it.equals(event.topic.orEmpty(), ignoreCase = true) }

        /**
         * The audience chips (§18a).
         *
         * An event that says nothing about who it is for is a **mixed**
         * event: §18a is explicit that absent means unstated and unstated is
         * read as mixed. So it survives no chip at all and the "Mixed" chip,
         * and nothing else -- a rider who ticked "Women & girls" is asking
         * for the sessions that said so, and an untagged one did not.
         *
         * That is stricter than the sport chip, which lets an untagged event
         * through, and deliberately: getting a sport wrong wastes a rider's
         * afternoon, and getting this wrong sends somebody to a session that
         * is not for them.
         */
        private fun matchesAudience(event: SpotEvent, audiences: Set<String>): Boolean = when {
            audiences.isEmpty() -> true
            event.audiences.isEmpty() ->
                audiences.any { it.equals(EventVocabulary.AUDIENCE_MIXED, ignoreCase = true) }

            else -> event.audiences.any { theirs -> audiences.any { it.equals(theirs, ignoreCase = true) } }
        }

        /**
         * "Near me": the same geohash prefix the subscription asks a relay for.
         *
         * A null or blank prefix narrows nothing rather than hiding everything --
         * a rider who has not granted location has not asked to see less. An event
         * with no geohash is not near anywhere and drops out once the toggle is
         * on, which is honest: it has not said where it is.
         */
        fun near(events: List<SpotEvent>, geohashPrefix: String?): List<SpotEvent> {
            val prefix = geohashPrefix?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return events
            return events.filter { it.geohash?.lowercase()?.startsWith(prefix) == true }
        }
    }
}

/**
 * The order events sit in *within one day* (decisions-v0.2 §18b).
 *
 * Four groups, in this order: the verified owner of the spot (§13's
 * "official"), then the rider's friends, then the pinned calendar key, then
 * anybody. The point is what a rider trusts, in the order they trust it: the
 * park's own word about its own park, then somebody they know, then a listing
 * we read off a website, then a stranger.
 *
 * An aggregated listing and the owner's own event for the same session are
 * **not** merged. Two records saying nearly the same thing is a smaller
 * problem than one record that quietly dropped whichever half the merge liked
 * less -- the owner's wins the ordering, and the aggregated one keeps its
 * `source` link so a rider can still see where it came from.
 *
 * Pure, and every input that depends on the reader is passed in: whose
 * friends, and which key. Stable by start time inside a group, so two events
 * of equal rank stay in the order they arrived in.
 */
object EventRanking {

    const val RANK_OFFICIAL: Int = 0
    const val RANK_FRIEND: Int = 1
    const val RANK_CALENDAR: Int = 2
    const val RANK_ANYONE: Int = 3

    fun rank(
        event: SpotEvent,
        isOfficial: (SpotEvent) -> Boolean = { it.official },
        friendPubkeys: Set<String> = emptySet(),
        isCalendarKey: (String) -> Boolean = { false },
    ): Int {
        val author = event.authorPubkey.lowercase()
        return when {
            isOfficial(event) -> RANK_OFFICIAL
            friendPubkeys.any { it.equals(author, ignoreCase = true) } -> RANK_FRIEND
            isCalendarKey(author) -> RANK_CALENDAR
            else -> RANK_ANYONE
        }
    }

    fun order(
        events: List<SpotEvent>,
        isOfficial: (SpotEvent) -> Boolean = { it.official },
        friendPubkeys: Set<String> = emptySet(),
        isCalendarKey: (String) -> Boolean = { false },
    ): List<SpotEvent> = events.sortedWith(
        compareBy(
            { rank(it, isOfficial, friendPubkeys, isCalendarKey) },
            { EventTimes.sortKey(it.whenIs) },
        ),
    )
}

/**
 * One square of the month grid (decisions-v0.2 §18d).
 *
 * A [date] of null is a blank: the days of the neighbouring month that fall in
 * this month's first or last week. They are cells rather than an offset the
 * renderer works out for itself, so the grid is a plain list of seven-long
 * rows and nothing has to count backwards from a weekday.
 */
data class MonthCell(
    val date: LocalDate?,
    /**
     * One entry per dot, in the order the day's events are listed: the
     * event's first sport, or null where it named none.
     */
    val dots: List<String?> = emptyList(),
    /** How many more events there are on the day than there are dots. */
    val more: Int = 0,
) {
    val count: Int get() = dots.size + more
    val blank: Boolean get() = date == null
}

/**
 * The month grid the Calendar view draws (decisions-v0.2 §18d).
 *
 * Pure, and Monday-first because this is a UK app and a Sunday-first grid puts
 * the weekend on both ends of a row -- the one week riders actually plan
 * around. No library: a month is six rows of seven days and a library for that
 * is a dependency for arithmetic.
 *
 * The dot cap is deliberate. A park that runs something every night would
 * otherwise fill its square with dots nobody can count; three and a "+4" says
 * the same thing and leaves the date legible.
 */
object EventMonth {

    /** Three dots and then a count, per §18d. */
    const val MAX_DOTS: Int = 3

    /**
     * The weeks of [month], each seven cells long, with the events on each day.
     *
     * [events] is whatever the filters left -- the grid never sees more than
     * the list does, or the dots would promise events the day below cannot
     * show. Past events are included: a dot on a day gone by is a fact about
     * that day, and the grid is a month rather than a queue.
     */
    fun weeks(
        month: YearMonth,
        events: List<SpotEvent>,
        zone: ZoneId,
        maxDots: Int = MAX_DOTS,
    ): List<List<MonthCell>> {
        val first = month.atDay(1)
        val last = month.atEndOfMonth()
        // A multi-day event gets a dot on every one of its days, not just its
        // first: a Friday-to-Sunday comp with one dot on the Friday would
        // read as a Friday comp. Clipped to the month being drawn, so a
        // season-long listing does not expand to a year of dates nothing
        // will look at.
        val byDay = mutableMapOf<LocalDate, MutableList<SpotEvent>>()
        events
            .sortedWith(compareBy({ EventTimes.sortKey(it.whenIs) }, { it.title.lowercase() }))
            .forEach { event ->
                val start = maxOf(first, EventTimes.listedOn(event.whenIs, zone))
                val end = minOf(last, EventTimes.lastDay(event.whenIs, zone))
                for (day in start.toEpochDay()..end.toEpochDay()) {
                    byDay.getOrPut(LocalDate.ofEpochDay(day)) { mutableListOf() }.add(event)
                }
            }
        // DayOfWeek.value is 1 for Monday, so Monday needs no blanks at all.
        val leading = first.dayOfWeek.value - 1
        val cells = buildList {
            repeat(leading) { add(MonthCell(null)) }
            (1..month.lengthOfMonth()).forEach { day ->
                val date = month.atDay(day)
                val onThatDay = byDay[date].orEmpty()
                add(
                    MonthCell(
                        date = date,
                        dots = onThatDay.take(maxDots).map { it.sports.firstOrNull() },
                        more = (onThatDay.size - maxDots).coerceAtLeast(0),
                    ),
                )
            }
            // Trailing blanks only to finish the last row: a fixed six-row
            // grid would draw an empty week for February.
            while (size % DAYS_PER_WEEK != 0) add(MonthCell(null))
        }
        return cells.chunked(DAYS_PER_WEEK)
    }

    private const val DAYS_PER_WEEK = 7

    /** Mon-first, three letters, our own spelling for the reason [EventTimes] gives. */
    val WEEKDAY_INITIALS: List<String> = listOf("M", "T", "W", "T", "F", "S", "S")

    /** "September 2026", in the same fixed month names the rest of the app uses. */
    fun title(month: YearMonth): String = "${MONTH_NAMES[month.monthValue - 1]} ${month.year}"

    private val MONTH_NAMES = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )
}
