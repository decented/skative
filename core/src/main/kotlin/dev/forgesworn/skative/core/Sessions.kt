package dev.forgesworn.skative.core

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/**
 * Reading a spot's weekly timetable (decisions-v0.2 §12).
 *
 * Two questions, which are the two the screens ask: what is on here today, and
 * what is on for the sport this rider actually does. Everything is sorted by
 * start time, because a timetable read out of order is worse than no timetable.
 */
object Sessions {

    /** The sessions on [date]'s weekday, earliest first. */
    fun today(spot: Spot, date: LocalDate): List<SpotSession> =
        onWeekday(spot, date.dayOfWeek.value)

    /**
     * The sessions on [weekday] that [sport] can turn up to.
     *
     * A session that names no sport is for everyone: an "Open session" with an
     * empty sport list is exactly how a park says "all three, come in".
     */
    fun forSport(spot: Spot, sport: String, weekday: Int): List<SpotSession> =
        onWeekday(spot, weekday).filter { it.sports.isEmpty() || it.sports.any { s -> s.equals(sport, true) } }

    private fun onWeekday(spot: Spot, weekday: Int): List<SpotSession> =
        spot.sessions.filter { it.weekday == weekday }.sortedBy { it.start }
}

/** One VEVENT, reduced to what the spot screen shows. */
data class IcsEvent(
    val summary: String,
    val start: Instant,
    val end: Instant? = null,
    /** `RRULE:FREQ=WEEKLY`. Any other recurrence is treated as a one-off. */
    val repeatsWeekly: Boolean = false,
    /** `UNTIL` on a weekly rule, after which it stops. */
    val repeatsUntil: Instant? = null,
    /**
     * The zone the start was given in, which is the zone a weekly rule keeps
     * its clock in: 18:00 London stays 18:00 across the clocks changing.
     */
    val zone: ZoneId = ZoneOffset.UTC,
    /** `INTERVAL`: every how many weeks. */
    val interval: Int = 1,
    /** `COUNT`: how many occurrences in all, counted from the start. */
    val count: Int? = null,
    /** `BYDAY`: the weekdays it falls on; empty means the start's own. */
    val byDays: Set<DayOfWeek> = emptySet(),
    /** `EXDATE`s with a time: occurrences that are not happening. */
    val exceptions: Set<Instant> = emptySet(),
    /** `EXDATE;VALUE=DATE`s: whole days, in [zone], that are not happening. */
    val exceptionDays: Set<LocalDate> = emptySet(),
)

/**
 * The ICS feed a park publishes its one-off sessions on (decisions-v0.2 §12).
 *
 * A calendar file is a stranger's file fetched over the network, so this reads
 * the four properties the app shows -- `SUMMARY`, `DTSTART`, `DTEND`, `RRULE`
 * -- and drops everything else, including whole events it cannot place in
 * time. A feed with one odd entry should still show its other five.
 *
 * Only `FREQ=WEEKLY` is expanded. A monthly or yearly rule is kept as the
 * single occurrence its `DTSTART` names rather than guessed at: showing one
 * real session is honest, and inventing twelve is not.
 */
object IcsFeed {

    fun parse(text: String): List<IcsEvent> = try {
        val out = mutableListOf<IcsEvent>()
        var current: MutableMap<String, Pair<Map<String, String>, String>>? = null
        for (line in unfold(text)) {
            when {
                line.equals("BEGIN:VEVENT", true) -> current = LinkedHashMap()
                line.equals("END:VEVENT", true) -> {
                    current?.let { properties -> event(properties)?.let { out += it } }
                    current = null
                }
                current != null -> {
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val head = line.take(colon)
                        val bare = head.substringBefore(';').uppercase()
                        // EXDATE may be repeated; every other property is read once.
                        val name = if (bare == "EXDATE") "EXDATE#${current.size}" else bare
                        val parameters = head.substringAfter(';', "")
                            .split(';')
                            .filter { it.contains('=') }
                            .associate { it.substringBefore('=').uppercase() to it.substringAfter('=') }
                        current[name] = parameters to line.substring(colon + 1)
                    }
                }
            }
        }
        out
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * The next [limit] occurrences at or after [from], soonest first.
     *
     * A weekly event is expanded on the wall clock of the zone its start was
     * given in, so 18:00 London is 18:00 London on both sides of a daylight
     * saving change. `INTERVAL`, `COUNT`, `BYDAY` and `EXDATE` are honoured;
     * `UNTIL` stops it. A one-off that has already happened is left behind,
     * and nothing here ever emits a date before [from].
     */
    fun upcoming(events: List<IcsEvent>, from: Instant, limit: Int = 5): List<IcsEvent> {
        val out = mutableListOf<IcsEvent>()
        events.forEach { event ->
            if (!event.repeatsWeekly) {
                if (!event.start.isBefore(from)) out += event
                return@forEach
            }
            out += weekly(event, from, limit)
        }
        return out.sortedBy { it.start }.take(limit)
    }

    private fun weekly(event: IcsEvent, from: Instant, limit: Int): List<IcsEvent> {
        val out = mutableListOf<IcsEvent>()
        val length = event.end?.let { Duration.between(event.start, it) }
        val first = event.start.atZone(event.zone).toLocalDateTime()
        val interval = event.interval.coerceIn(1, MAX_INTERVAL)
        val days = event.byDays.ifEmpty { setOf(first.dayOfWeek) }.sortedBy { it.value }
        val anchor = first.toLocalDate().with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        // Arithmetic rather than a walk from DTSTART when nothing has to be
        // counted. A leisure centre publishes its timetable once and leaves
        // it, so DTSTART is routinely years back. A COUNT has to be counted
        // from the start, and is capped so a stranger's feed cannot make it
        // walk forever.
        var block = if (event.count != null) {
            0L
        } else {
            val fromDate = from.atZone(event.zone).toLocalDate()
            val weeks = java.time.temporal.ChronoUnit.WEEKS.between(anchor, fromDate)
            maxOf(0L, (weeks / interval) - 1)
        }
        val count = event.count?.coerceAtMost(MAX_COUNT)
        var seen = 0
        while (out.size < limit && block < MAX_BLOCKS) {
            val weekStart = anchor.plusWeeks(block * interval)
            for (day in days) {
                val local = weekStart.plusDays((day.value - 1).toLong()).atTime(first.toLocalTime())
                if (local.isBefore(first)) continue
                if (count != null && seen >= count) return out
                seen++
                val at = local.atZone(event.zone).toInstant()
                if (event.repeatsUntil != null && at.isAfter(event.repeatsUntil)) return out
                if (at.isBefore(from)) continue
                if (at in event.exceptions || local.toLocalDate() in event.exceptionDays) continue
                out += event.copy(start = at, end = length?.let { at.plus(it) })
                if (out.size >= limit) return out
            }
            block++
        }
        return out
    }

    private fun event(properties: Map<String, Pair<Map<String, String>, String>>): IcsEvent? {
        val summary = properties["SUMMARY"]?.second?.let(::unescape)?.trim().orEmpty()
        val start = properties["DTSTART"]?.let { instant(it.first, it.second) } ?: return null
        val rule = properties["RRULE"]?.second?.uppercase()
            ?.split(';')
            ?.filter { it.contains('=') }
            ?.associate { it.substringBefore('=') to it.substringAfter('=') }
            .orEmpty()
        val startValue = properties.getValue("DTSTART").second.trim()
        val zone = if (startValue.endsWith("Z")) ZoneOffset.UTC else zoneOf(properties.getValue("DTSTART").first)
        val exdates = properties.filterKeys { it.startsWith("EXDATE") }.values
            .flatMap { (parameters, value) -> value.split(',').map { parameters to it.trim() } }
            .filter { it.second.isNotEmpty() }
        return IcsEvent(
            summary = summary.ifEmpty { "Session" },
            start = start,
            end = properties["DTEND"]?.let { instant(it.first, it.second) },
            repeatsWeekly = rule["FREQ"] == "WEEKLY",
            repeatsUntil = rule["UNTIL"]?.let { instant(emptyMap(), it) },
            zone = zone,
            interval = rule["INTERVAL"]?.toIntOrNull()?.takeIf { it > 0 } ?: 1,
            count = rule["COUNT"]?.toIntOrNull()?.takeIf { it > 0 },
            byDays = rule["BYDAY"]?.split(',')?.mapNotNull { weekday(it) }?.toSet().orEmpty(),
            exceptions = exdates.filter { it.second.length > 8 }.mapNotNull { instant(it.first, it.second) }.toSet(),
            exceptionDays = exdates.filter { it.second.length == 8 }
                .mapNotNull { runCatching { LocalDate.parse(it.second, DATE) }.getOrNull() }.toSet(),
        )
    }

    /** `MO`, or `1MO`/`-1FR` with an ordinal a weekly rule has no use for. */
    private fun weekday(code: String): DayOfWeek? = when (code.trim().takeLast(2)) {
        "MO" -> DayOfWeek.MONDAY
        "TU" -> DayOfWeek.TUESDAY
        "WE" -> DayOfWeek.WEDNESDAY
        "TH" -> DayOfWeek.THURSDAY
        "FR" -> DayOfWeek.FRIDAY
        "SA" -> DayOfWeek.SATURDAY
        "SU" -> DayOfWeek.SUNDAY
        else -> null
    }

    /**
     * `20260908T180000Z`, `20260908T180000` with a `TZID`, or a bare
     * `20260908` date.
     *
     * A floating time with no zone at all is read as UTC. It is the wrong
     * answer by up to an hour in Britain, and it is the only answer available
     * without inventing a zone the file did not name.
     */
    private fun instant(parameters: Map<String, String>, value: String): Instant? {
        val text = value.trim()
        return try {
            when {
                text.endsWith("Z") -> LocalDateTime.parse(text.dropLast(1), COMPACT).toInstant(ZoneOffset.UTC)
                text.length == 8 -> LocalDate.parse(text, DATE).atStartOfDay(zoneOf(parameters)).toInstant()
                else -> LocalDateTime.parse(text, COMPACT).atZone(zoneOf(parameters)).toInstant()
            }
        } catch (_: DateTimeParseException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun zoneOf(parameters: Map<String, String>): ZoneId =
        parameters["TZID"]?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneOffset.UTC

    /**
     * RFC 5545 line folding: a line beginning with a space or a tab is a
     * continuation of the one before it, with that one character removed.
     */
    private fun unfold(text: String): List<String> {
        val out = mutableListOf<StringBuilder>()
        text.split("\r\n", "\n", "\r").forEach { line ->
            if ((line.startsWith(" ") || line.startsWith("\t")) && out.isNotEmpty()) {
                out.last().append(line.substring(1))
            } else {
                out += StringBuilder(line)
            }
        }
        return out.map { it.toString() }.filter { it.isNotBlank() }
    }

    /** `\,` `\;` `\n` `\\` as RFC 5545 writes them. */
    private fun unescape(value: String): String {
        val out = StringBuilder()
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character == '\\' && index + 1 < value.length) {
                when (val next = value[index + 1]) {
                    'n', 'N' -> out.append('\n')
                    else -> out.append(next)
                }
                index += 2
            } else {
                out.append(character)
                index++
            }
        }
        return out.toString()
    }

    /** Bounds on what a stranger's rule can make this walk. */
    private const val MAX_INTERVAL = 520
    private const val MAX_COUNT = 5_000
    private const val MAX_BLOCKS = 100_000L

    private val COMPACT = java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss")
        .withResolverStyle(ResolverStyle.STRICT)
    private val DATE = java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd")
        .withResolverStyle(ResolverStyle.STRICT)
}
