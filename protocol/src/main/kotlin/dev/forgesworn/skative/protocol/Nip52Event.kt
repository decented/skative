package dev.forgesworn.skative.protocol

/**
 * What kind of thing is happening: decisions v0.2 §13's `type` tag.
 *
 * Free text on the wire, a closed set in the app, because the Events tab
 * filters on it. An unrecognised value parses to null rather than rejecting
 * the event -- a competition published by a client that calls it something
 * else is still a competition worth showing.
 */
enum class SkativeEventType(val tagValue: String) {
    COMP("comp"),
    JAM("jam"),
    DEMO("demo"),
    LESSON("lesson"),
    SESSION("session"),

    /**
     * Something taught that is not riding tuition (decisions v0.2 §22).
     *
     * A design-and-engineering day, a deck-painting afternoon, skatepark
     * consultation training, a course on how to become a coach. Riding tuition
     * stays [LESSON]; the difference is whether anybody gets on a board to
     * learn the thing.
     */
    WORKSHOP("workshop"),
    ;

    companion object {
        fun fromTag(value: String?): SkativeEventType? = entries.firstOrNull { it.tagValue == value }
    }
}

/**
 * When the event happens, and so which kind it is published under.
 *
 * NIP-52 splits the two rather than carrying a flag: a date-based event has no
 * time zone because no time of day is meant by it, and a time-based one is an
 * instant that every reader must see at their own wall-clock time. Modelling
 * that as one nullable-everything class would let a caller build the
 * impossible record where both are set.
 */
sealed interface EventSchedule {

    /** Kind 31922: whole days, `YYYY-MM-DD`, [end] exclusive. */
    data class Dates(val start: String, val end: String? = null) : EventSchedule

    /** Kind 31923: unix seconds, [end] exclusive, with IANA zones. */
    data class Times(
        val start: Long,
        val end: Long? = null,
        val startTzid: String? = null,
        val endTzid: String? = null,
    ) : EventSchedule
}

/**
 * A Skative calendar event: NIP-52 kind 31922 or 31923, per decisions v0.2 §13.
 *
 * Competitions, jams, demos, lessons and the one-off sessions a park's weekly
 * timetable cannot express all travel as calendar events rather than as a new
 * Skative kind, so that a rider's existing Nostr calendar client sees them and
 * so that RSVPs come for free (see [SkativeRsvp]).
 *
 * Three things make one of these *Skative's*:
 *
 * - `t` = `skative`, always published and required by [parse]. Without it the
 *   Events tab would be a firehose of every calendar event on the relay;
 * - `spot` (and `a`, when the spot has a 30581 record) binds the event to a
 *   place, which is what the "near me" toggle and a park's own event list are
 *   both queries over;
 * - `g` repeats at precisions 8, 6 and 4 exactly as [SkativeSpot] does, for the
 *   same reason: a relay matches a tag value exactly, so a regional query is
 *   only answerable if the record carries the region.
 *
 * `D` -- NIP-52's day tag, floor(unix / 86400) -- is published for **both**
 * kinds. A date is already a whole number of days from the epoch, so the
 * date-based form needs no zone and invents none.
 *
 * Anybody may publish an event for any spot. This type is the wire form only;
 * which events rank first -- verified owner, then friends -- is
 * [dev.forgesworn.skative.core]'s problem.
 *
 * [parse] never throws and drops what it cannot read rather than rejecting the
 * record: half an event is more use than none.
 */
data class SkativeEvent(
    /** The `d` tag: a client-generated identifier, unique per author. */
    val id: String,
    val title: String,
    val schedule: EventSchedule,
    /** The `type` tag; null when the publisher used a word we do not know. */
    val type: SkativeEventType? = null,
    /** `sport`, repeatable: skate, scooter, bmx. */
    val sports: List<String> = emptyList(),
    /** The spot id this happens at, matching a 30581 record's `d` tag. */
    val spotId: String? = null,
    /** The `a` tag: the spot's addressable coordinate, when a record exists. */
    val spotAddress: String? = null,
    /** Geohash at precision 8, truncated by the builder if handed more. */
    val geohash: String? = null,
    /** Free-text location: an address, a room, a video call link. */
    val location: String? = null,
    val summary: String? = null,
    val image: String? = null,
    /** `r`, repeatable: entry forms, results, a live stream. */
    val urls: List<String> = emptyList(),
    /** `t`, repeatable. `skative` is added by the builder and is not held here. */
    val hashtags: List<String> = emptyList(),
    val participants: List<Participant> = emptyList(),
    /** `price`, repeatable: what it costs to enter, in [SkativeSpot]'s form. */
    val prices: List<SkativeSpot.Price> = emptyList(),
    /**
     * `audience`, repeatable: who the session is for (decisions v0.2 §18a).
     *
     * A closed vocabulary in the app -- beginners, women, adults, kids, mixed
     * -- and free text here, for the reason [SkativeEventType] is: a value
     * this build has never heard of is kept and shown rather than dropped,
     * because "who is this for" is the question a beginners' night exists to
     * answer and a word we do not know is still an answer.
     *
     * Absent means unstated, which the app reads as mixed. That is a
     * *reading*, not a rewrite: nothing here invents an `audience` tag for an
     * event that did not carry one.
     */
    val audiences: List<String> = emptyList(),
    /**
     * `source`: the public page an aggregated listing was taken from (§18a).
     *
     * Present on every event the calendar key publishes and on none of a
     * rider's or an owner's own, because it is the thing that makes an
     * aggregated listing honest -- "we read this on their website, go and
     * check" rather than "we say this is happening". Only http(s) survives
     * [parseTags] and [toTags]: a `source` that cannot be opened is a claim
     * nobody can check, which is worse than no claim at all.
     */
    val source: String? = null,
    /**
     * `series`: the stable id of a recurring session (§18a).
     *
     * NIP-52 has no recurrence, so "beginners night, every Tuesday" is one
     * series and many events, each its own record. This is only ever a
     * *grouping* -- nothing in the app reads it as a rule and works out when
     * the next one is; the aggregator expands the rule and publishes the
     * occurrences.
     */
    val series: String? = null,
    /**
     * `topic`: what a workshop is about (decisions v0.2 §22).
     *
     * One per event, from a closed list, and **left absent when uncertain**.
     * §22 is explicit that a topic is never guessed: a chip is a promise about
     * what it selects, and a workshop filed under the wrong one is worse for
     * the rider looking for it than one filed under none.
     *
     * Free text here for [SkativeEventType]'s reason -- a word another client
     * uses is kept and shown rather than dropped.
     */
    val topic: String? = null,
    /**
     * `funded_by`: who paid for it (decisions v0.2 §22).
     *
     * A council, Sport England, UKSPF. **Funding is not a topic** -- a funded
     * programme is an event with a topic like any other, and this is a
     * separate tag so it can be shown as what it is: "Free · funded by
     * Hertfordshire County Council", which is the line that tells a parent
     * their child can go.
     */
    val fundedBy: String? = null,
    /**
     * `weather` = `dependent`: this one is at the mercy of the sky
     * (decisions v0.2 §21b).
     *
     * A flag rather than a forecast. Skative does not know whether it will
     * rain on Tuesday and is not going to pretend to; what the venue or the
     * coach knows is that this session is outdoors and may be called off at
     * short notice, and that is the whole of what a rider needs before they
     * get on a bus.
     *
     * Held as a boolean and published as the one value §21b names, so a reader
     * that does not know the tag simply does not show the line. A cancellation
     * when it actually rains is the existing withdrawal (§18i), not this.
     */
    val weatherDependent: Boolean = false,
    /**
     * `status`: whether the event is still on (decisions v0.2 §18i.2).
     *
     * NIP-52 does not define it for 31922 and 31923 -- NIP-53's live events
     * are where the word comes from -- and §18i asks for it anyway, because
     * "for the venue's own events, a republish with `status` = `cancelled`
     * does the same and **keeps the event visible rather than gone**". A kind
     * 5 would take the listing off the relays, and a rider who has already
     * seen it needs to be told it is off, not shown nothing.
     *
     * Free text for [SkativeEventType]'s reason: an unfamiliar word is kept
     * and shown rather than dropped. Only [STATUS_CANCELLED] means anything
     * to this build.
     */
    val status: String? = null,
    /**
     * `reason`: why it is off, when [status] says it is.
     *
     * The same tag [EventCancellation] carries, so the app has one sentence to
     * show whichever of §18i's two paths a cancellation arrived by -- the
     * venue's own republish, or a verified owner's attestation over somebody
     * else's listing.
     */
    val cancelReason: String? = null,
    /** The event content. */
    val description: String = "",
) {

    /** §18i: the venue's own word that this is off. */
    val cancelled: Boolean get() = status?.equals(STATUS_CANCELLED, ignoreCase = true) == true

    /**
     * One `p` tag: a pubkey, a relay hint and a role, positionally.
     *
     * The relay hint keeps its slot even when empty so that a role never slides
     * into the position a reader takes for a relay URL.
     */
    data class Participant(val pubkey: String, val relay: String? = null, val role: String? = null) {

        fun toTag(): List<String> = when {
            role != null -> listOf("p", pubkey, relay.orEmpty(), role)
            relay != null -> listOf("p", pubkey, relay)
            else -> listOf("p", pubkey)
        }

        companion object {
            fun fromTag(tag: List<String>): Participant? {
                val pubkey = tag.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
                return Participant(
                    pubkey = pubkey,
                    relay = tag.getOrNull(2)?.takeIf { it.isNotEmpty() },
                    role = tag.getOrNull(3)?.takeIf { it.isNotEmpty() },
                )
            }
        }
    }

    /** 31922 for a date-based event, 31923 for a time-based one. */
    val kind: Int
        get() = when (schedule) {
            is EventSchedule.Dates -> KIND_DATE_BASED
            is EventSchedule.Times -> KIND_TIME_BASED
        }

    /** The addressable coordinate `31922:<pubkey>:<d>`. */
    fun address(pubkey: String): String = "$kind:${pubkey.normaliseHex()}:$id"

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = kind, createdAt = createdAt, tags = toTags(), content = description)

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", id))
        add(listOf("title", title))
        summary?.takeIf { it.isNotBlank() }?.let { add(listOf("summary", it)) }
        image?.takeIf { it.isNotBlank() }?.let { add(listOf("image", it)) }
        when (schedule) {
            is EventSchedule.Dates -> {
                add(listOf("start", schedule.start))
                schedule.end?.let { add(listOf("end", it)) }
                dayTags(schedule).forEach { add(listOf("D", it)) }
            }

            is EventSchedule.Times -> {
                add(listOf("start", schedule.start.toString()))
                schedule.end?.let { add(listOf("end", it.toString())) }
                schedule.startTzid?.takeIf { it.isNotBlank() }?.let { add(listOf("start_tzid", it)) }
                schedule.endTzid?.takeIf { it.isNotBlank() }?.let { add(listOf("end_tzid", it)) }
                dayTags(schedule).forEach { add(listOf("D", it)) }
            }
        }
        location?.takeIf { it.isNotBlank() }?.let { add(listOf("location", it)) }
        SkativeSpot.geohashTags(geohash).forEach { add(listOf("g", it)) }
        sports.filter { it.isNotBlank() }.forEach { add(listOf("sport", it)) }
        audiences.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .forEach { add(listOf("audience", it)) }
        type?.let { add(listOf("type", it.tagValue)) }
        spotId?.takeIf { it.isNotBlank() }?.let { add(listOf("spot", it)) }
        spotAddress?.takeIf { it.isNotBlank() }?.let { add(listOf("a", it)) }
        series?.takeIf { it.isNotBlank() }?.let { add(listOf("series", it)) }
        topic?.trim()?.takeIf { it.isNotEmpty() }?.let { add(listOf("topic", it)) }
        fundedBy?.trim()?.takeIf { it.isNotEmpty() }?.let { add(listOf("funded_by", it)) }
        if (weatherDependent) add(listOf("weather", WEATHER_DEPENDENT))
        prices.forEach { add(listOf("price", it.encode())) }
        urls.filter { it.isNotBlank() }.forEach { add(listOf("r", it)) }
        httpUrl(source)?.let { add(listOf("source", it)) }
        status?.trim()?.takeIf { it.isNotEmpty() }?.let { add(listOf("status", it)) }
        // Only alongside a status: a reason for nothing is a tag that reads as
        // a cancellation to a client that checks the wrong one of the two.
        cancelReason?.trim()?.takeIf { it.isNotEmpty() && !status.isNullOrBlank() }
            ?.let { add(listOf("reason", it)) }
        add(listOf("t", HASHTAG))
        hashtags.map { it.trim() }.filter { it.isNotEmpty() && it != HASHTAG }.distinct()
            .forEach { add(listOf("t", it)) }
        participants.forEach { add(it.toTag()) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    companion object {
        /** Date-based and time-based calendar events (NIP-52), from [SkativeKinds]. */
        const val KIND_DATE_BASED: Int = SkativeKinds.EVENT_DATE
        const val KIND_TIME_BASED: Int = SkativeKinds.EVENT_TIME

        /** The `t` value that makes a calendar event a Skative one. */
        const val HASHTAG: String = "skative"

        /** The one `status` this build acts on (decisions v0.2 §18i.2). */
        const val STATUS_CANCELLED: String = "cancelled"

        /** The one `weather` value §21b defines. */
        const val WEATHER_DEPENDENT: String = "dependent"

        /** Seconds in the day NIP-52's `D` tag is a count of. */
        private const val SECONDS_PER_DAY: Long = 86_400

        /**
         * The cap on `D` tags for one event.
         *
         * NIP-52 asks for a day tag covering the event's timeframe, which for a
         * season-long "event" would be hundreds of tags on every copy of the
         * record. Past a month we publish the first day only; a listing that
         * long is a calendar, not an event.
         */
        private const val MAX_DAY_TAGS: Int = 31

        private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        /**
         * [url] if it is one a rider could open, null otherwise.
         *
         * Trimmed and case-folded on the scheme only -- the rest of a URL is
         * the server's business and not ours to normalise.
         */
        private fun httpUrl(url: String?): String? {
            val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
            return trimmed.takeIf { (scheme == "http" || scheme == "https") && it.length > scheme.length + 3 }
        }

        /** The `D` values covering [schedule], floor(unix / 86400) per day. */
        private fun dayTags(schedule: EventSchedule.Times): List<String> = days(
            first = Math.floorDiv(schedule.start, SECONDS_PER_DAY),
            end = schedule.end?.takeIf { it > schedule.start }?.let { Math.floorDiv(it - 1, SECONDS_PER_DAY) },
        )

        /**
         * The same, for a date-based event.
         *
         * NIP-52 defines `D` on 31922 as much as on 31923, and a jam on a
         * Saturday is exactly what a day tag is for -- without one it is
         * invisible to any client that queries a calendar by day. A date is
         * already a whole number of days from the epoch, so no zone is
         * involved and none is invented: `2026-04-11` is day 20554 wherever
         * the reader is.
         */
        private fun dayTags(schedule: EventSchedule.Dates): List<String> {
            val first = epochDay(schedule.start) ?: return emptyList()
            return days(first, schedule.end?.let(::epochDay)?.minus(1))
        }

        /** `YYYY-MM-DD` as days since the epoch, or null if it is not a date. */
        private fun epochDay(date: String): Long? =
            if (!DATE.matches(date)) null else runCatching { java.time.LocalDate.parse(date).toEpochDay() }.getOrNull()

        private fun days(first: Long, end: Long?): List<String> {
            val last = end?.takeIf { it >= first } ?: first
            if (last - first >= MAX_DAY_TAGS) return listOf(first.toString())
            return (first..last).map { it.toString() }
        }

        fun parse(event: NostrEvent): SkativeEvent? = parseTags(event.kind, event.tags, event.content)

        fun parse(rumor: UnsignedEvent): SkativeEvent? = parseTags(rumor.kind, rumor.tags, rumor.content)

        /**
         * Never throws. Returns null only for the four things without which
         * there is no event at all: the wrong kind, no `d`, no `title`, or a
         * `start` that does not read as the kind's time format.
         */
        fun parseTags(kind: Int, tags: List<List<String>>, content: String): SkativeEvent? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            fun all(name: String): List<String> =
                tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }.filter { it.isNotEmpty() }

            val id = first("d")
            val title = first("title")
            val schedule = parseSchedule(kind, first("start"), first("end"), first("start_tzid"), first("end_tzid"))
            val skative = all("t").any { it.equals(HASHTAG, ignoreCase = true) }

            if (id == null || title == null || schedule == null || !skative) {
                null
            } else {
                SkativeEvent(
                    id = id,
                    title = title,
                    schedule = schedule,
                    type = SkativeEventType.fromTag(first("type")),
                    sports = all("sport"),
                    spotId = first("spot"),
                    // Any `a` tag may be a request to be added to somebody's
                    // calendar (kind 31924); only a 30581 coordinate is the
                    // spot this happens at.
                    spotAddress = all("a").firstOrNull { address ->
                        SkativeSpot.parseAddress(address)?.first == SkativeSpot.KIND
                    },
                    // The longest `g` is the event's own cell; the shorter ones
                    // are the region prefixes it was published with.
                    geohash = all("g").mapNotNull { SkativeSpot.normaliseGeohash(it) }.maxByOrNull { it.length },
                    location = first("location"),
                    summary = first("summary"),
                    image = first("image"),
                    urls = all("r"),
                    hashtags = all("t").filterNot { it.equals(HASHTAG, ignoreCase = true) },
                    participants = tags.filter { it.getOrNull(0) == "p" }.mapNotNull { Participant.fromTag(it) },
                    prices = all("price").mapNotNull { SkativeSpot.Price.parse(it) },
                    // Deduplicated because [toTags] writes distinct values:
                    // without it an event published with the same audience
                    // twice would not equal itself through a round trip.
                    audiences = all("audience").distinct(),
                    // Only one `source`, and only if it is a link. A second
                    // one would make "where did this come from" ambiguous,
                    // and anything that is not http(s) is not a page a rider
                    // can go and check.
                    source = httpUrl(first("source")),
                    series = first("series"),
                    topic = first("topic"),
                    fundedBy = first("funded_by"),
                    // Only the one value §21b defines. A `weather` tag saying
                    // something else is a word this build does not know, and
                    // guessing that it meant "dependent" would be inventing a
                    // warning the publisher did not give.
                    weatherDependent = first("weather")?.equals(WEATHER_DEPENDENT, ignoreCase = true) == true,
                    status = first("status"),
                    // Read only with a status, exactly as it is written: a
                    // bare `reason` on a live event is not a cancellation and
                    // must not be shown as the sentence under one.
                    cancelReason = first("status")?.let { first("reason") },
                    description = content,
                )
            }
        } catch (_: Exception) {
            null
        }

        private fun parseSchedule(
            kind: Int,
            start: String?,
            end: String?,
            startTzid: String?,
            endTzid: String?,
        ): EventSchedule? = when (kind) {
            KIND_DATE_BASED -> start?.takeIf { epochDay(it) != null }?.let { from ->
                // NIP-52: end must be later than start. An end that is not
                // costs the event its span, not its existence.
                EventSchedule.Dates(from, end?.takeIf { epochDay(it) != null && it > from })
            }

            KIND_TIME_BASED -> start?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.let { from ->
                EventSchedule.Times(
                    start = from,
                    end = end?.toLongOrNull()?.takeIf { it > from && it <= Long.MAX_VALUE / 1000 },
                    startTzid = startTzid,
                    endTzid = endTzid,
                )
            }

            else -> null
        }

        /**
         * Splits `31922:<pubkey>:<d>`, for either calendar kind.
         *
         * Everything after the second colon is the identifier, so a `d` tag
         * containing colons survives -- the rule [SkativeSpot.parseAddress]
         * uses, for the same reason.
         */
        fun parseAddress(address: String): Triple<Int, String, String>? {
            val parsed = SkativeSpot.parseAddress(address) ?: return null
            return parsed.takeIf { it.first == KIND_DATE_BASED || it.first == KIND_TIME_BASED }
        }
    }
}
