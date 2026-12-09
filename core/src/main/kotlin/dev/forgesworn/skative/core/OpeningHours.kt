package dev.forgesworn.skative.core

import java.time.Instant
import java.time.ZoneId

/**
 * The common subset of OpenStreetMap's `opening_hours` syntax
 * (decisions-v0.2 §12).
 *
 * The real grammar has holidays, week numbers, sunset offsets, comments and
 * nesting. This is not that parser and does not pretend to be one. It reads
 * what a skatepark or a skate shop actually writes -- `Mo-Fr 10:00-22:00;
 * Sa,Su 09:00-18:00`, `24/7`, `off`, `Apr-Sep Mo-Fr 08:00-21:30` -- and
 * anything it does not recognise makes the whole string *not understood*, at
 * which point [isOpenAt] returns null and the screen shows the raw text.
 *
 * That failure mode is the design. "Open now" is a claim that sends somebody
 * on a bus, and a parser that guesses at a rule it half-read would send them
 * to a padlocked gate with more confidence than the rider who typed the string
 * ever had. Not knowing is a legitimate answer; being wrong is not.
 *
 * Three OSM conventions are honoured because they change the answer:
 *
 * - later rules override earlier ones, so `Mo-Su 10:00-20:00; Tu off` closes
 *   Tuesday rather than opening it twice;
 * - a span whose end is not after its start runs past midnight, so `Fr
 *   20:00-02:00` is still open at one on Saturday morning;
 * - a month selector narrows a rule to those months, wrap-around included, so
 *   `Oct-Mar` means the winter and not October alone.
 *
 * The months matter more than they look. Thetford's park writes `Apr-Sep
 * Mo-Fr 08:00-21:30; ...; Oct-May Mo-Fr 08:00-19:30; ...`; dropping the month
 * selectors and keeping the rules left the last season overriding all the
 * others, so a July evening at eight was reported shut on the strength of a
 * winter timetable.
 *
 * Public-holiday rules (`PH ...`) are still dropped rather than refused: they
 * need a holiday calendar this app does not carry, and a park that writes one
 * is otherwise perfectly readable.
 */
data class OpeningHours(
    /** Exactly what the record said, for the screen to fall back to. */
    val raw: String,
    /**
     * Open spans per ISO weekday (1 = Monday … 7 = Sunday), in minutes from
     * that day's midnight. A span may end past 1440, which is how a night that
     * runs into the next morning is held.
     *
     * This is the whole timetable only when [monthSpans] is empty. When the
     * timetable changes with the season this is January's week and nothing
     * more -- ask [weekOf] or [isOpenAt], which know what month it is.
     */
    val spans: Map<Int, List<IntRange>>,
    /** Whether the string parsed. False means [isOpenAt] cannot answer. */
    val understood: Boolean,
    /** `24/7`: shown as one line rather than seven identical ones. */
    val alwaysOpen: Boolean = false,
    /**
     * The week as it stands in each month (1 = January … 12 = December), for
     * a timetable that changes with the season. Empty when every rule applies
     * all year, which is the ordinary case.
     */
    val monthSpans: Map<Int, Map<Int, List<IntRange>>> = emptyMap(),
) {

    /** The week that applies in [month] (1 = January … 12 = December). */
    fun weekOf(month: Int): Map<Int, List<IntRange>> = monthSpans[month] ?: spans

    /**
     * Whether the place is open at [instant] in its own [zone], or null when
     * the syntax was not understood.
     *
     * The zone is the *park's*, not the rider's: a timetable on a wall in
     * Liverpool is in Liverpool's time whoever is reading it.
     */
    fun isOpenAt(instant: Instant, zone: ZoneId): Boolean? {
        if (!understood) return null
        if (alwaysOpen) return true
        val local = instant.atZone(zone)
        val minutes = local.hour * 60 + local.minute
        if (weekOf(local.monthValue)[local.dayOfWeek.value].orEmpty().any { minutes in it }) return true
        // Yesterday's late session, still running: `Fr 20:00-02:00` holds a
        // span of 1200..1560, and 01:00 today is minute 1500 of yesterday.
        // Yesterday is asked about in yesterday's month, which on the first of
        // April is a different timetable from today's.
        val previous = local.minusDays(1)
        return weekOf(previous.monthValue)[previous.dayOfWeek.value].orEmpty()
            .any { minutes + MINUTES_IN_DAY in it }
    }

    /**
     * The week as a rider reads it: one line per run of days that share their
     * hours, and a line for the days nothing opens. A seasonal timetable gets
     * its months in front of each line, because "Mon–Fri 08:00–21:30" on its
     * own would be true for half the year and a lie for the other half.
     */
    fun describe(): List<String> {
        if (!understood) return if (raw.isBlank()) emptyList() else listOf(raw)
        if (alwaysOpen) return listOf("Every day, all day")
        if (monthSpans.isEmpty()) return weekLines(spans)
        return seasons().flatMap { season ->
            weekLines(season.week).map { "${season.label} $it" }
        }
    }

    private data class Season(val label: String, val week: Map<Int, List<IntRange>>)

    /**
     * The year cut into runs of months that share a week, starting wherever
     * the timetable actually changes -- so a winter written `Oct-Mar` comes
     * back as one season and not as two split across New Year.
     */
    private fun seasons(): List<Season> {
        val weeks = (1..12).map { weekOf(it) }
        val start = (0 until 12).firstOrNull { weeks[it] != weeks[(it + 11) % 12] } ?: 0
        val out = mutableListOf<Season>()
        var index = 0
        while (index < 12) {
            val from = (start + index) % 12
            var length = 1
            while (index + length < 12 && weeks[(start + index + length) % 12] == weeks[from]) length++
            val to = (start + index + length - 1) % 12
            val label = if (from == to) MONTH_NAMES[from] else "${MONTH_NAMES[from]}–${MONTH_NAMES[to]}"
            out += Season(label, weeks[from])
            index += length
        }
        return out
    }

    private fun weekLines(week: Map<Int, List<IntRange>>): List<String> {
        val lines = mutableListOf<String>()
        var day = 1
        while (day <= 7) {
            val text = dayText(week, day)
            var last = day
            while (last < 7 && dayText(week, last + 1) == text) last++
            lines += (if (last == day) DAY_NAMES[day - 1] else "${DAY_NAMES[day - 1]}–${DAY_NAMES[last - 1]}") +
                " " + text
            day = last + 1
        }
        return lines
    }

    private fun dayText(week: Map<Int, List<IntRange>>, day: Int): String {
        val ranges = week[day].orEmpty()
        if (ranges.isEmpty()) return "closed"
        return ranges.joinToString(", ") { "${clock(it.first)}–${clock(it.last + 1)}" }
    }

    private fun clock(minutes: Int): String {
        val wrapped = minutes % MINUTES_IN_DAY
        return "%02d:%02d".format(wrapped / 60, wrapped % 60)
    }

    companion object {

        private const val MINUTES_IN_DAY = 24 * 60

        private val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

        private val MONTH_NAMES = listOf(
            "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
        )

        private val DAY_CODES = mapOf(
            "mo" to 1, "tu" to 2, "we" to 3, "th" to 4, "fr" to 5, "sa" to 6, "su" to 7,
        )

        private val TIME = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$")

        /** `apr` … `dec`, in month order, so a name resolves to its number. */
        private val MONTH_CODES = listOf(
            "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
        ).withIndex().associate { (index, name) -> name to index + 1 }

        private val ALL_MONTHS = (1..12).toSet()

        /** Never throws and never returns null: an unreadable string is a readable failure. */
        fun parse(text: String?): OpeningHours {
            val raw = text?.trim().orEmpty()
            if (raw.isEmpty()) return OpeningHours(raw = raw, spans = emptyMap(), understood = false)
            val normalised = raw.lowercase()
            if (normalised == "24/7" || normalised == "24/7 open") {
                return OpeningHours(raw = raw, spans = allDay(), understood = true, alwaysOpen = true)
            }

            // One week per month, all twelve replayed together, so that later
            // rules override earlier ones *within a season* rather than across
            // the whole year.
            val weekByMonth = (1..12).associateWith { HashMap<Int, List<IntRange>>() }
            var sawSomething = false
            var sawSeason = false
            for (rule in raw.split(';')) {
                when (val parsed = parseRule(rule)) {
                    // A rule that cannot be read makes the whole string
                    // untrustworthy: half a timetable is not a timetable.
                    Rule.Unreadable -> return OpeningHours(raw = raw, spans = emptyMap(), understood = false)
                    Rule.Ignored -> Unit
                    is Rule.Days -> {
                        sawSomething = true
                        if (parsed.months != ALL_MONTHS) sawSeason = true
                        for (month in parsed.months) {
                            val week = weekByMonth.getValue(month)
                            parsed.days.forEach { day -> week[day] = parsed.ranges }
                        }
                    }
                }
            }
            if (!sawSomething) return OpeningHours(raw = raw, spans = emptyMap(), understood = false)

            val monthWeeks = weekByMonth.mapValues { (_, week) -> week.filterValues { it.isNotEmpty() }.toMap() }
            return OpeningHours(
                raw = raw,
                spans = monthWeeks.getValue(1),
                understood = true,
                monthSpans = if (sawSeason) monthWeeks else emptyMap(),
            )
        }

        private sealed interface Rule {
            /**
             * Days and their spans, in [months]. An empty [ranges] closes
             * those days; [months] is every month when the rule said nothing
             * about the season.
             */
            data class Days(val days: List<Int>, val ranges: List<IntRange>, val months: Set<Int>) : Rule

            /** A holiday or a comment: not evaluable, and not a reason to give up. */
            data object Ignored : Rule

            data object Unreadable : Rule
        }

        private fun parseRule(rule: String): Rule {
            val text = rule.trim().lowercase()
            if (text.isEmpty()) return Rule.Ignored
            // Public holidays and school holidays need a calendar this app does
            // not carry. Dropping them leaves the ordinary week intact.
            if (text.startsWith("ph") || text.startsWith("sh")) return Rule.Ignored

            val tokens = text.split(' ', '\t').filter { it.isNotBlank() }.toMutableList()
            val months = mutableSetOf<Int>()
            while (tokens.isNotEmpty() && isMonthSelector(tokens.first())) {
                months += parseMonths(tokens.removeAt(0)) ?: return Rule.Unreadable
            }
            // A rule that is nothing but a season says nothing about hours.
            if (tokens.isEmpty()) return Rule.Ignored
            val inMonths = months.ifEmpty { ALL_MONTHS }

            val days = mutableListOf<Int>()
            while (tokens.isNotEmpty() && looksLikeDays(tokens.first())) {
                days += parseDays(tokens.removeAt(0)) ?: return Rule.Unreadable
            }
            val remainder = tokens.joinToString(" ")
            val everyDay = (1..7).toList()

            if (remainder == "off" || remainder == "closed") {
                return Rule.Days(days.ifEmpty { everyDay }, emptyList(), inMonths)
            }
            if (remainder == "24/7") {
                return Rule.Days(days.ifEmpty { everyDay }, listOf(0 until MINUTES_IN_DAY), inMonths)
            }
            if (remainder.isEmpty()) return Rule.Unreadable

            val ranges = parseSpans(remainder) ?: return Rule.Unreadable
            return Rule.Days(days.ifEmpty { everyDay }, ranges, inMonths)
        }

        private fun isMonthSelector(token: String): Boolean {
            val parts = token.split(',').flatMap { it.split('-') }
            return parts.isNotEmpty() && parts.all { it.isNotEmpty() && it.take(3) in MONTH_CODES }
        }

        /** `apr`, `apr-sep`, `oct-mar` (which wraps), `jan,feb`. */
        private fun parseMonths(token: String): Set<Int>? {
            val out = mutableSetOf<Int>()
            for (part in token.split(',')) {
                if (part.isBlank()) continue
                val ends = part.split('-')
                when (ends.size) {
                    1 -> out += MONTH_CODES[ends[0].take(3)] ?: return null
                    2 -> {
                        val from = MONTH_CODES[ends[0].take(3)] ?: return null
                        val to = MONTH_CODES[ends[1].take(3)] ?: return null
                        // Oct-Mar is the winter, not an empty range.
                        var month = from
                        while (true) {
                            out += month
                            if (month == to) break
                            month = if (month == 12) 1 else month + 1
                        }
                    }
                    else -> return null
                }
            }
            return out.takeIf { it.isNotEmpty() }
        }

        /**
         * One day: `mo`, `mon` or `monday`. The whole word is matched, not its
         * first two letters -- "weekends" read that way was Wednesday.
         */
        private fun dayOf(word: String): Int? =
            DAY_CODES[word] ?: DAY_CODES.entries.firstOrNull { (code, _) ->
                FULL_DAY_NAMES.getValue(code).let { word == it || word == it.take(3) || word == it.take(4) }
            }?.value

        private val FULL_DAY_NAMES = mapOf(
            "mo" to "monday", "tu" to "tuesday", "we" to "wednesday", "th" to "thursday",
            "fr" to "friday", "sa" to "saturday", "su" to "sunday",
        )

        /** Words that stand for several days at once. */
        private val DAY_GROUPS = mapOf(
            "weekend" to listOf(6, 7), "weekends" to listOf(6, 7),
            "weekday" to (1..5).toList(), "weekdays" to (1..5).toList(),
        )

        private fun looksLikeDays(token: String): Boolean =
            token.isNotEmpty() && token.split(',', '-').all { dayOf(it) != null || it in DAY_GROUPS }

        /** `mo`, `mo-fr`, `sa,su`, and the combinations of those. */
        private fun parseDays(token: String): List<Int>? {
            val out = mutableListOf<Int>()
            for (part in token.split(',')) {
                if (part.isBlank()) continue
                DAY_GROUPS[part]?.let { out += it; continue }
                val ends = part.split('-')
                when (ends.size) {
                    1 -> out += dayOf(ends[0]) ?: return null
                    2 -> {
                        val from = dayOf(ends[0]) ?: return null
                        val to = dayOf(ends[1]) ?: return null
                        // Mo-Fr, and also Sa-Tu, which wraps round the weekend.
                        var day = from
                        while (true) {
                            out += day
                            if (day == to) break
                            day = if (day == 7) 1 else day + 1
                        }
                    }
                    else -> return null
                }
            }
            return out.distinct().takeIf { it.isNotEmpty() }
        }

        /** `10:00-22:00`, or several of those separated by commas. */
        private fun parseSpans(text: String): List<IntRange>? {
            val out = mutableListOf<IntRange>()
            for (part in text.split(',')) {
                val ends = part.split('-').map { it.trim() }
                if (ends.size != 2) return null
                val from = minutes(ends[0]) ?: return null
                val to = minutes(ends[1]) ?: return null
                // A close that is not after the open runs into the next day:
                // 20:00-02:00 is six hours, not minus eighteen.
                val end = if (to > from) to else to + MINUTES_IN_DAY
                out += from until end
            }
            return out.takeIf { it.isNotEmpty() }
        }

        private fun minutes(time: String): Int? {
            val match = TIME.matchEntire(time.trim()) ?: return null
            return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
        }

        private fun allDay(): Map<Int, List<IntRange>> =
            (1..7).associateWith { listOf(0 until MINUTES_IN_DAY) }
    }
}

/**
 * The clock a spot's opening hours are read against (§12).
 *
 * OSM's `opening_hours` carries no zone, so one has to be supplied -- and it
 * must not be the rider's. A rider on holiday in Spain checking whether their
 * local park is open, or somebody looking up the park they grew up at from
 * another continent, was being answered in their own time zone: at the edges
 * of the day, the difference between "Open now" and a wasted journey.
 *
 * §12's seed data is GB, so Europe/London is the honest default rather than
 * the device's. A spot that is somewhere else says so with its own `tz`, which
 * is what the directory will need the day it outgrows Britain.
 */
object SpotZone {

    /** Where §12's seed data is. */
    val SEED_ZONE: java.time.ZoneId = java.time.ZoneId.of("Europe/London")

    /**
     * [spot]'s own zone, or [SEED_ZONE].
     *
     * A `tz` this build cannot resolve falls back rather than throwing: the
     * value arrives on a stranger's kind 30581, and one bad tag must not take
     * the whole spot screen with it.
     */
    fun of(spot: Spot): java.time.ZoneId = of(spot.tz)

    fun of(tz: String?): java.time.ZoneId =
        tz?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            ?: SEED_ZONE
}
