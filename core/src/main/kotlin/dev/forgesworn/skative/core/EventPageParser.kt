package dev.forgesworn.skative.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * What an event's own page said about it (decisions-v0.2 §18f, door 1).
 *
 * Everything is optional except [url], because a page is somebody else's and
 * says what it says. The form fills in the fields that are here and leaves the
 * rest for the rider; nothing in this class is published until they save.
 */
data class PastedEvent(
    val title: String?,
    val startDate: LocalDate? = null,
    /** Null for a whole-day event, which is what a date with no clock means. */
    val startTime: LocalTime? = null,
    /** The last day when the page gave an end; the form decides how much of it it can show. */
    val endDate: LocalDate? = null,
    val endTime: LocalTime? = null,
    /** The zone the times are in: always the one the parser was given, which is where an offset on the page has been converted to. */
    val zone: String? = null,
    val placeName: String? = null,
    val address: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val price: PriceGuess? = null,
    /** The event's own link when the page named one, else the page that was pasted; null if neither is a usable web link. */
    val url: String?,
    val description: String? = null,
    val organiser: String? = null,
    val source: Source = Source.EVENT_DATA,
) {
    /** Where the facts came from, which is what the form says about how much to trust them. */
    enum class Source {
        /** A schema.org Event the page described itself with. */
        EVENT_DATA,

        /** Only the page's Open Graph title and description: a headline, not an event. */
        OPEN_GRAPH,
    }
}

/**
 * A page's price, before the form has decided how to show it.
 *
 * [currency] is null when the page named none; [PriceFields.of] reads that as
 * pounds, which is the only currency the form's amount can hold.
 */
data class PriceGuess(
    val free: Boolean,
    val amount: String? = null,
    val currency: String? = null,
)

/**
 * The price as the form's fields hold it: a label, an amount and the page's
 * own currency, which travels with the amount all the way to the event's
 * price tag (a ten-euro entry is published as 10 EUR, never as 10 GBP).
 */
data class PriceFields(val label: String, val amount: String, val currency: String = "GBP") {
    companion object {
        /**
         * Free is the label "Free" with an amount of 0, which is the zero price
         * [EventFunding.isFree] reads as no price at all. Anything else is the
         * amount in the page's currency (pounds when the page named none).
         */
        fun of(price: PriceGuess): PriceFields? {
            if (price.free) return PriceFields(label = "Free", amount = "0")
            val amount = price.amount?.takeIf { it.isNotBlank() } ?: return null
            val currency = price.currency?.uppercase()?.takeIf { c -> c.length == 3 && c.all { it in 'A'..'Z' } } ?: "GBP"
            return PriceFields(label = "", amount = amount, currency = currency)
        }
    }
}

/**
 * Reads an event's page: its schema.org Event JSON-LD, else its Open Graph
 * headline (decisions-v0.2 §18f, door 1; docs/plans/2026-10-05-paste-a-link-event.md).
 *
 * Pure and forgiving. The page is a stranger's and may be a WordPress plugin's
 * output, a hand-edited Squarespace block or a login wall, so every step that
 * can fail is skipped rather than raised: a broken block is passed over, an
 * odd date is left out, and the answer is null only when the page said
 * nothing usable at all.
 */
object EventPageParser {

    const val MAX_DESCRIPTION: Int = 2000
    const val MAX_TITLE: Int = 200
    const val MAX_PLACE: Int = 200
    const val MAX_ADDRESS: Int = 300
    const val MAX_ORGANISER: Int = 200
    const val MAX_URL: Int = 2000
    const val MAX_PRICE: Int = 100_000

    /** A tag longer than this is not one we read: the scan never looks further than this for its end. */
    private const val MAX_TAG = 2048

    /** A JSON-LD block bigger than this, or nested deeper than [MAX_NESTING], is somebody's attack and not an event. */
    private const val MAX_BLOCK = 256 * 1024
    private const val MAX_NESTING = 64
    private const val MAX_BLOCKS = 32
    private const val MAX_EVENTS = 50

    // Lenient on the three ways a page's JSON-LD is most often not quite JSON.
    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        isLenient = true
        allowTrailingComma = true
        allowComments = true
    }

    /**
     * @param finalUrl the page's address after redirects: the fallback link,
     *   and what a relative link on the page is resolved against.
     * @param zone the zone the form publishes in (the phone's): a time with no
     *   offset is read in it, and one with an offset or "Z" is converted to it.
     * @param today decides which of several events is the first upcoming one.
     */
    fun parse(
        html: String,
        finalUrl: String,
        zone: ZoneId,
        today: LocalDate = LocalDate.now(zone),
    ): PastedEvent? {
        val meta = openGraph(html)
        val pasted = safeUrl(finalUrl)
        val candidates = ArrayList<JsonObject>()
        for (block in jsonLdBlocks(html)) collect(block, candidates, 0)
        val events = candidates.take(MAX_EVENTS).mapNotNull { readEvent(it, pasted, zone, meta) }
        val chosen = events.firstOrNull { upcoming(it, today) } ?: events.firstOrNull()
        if (chosen != null) return chosen
        val title = meta["og:title"]?.let { line(it, MAX_TITLE) }?.takeIf { it.isNotEmpty() } ?: return null
        return PastedEvent(
            title = title,
            url = pasted,
            description = meta["og:description"]?.let { cap(plain(it)) }?.takeIf { it.isNotEmpty() },
            source = PastedEvent.Source.OPEN_GRAPH,
        )
    }

    // ---- finding the blocks -------------------------------------------------

    /**
     * The JSON-LD blocks, found by one linear pass with `indexOf`.
     *
     * Not a regex: `<script ...>(.*?)</script>` rescans to the end of the page
     * from every unclosed `<script`, which is quadratic, and a hostile page of
     * two megabytes of them would hold a core for most of an hour. Here every
     * position is visited a bounded number of times: the next `>` is cached,
     * a tag longer than [MAX_TAG] is skipped, and a missing closer ends the scan.
     */
    private fun jsonLdBlocks(html: String): List<JsonElement> {
        val out = ArrayList<JsonElement>()
        val gt = NextGt(html)
        var i = 0
        while (out.size < MAX_BLOCKS) {
            val open = html.indexOf("<script", i, ignoreCase = true)
            if (open < 0) break
            val afterName = open + "<script".length
            if (afterName < html.length && !(html[afterName].isWhitespace() || html[afterName] == '>' || html[afterName] == '/')) {
                i = afterName
                continue
            }
            val end = gt.after(afterName)
            if (end < 0) break
            if (end - open > MAX_TAG) {
                i = afterName
                continue
            }
            val close = html.indexOf("</script", end + 1, ignoreCase = true)
            if (close < 0) break
            val type = HtmlText.attributes(html.substring(afterName, end))["type"]
            i = close + "</script".length
            if (type == null || !type.trim().lowercase().startsWith("application/ld+json")) continue
            if (close - (end + 1) > MAX_BLOCK) continue
            val text = html.substring(end + 1, close)
                .replace("<!--", "").replace("-->", "")
                .replace("//<![CDATA[", "").replace("/*<![CDATA[*/", "").replace("]]>", "").replace("/*]]>*/", "")
                .trim()
            if (nestedTooDeep(text)) continue
            (parseLenient(text) ?: parseLenient(HtmlText.decode(text)))?.let { out += it }
        }
        return out
    }

    /** Brackets nested past [MAX_NESTING], outside strings: a parser stack-eater, not an event. */
    private fun nestedTooDeep(text: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> if (++depth > MAX_NESTING) return true
                ']', '}' -> depth--
            }
        }
        return false
    }

    private fun parseLenient(text: String): JsonElement? =
        if (text.isEmpty()) null else runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun collect(node: JsonElement, out: MutableList<JsonObject>, depth: Int) {
        if (depth > MAX_DEPTH) return
        when (node) {
            is JsonArray -> node.forEach { collect(it, out, depth + 1) }
            is JsonObject -> {
                node["@graph"]?.let { collect(it, out, depth + 1) }
                if (isEvent(node)) {
                    out += node
                    return
                }
                // A listing page: the first upcoming one is picked later.
                node["itemListElement"]?.let { collect(it, out, depth + 1) }
                if (types(node).contains("ListItem")) node["item"]?.let { collect(it, out, depth + 1) }
                node["mainEntity"]?.let { collect(it, out, depth + 1) }
            }
            else -> Unit
        }
    }

    private fun types(node: JsonObject): List<String> = when (val type = node["@type"]) {
        is JsonPrimitive -> listOf(type.content)
        is JsonArray -> type.mapNotNull { (it as? JsonPrimitive)?.content }
        else -> emptyList()
    }.map { it.trim().substringAfterLast('/').substringAfterLast(':') }

    /** Event itself or any subtype: SportsEvent, MusicEvent, Festival, CourseInstance and so on. */
    private fun isEvent(node: JsonObject): Boolean = types(node).any { type ->
        type == "Event" || type.endsWith("Event") || type in OTHER_EVENT_TYPES
    }

    private val OTHER_EVENT_TYPES = setOf("Festival", "CourseInstance", "Hackathon", "EventSeries")

    private fun upcoming(event: PastedEvent, today: LocalDate): Boolean {
        val last = event.endDate ?: event.startDate ?: return false
        return !last.isBefore(today)
    }

    // ---- reading one event --------------------------------------------------

    private fun readEvent(node: JsonObject, pasted: String?, zone: ZoneId, meta: Map<String, String>): PastedEvent? {
        val name = node["name"]?.let { text(it) }?.let { line(it, MAX_TITLE) }?.takeIf { it.isNotEmpty() }
        val start = node["startDate"]?.let { text(it) }?.let { stamp(it) }
        if (name == null && start == null) return null

        val end = node["endDate"]?.let { text(it) }?.let { stamp(it) }
        val schedule = schedule(start, end, zone)
        val place = place(node)
        val link = node["url"]?.let { text(it) }?.let { resolve(it, pasted) } ?: pasted
        return PastedEvent(
            title = name ?: meta["og:title"]?.let { line(it, MAX_TITLE) }?.takeIf { it.isNotEmpty() },
            startDate = schedule?.startDate,
            startTime = schedule?.startTime,
            endDate = schedule?.endDate,
            endTime = schedule?.endTime,
            zone = schedule?.zone,
            placeName = place?.name,
            address = place?.address,
            lat = place?.lat,
            lon = place?.lon,
            price = price(node),
            url = link,
            description = node["description"]?.let { text(it) }?.let { cap(plain(it)) }?.takeIf { it.isNotEmpty() },
            organiser = organiser(node),
        )
    }

    private class Stamp(val date: LocalDate, val time: LocalTime?, val offset: String?)

    private val stampPattern = Regex(
        """^(\d{4})-(\d{2})-(\d{2})(?:[T\s](\d{1,2}):(\d{2})(?::(\d{2})(?:[.,]\d+)?)?\s*(Z|[+-]\d{2}(?::?\d{2})?)?)?$""",
        RegexOption.IGNORE_CASE,
    )

    private fun stamp(raw: String): Stamp? {
        if (raw.length > 64) return null
        val m = stampPattern.matchEntire(raw.trim()) ?: return null
        return runCatching {
            val date = LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
            val time = m.groupValues[4].takeIf { it.isNotEmpty() }?.let {
                LocalTime.of(it.toInt(), m.groupValues[5].toInt(), m.groupValues[6].toIntOrNull() ?: 0)
            }
            val offset = m.groupValues[7].takeIf { it.isNotEmpty() && time != null }
            // An offset no zone has ("+99:00") costs the page its time and not the whole event.
            if (offset != null && !offset.equals("Z", ignoreCase = true) && runCatching { offsetOf(offset) }.isFailure) {
                Stamp(date, null, null)
            } else {
                Stamp(date, time, offset)
            }
        }.getOrNull()
    }

    private class Schedule(
        val startDate: LocalDate,
        val startTime: LocalTime?,
        val endDate: LocalDate?,
        val endTime: LocalTime?,
        val zone: String?,
    )

    private fun schedule(start: Stamp?, end: Stamp?, given: ZoneId): Schedule? {
        start ?: return null
        val validEnd = end?.takeIf { stampKey(it) >= stampKey(start) }
        // WordPress and friends write a whole-day event as midnight to
        // midnight. Nobody opens a jam at 00:00 with no end, so that is a day.
        val allDay = start.time == null ||
            (start.time == LocalTime.MIDNIGHT && (validEnd?.time == null || validEnd.time == LocalTime.MIDNIGHT || validEnd.time >= LocalTime.of(23, 59)))
        if (allDay) {
            // A midnight end is exclusive: 00:00 on the 15th to 00:00 on the
            // 16th is the 15th alone, not the 15th and the 16th.
            val endDay = if (validEnd?.time == LocalTime.MIDNIGHT) validEnd.date.minusDays(1) else validEnd?.date
            val last = endDay?.takeIf { it.isAfter(start.date) }
            return Schedule(start.date, null, last, null, null)
        }
        val startZoned = zoned(start, given)
        val endZoned = validEnd?.takeIf { it.time != null }?.let { zoned(it, given) }
        return Schedule(
            startDate = startZoned.toLocalDate(),
            startTime = startZoned.toLocalTime().withSecond(0).withNano(0),
            endDate = endZoned?.toLocalDate() ?: validEnd?.date,
            endTime = endZoned?.toLocalTime()?.withSecond(0)?.withNano(0),
            zone = startZoned.zone.id,
        )
    }

    private fun stampKey(stamp: Stamp): LocalDateTime = stamp.date.atTime(stamp.time ?: LocalTime.MIDNIGHT)

    /**
     * A clock the page gave, as the same instant in the given zone -- the zone
     * the form publishes in -- so the published instant equals the page's.
     * "Z" and a numeric offset are both converted; a clock with no offset is
     * already in the given zone.
     */
    private fun zoned(stamp: Stamp, given: ZoneId): ZonedDateTime {
        val local = stamp.date.atTime(stamp.time ?: LocalTime.MIDNIGHT)
        val offset = stamp.offset
        return when {
            offset == null -> local.atZone(given)
            offset.equals("Z", ignoreCase = true) -> local.atZone(ZoneOffset.UTC).withZoneSameInstant(given)
            else -> local.atZone(offsetOf(offset)).withZoneSameInstant(given)
        }
    }

    private fun offsetOf(text: String): ZoneOffset {
        val digits = text.substring(1).replace(":", "")
        val hours = digits.take(2)
        val minutes = digits.drop(2).ifEmpty { "00" }
        return ZoneOffset.of("${text[0]}$hours:$minutes")
    }

    // ---- the place ----------------------------------------------------------

    private class Place(val name: String?, val address: String?, val lat: Double?, val lon: Double?)

    private fun place(event: JsonObject): Place? {
        val attendance = event["eventAttendanceMode"]?.let { text(it) }.orEmpty()
        val online = attendance.endsWith("OnlineEventAttendanceMode")
        val location = event["location"] ?: return null
        val candidates = if (location is JsonArray) location.toList() else listOf(location)
        val physical = candidates.firstNotNullOfOrNull { placeOf(it) }
        return if (online) null else physical
    }

    private fun placeOf(node: JsonElement): Place? = when (node) {
        is JsonPrimitive -> line(node.content, MAX_PLACE).takeIf { it.isNotEmpty() && !it.startsWith("http", ignoreCase = true) }
            ?.let { Place(it, null, null, null) }

        is JsonObject -> {
            if (types(node).any { it == "VirtualLocation" }) {
                null
            } else {
                val geo = node["geo"] as? JsonObject
                val lat = number(geo?.get("latitude") ?: node["latitude"])
                val lon = number(geo?.get("longitude") ?: node["longitude"])
                val valid = lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)
                val name = node["name"]?.let { text(it) }?.let { line(it, MAX_PLACE) }?.takeIf { it.isNotEmpty() }
                val address = address(node["address"])
                if (name == null && address == null && !valid) {
                    null
                } else {
                    Place(name, address, lat.takeIf { valid }, lon.takeIf { valid })
                }
            }
        }

        else -> null
    }

    private fun address(node: JsonElement?): String? = when (node) {
        is JsonPrimitive -> line(node.content, MAX_ADDRESS).takeIf { it.isNotEmpty() }
        is JsonObject -> listOf("streetAddress", "addressLocality", "addressRegion", "postalCode", "addressCountry")
            .mapNotNull { key ->
                val value = node[key]
                (if (value is JsonObject) value["name"] else value)?.let { text(it) }?.let { line(it, MAX_ADDRESS) }?.takeIf { it.isNotEmpty() }
            }
            .distinct()
            .joinToString(", ")
            .let { clip(it, MAX_ADDRESS) }
            .takeIf { it.isNotEmpty() }

        else -> null
    }

    private fun number(node: JsonElement?): Double? = (node as? JsonPrimitive)?.content?.trim()?.toDoubleOrNull()

    // ---- the price ----------------------------------------------------------

    private class Offer(val amount: BigDecimal, val currency: String?)

    private fun price(event: JsonObject): PriceGuess? {
        val offers = ArrayList<Offer>()
        var sawZero = false
        fun visit(node: JsonElement, depth: Int) {
            if (depth > 3) return
            when (node) {
                is JsonArray -> node.forEach { visit(it, depth + 1) }
                is JsonObject -> {
                    node["offers"]?.let { visit(it, depth + 1) }
                    node["priceSpecification"]?.let { visit(it, depth + 1) }
                    val currency = node["priceCurrency"]?.let { text(it) }?.trim()?.uppercase()?.takeIf { it.length == 3 }
                    val raw = (node["price"] ?: node["lowPrice"])?.let { text(it) }?.take(64) ?: return
                    val amount = amountOf(raw) ?: return
                    val symbolCurrency = when {
                        raw.contains('£') -> "GBP"
                        raw.contains('€') -> "EUR"
                        raw.contains('$') -> "USD"
                        else -> null
                    }
                    if (amount.signum() == 0) sawZero = true else offers += Offer(amount, currency ?: symbolCurrency)
                }
                else -> Unit
            }
        }
        event["offers"]?.let { visit(it, 0) }
        if (offers.isNotEmpty()) {
            // Pounds first, because that is what the form can hold; then the cheapest.
            val pool = offers.filter { it.currency == "GBP" }.ifEmpty { offers.filter { it.currency == offers.first().currency } }
            val cheapest = pool.minBy { it.amount }
            return PriceGuess(free = false, amount = format(cheapest.amount), currency = cheapest.currency)
        }
        val accessibleForFree = (event["isAccessibleForFree"] as? JsonPrimitive)?.content.equals("true", ignoreCase = true)
        return if (sawZero || accessibleForFree) PriceGuess(free = true) else null
    }

    private val numberToken = Regex("""[.,]?\d[\d.,]*""")

    /**
     * The first number in a price: "10", "£10.00", "1,234.50", "10,00". A range
     * ("£5 - £10") is its first figure, never the digits run together. Null when
     * it is not a number, is longer than twelve characters, or is over
     * [MAX_PRICE]: an amount that size is the page's mistake, not a price.
     */
    private fun amountOf(raw: String): BigDecimal? {
        var token = numberToken.find(raw)?.value?.trimEnd('.', ',') ?: return null
        if (token.length > 12) return null
        token = when {
            '.' in token -> token.replace(",", "")
            token.count { it == ',' } == 1 && token.substringAfter(',').length in 1..2 -> token.replace(',', '.')
            else -> token.replace(",", "")
        }
        return runCatching { BigDecimal(token.trimEnd('.')) }.getOrNull()
            ?.takeIf { it.signum() >= 0 && it <= BigDecimal(MAX_PRICE) }
    }

    private fun format(amount: BigDecimal): String =
        if (amount.stripTrailingZeros().scale() <= 0) amount.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
        else amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()

    private fun organiser(event: JsonObject): String? {
        val node = event["organizer"] ?: event["organiser"] ?: return null
        val first = if (node is JsonArray) node.firstOrNull() else node
        val name = when (first) {
            is JsonObject -> first["name"]?.let { text(it) }
            is JsonPrimitive -> first.content
            else -> null
        }
        return name?.let { line(it, MAX_ORGANISER) }?.takeIf { it.isNotEmpty() }
    }

    // ---- Open Graph ---------------------------------------------------------

    /** The Open Graph title and description, by the same linear scan the script blocks get. */
    private fun openGraph(html: String): Map<String, String> {
        val out = HashMap<String, String>()
        val gt = NextGt(html)
        var i = 0
        while (out.size < 2) {
            val open = html.indexOf("<meta", i, ignoreCase = true)
            if (open < 0) break
            val afterName = open + "<meta".length
            if (afterName < html.length && !(html[afterName].isWhitespace() || html[afterName] == '/')) {
                i = afterName
                continue
            }
            val end = gt.after(afterName)
            if (end < 0) break
            if (end - open > MAX_TAG) {
                i = afterName
                continue
            }
            i = end + 1
            val attributes = HtmlText.attributes(html.substring(afterName, end))
            val key = (attributes["property"] ?: attributes["name"])?.trim()?.lowercase() ?: continue
            if (key != "og:title" && key != "og:description") continue
            val content = attributes["content"]?.takeIf { it.isNotBlank() } ?: continue
            out.putIfAbsent(key, content)
        }
        return out
    }

    /** The next `>` after a position, remembered, so a run of unclosed tags is not rescanned for each one. */
    private class NextGt(private val text: String) {
        private var at = -1
        private var none = false

        fun after(from: Int): Int {
            if (none) return -1
            if (at < from) {
                at = text.indexOf('>', from)
                if (at < 0) none = true
            }
            return at
        }
    }

    // ---- text ---------------------------------------------------------------

    private fun text(node: JsonElement, depth: Int = 0): String? = when {
        depth > 4 -> null
        node is JsonNull -> null
        node is JsonPrimitive -> node.content
        node is JsonObject -> (node["@value"] ?: node["name"])?.let { text(it, depth + 1) }
        node is JsonArray -> node.firstNotNullOfOrNull { text(it, depth + 1) }
        else -> null
    }

    /** Tags out, entities decoded, control characters gone, line breaks kept, trimmed. */
    internal fun plain(raw: String): String = HtmlText.plain(raw)

    private val lineBreaks = Regex("""\s*\n\s*""")

    /** [plain] on one line and at most [max] characters, for a title or a place. */
    private fun line(raw: String, max: Int): String =
        clip(plain(raw.take(max * 8)).replace(lineBreaks, " "), max)

    private fun cap(text: String): String = clip(text, MAX_DESCRIPTION)

    /** At most [max] characters, never ending on half a surrogate pair. */
    private fun clip(text: String, max: Int): String {
        if (text.length <= max) return text
        val cut = text.take(max)
        return (if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut).trimEnd()
    }

    private val userInfo = Regex("""^(https?://)[^/?#]*@""", RegexOption.IGNORE_CASE)

    /** An http(s) link of a sane length with no `user:password@`, or null. */
    private fun safeUrl(link: String?): String? {
        val text = link?.trim() ?: return null
        if (text.isEmpty() || text.length > MAX_URL) return null
        if (!text.startsWith("http://", ignoreCase = true) && !text.startsWith("https://", ignoreCase = true)) return null
        return userInfo.replace(text, "$1")
    }

    private fun resolve(link: String, base: String?): String? {
        val trimmed = link.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_URL) return null
        val decoded = HtmlText.decode(trimmed)
        base ?: return safeUrl(decoded)
        return safeUrl(runCatching { URI(base).resolve(decoded).toString() }.getOrNull())
    }

    private const val MAX_DEPTH = 8
}

/** Just enough HTML to turn a description into the plain text a form field holds. Every pass is linear. */
internal object HtmlText {

    private val entity = Regex("""&(#[xX][0-9a-fA-F]{1,8}|#\d{1,8}|[a-zA-Z][a-zA-Z0-9]{1,31});""")
    private val blankRuns = Regex("""\n{3,}""")
    private val spaceRuns = Regex(" {2,}")

    private val named = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "pound" to "£", "euro" to "€", "cent" to "¢", "yen" to "¥", "copy" to "©", "reg" to "®",
        "ndash" to "–", "mdash" to "—", "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
        "hellip" to "…", "middot" to "·", "bull" to "•", "times" to "×", "deg" to "°",
        "eacute" to "é", "egrave" to "è", "agrave" to "à", "aacute" to "á", "uuml" to "ü",
        "ouml" to "ö", "auml" to "ä", "ntilde" to "ñ", "ccedil" to "ç", "iacute" to "í", "oacute" to "ó",
    )

    /** Tags that end a line of text when they close (or are) a break. */
    private val lineEnders = setOf("br", "/p", "/div", "/li", "/tr", "/h1", "/h2", "/h3", "/h4", "/h5", "/h6")

    fun decode(text: String): String = entity.replace(text) { match ->
        val body = match.groupValues[1]
        when {
            body.startsWith("#x") || body.startsWith("#X") ->
                body.substring(2).toIntOrNull(16)?.let { codePoint(it) } ?: match.value

            body.startsWith("#") -> body.substring(1).toIntOrNull()?.let { codePoint(it) } ?: match.value
            else -> named[body] ?: named[body.lowercase()] ?: match.value
        }
    }

    /** A real character, or nothing for a surrogate or a value that is not one. */
    private fun codePoint(value: Int): String =
        if (Character.isValidCodePoint(value) && value !in 0xD800..0xDFFF) String(Character.toChars(value)) else ""

    /**
     * The attributes of a tag, from the text after its name up to its `>`:
     * names lowercased, values unquoted, the first of a repeat winning.
     */
    fun attributes(tag: String): Map<String, String> {
        val out = HashMap<String, String>()
        val n = tag.length
        var i = 0
        while (i < n) {
            while (i < n && (tag[i].isWhitespace() || tag[i] == '/')) i++
            val nameStart = i
            while (i < n && !tag[i].isWhitespace() && tag[i] != '=' && tag[i] != '/') i++
            if (i == nameStart) {
                i++
                continue
            }
            val name = tag.substring(nameStart, i).lowercase()
            while (i < n && tag[i].isWhitespace()) i++
            var value = ""
            if (i < n && tag[i] == '=') {
                i++
                while (i < n && tag[i].isWhitespace()) i++
                if (i < n && (tag[i] == '"' || tag[i] == '\'')) {
                    val quote = tag[i]
                    val close = tag.indexOf(quote, i + 1)
                    value = if (close < 0) tag.substring(i + 1) else tag.substring(i + 1, close)
                    i = if (close < 0) n else close + 1
                } else {
                    val valueStart = i
                    while (i < n && !tag[i].isWhitespace()) i++
                    value = tag.substring(valueStart, i)
                }
            }
            out.putIfAbsent(name, value)
        }
        return out
    }

    /** Whether [c] can start a tag name. */
    private fun isLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    /** [text] with its tags removed (a line ending for the ones that break a line), and whether there were any. */
    private fun stripTags(text: String): Pair<String, Boolean> {
        val out = StringBuilder(text.length)
        val n = text.length
        var found = false
        var gt = -1
        var noGt = false
        var i = 0
        while (i < n) {
            val c = text[i]
            if (c == '<' && i + 1 < n && (isLetter(text[i + 1]) || (text[i + 1] == '/' && i + 2 < n && isLetter(text[i + 2])))) {
                // The next `>` is remembered, so "<a <a <a ..." is not rescanned for each one.
                if (!noGt && gt < i) {
                    gt = text.indexOf('>', i)
                    if (gt < 0) noGt = true
                }
                if (!noGt && gt - i <= MAX_TAG) {
                    found = true
                    var j = i + 1
                    if (text[j] == '/') j++
                    while (j < gt && (isLetter(text[j]) || text[j].isDigit())) j++
                    val name = text.substring(i + 1, j).lowercase()
                    if (name in lineEnders) out.append('\n')
                    i = gt + 1
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString() to found
    }

    private const val MAX_TAG = 1024

    /**
     * Text a form field can hold: [max] characters of input at most (the rest is
     * not looked at), entities decoded, tags removed, line breaks kept, control
     * and invisible direction characters gone, trimmed.
     */
    fun plain(raw: String, max: Int = 20_000): String {
        val input = if (raw.length > max) raw.substring(0, max) else raw
        // Markup is often entity-encoded inside JSON ("&lt;p&gt;"), so the
        // entities come out first and the tags after; text that was encoded
        // twice gets its second layer decoded once the markup is gone.
        val once = decode(input)
        val (stripped, foundInDecoded) = stripTags(once)
        val hadTags = foundInDecoded && stripTags(input).second
        val decoded = if (foundInDecoded && !hadTags) decode(stripped) else stripped
        val clean = StringBuilder(decoded.length)
        var i = 0
        while (i < decoded.length) {
            val ch = decoded[i]
            when {
                ch == '\n' || ch == '\r' -> clean.append('\n')
                ch == '\t' || ch == ' ' || ch == '\u00A0' -> clean.append(' ')
                ch.isHighSurrogate() && i + 1 < decoded.length && decoded[i + 1].isLowSurrogate() -> {
                    clean.append(ch).append(decoded[i + 1])
                    i++
                }
                ch.isSurrogate() -> Unit // a lone half of a pair
                Character.isISOControl(ch) -> Unit
                ch == '\u200B' || ch == '\uFEFF' || ch == '\u200E' || ch == '\u200F' -> Unit
                ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069' -> Unit // text-direction overrides
                else -> clean.append(ch)
            }
            i++
        }
        val lines = clean.toString().lines().joinToString("\n") { line -> line.trim().replace(spaceRuns, " ") }
        return blankRuns.replace(lines, "\n\n").trim()
    }
}
