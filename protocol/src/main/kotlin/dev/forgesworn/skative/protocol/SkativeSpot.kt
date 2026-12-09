package dev.forgesworn.skative.protocol

/**
 * A spot record: kind 30581, addressable, one per spot id per author
 * (decisions v0.2 §12).
 *
 * Unlike a claim, a spot is not a private thing that has been deliberately
 * blurred. A skatepark is a public place and the whole point of the record is
 * that somebody else can find it, so the geohash goes out at precision 8 —
 * about twenty metres — rather than the claim's precision 5. The privacy cap
 * of §4 is about where a *rider* was, not where a park is.
 *
 * Two properties of the tag set are worth knowing:
 *
 * - the `g` tag repeats at precisions 8, 6 and 4. A relay filter matches a tag
 *   value exactly, so "every spot in this region" is only answerable if the
 *   record carries the region prefix itself;
 * - anybody may publish a 30581 for any spot id. This type is only the wire
 *   form; which of several records wins is [dev.forgesworn.skative.core]'s
 *   problem, not this one's.
 *
 * [parse] never throws and never rejects a record for a field it does not
 * understand: spot records come from strangers, and half a park is more use
 * than none.
 */
data class SkativeSpot(
    /** The `d` tag: `osm:way:123456` for a seeded spot, a UUID for a new one. */
    val id: String,
    val name: String,
    /** park | indoor | street | pump-track | bowl | diy | classic | shop | builder | supplier | brand | coach. Free text. */
    val kind: String = KIND_PARK,
    /** Geohash at precision 8, truncated by the builder if a caller hands over more. */
    val geohash: String? = null,
    /** `sport`, repeatable: skate, scooter, bmx. */
    val sports: List<String> = emptyList(),
    /** `feature`, repeatable: bowl, mini-ramp, vert, street, rails, ledges, stairs, flat, pump-track, foam-pit. */
    val features: List<String> = emptyList(),
    /** concrete | wood | tarmac | metal | mixed. */
    val surface: String? = null,
    /** `area`, in square metres. */
    val areaM2: Int? = null,
    val indoor: Boolean? = null,
    val lit: Boolean? = null,
    /** free | paid | private. */
    val access: String? = null,
    val hours: String? = null,
    /**
     * `tz`: the IANA zone the spot's own clock runs on.
     *
     * OSM's `opening_hours` carries no zone, so "open now" needs one from
     * somewhere -- and the *reader's* zone is the wrong answer for a rider who
     * has travelled. Optional, and a reader that does not recognise it falls
     * back to the seed's own zone rather than to the device's.
     */
    val tz: String? = null,
    /** The `url` tag: the spot's own website, not a media location. */
    val website: String? = null,
    /** `image`, repeatable: Blossom URLs of photos of the spot, uploaded in the clear. */
    val images: List<String> = emptyList(),
    /** open | closed | unknown. */
    val status: String = STATUS_UNKNOWN,
    /** osm | user | classic: where the record came from, which is what the attribution hangs on. */
    val source: String = SOURCE_USER,
    /** `ref`: `osm:way:123456` and the like, so a correction can be sent back upstream. */
    val sourceRef: String? = null,
    /** `price`, repeatable: what an indoor park charges to get in. */
    val prices: List<Price> = emptyList(),
    /** `session`, repeatable: the weekly timetable of a park that runs sessions. */
    val sessions: List<Session> = emptyList(),
    /** `calendar`: an ICS feed the app fetches for one-off sessions the timetable does not carry. */
    val calendarUrl: String? = null,
    val phone: String? = null,
    /** `brands`, free text: what a shop stocks. */
    val brands: String? = null,
    /**
     * `carries`, repeatable: the brand ids a shop stocks (decisions v0.2 §17).
     *
     * The structured half of [brands]. A picker writes ids here so the shop's
     * page can link to the brand's and the brand's page can list the shop;
     * [brands] keeps the names the picker could not match, because a brand
     * with no listing is still a brand the shop sells.
     */
    val carries: List<String> = emptyList(),
    /**
     * `built_by`, repeatable: the spot ids of the businesses that built this
     * park (§13). Held on the park and never on the builder -- see [BuiltBy].
     */
    val builtBy: List<String> = emptyList(),
    /** `built_year`: the year the park opened. */
    val builtYear: Int? = null,
    /**
     * `format`, repeatable: `1to1`, `group` (decisions v0.2 §21a).
     *
     * A coach's field, and empty on everything else. Free text on the wire for
     * [kind]'s reason: a coach who offers something this build has never heard
     * of is still a coach worth listing.
     */
    val formats: List<String> = emptyList(),
    /**
     * `min_riders`: how many have to book before a group session runs (§21a).
     *
     * The head count that answers it is the RSVP count on the lesson event
     * (§21b), not anything held here -- this is only the number the card
     * counts up to.
     */
    val minRiders: Int? = null,
    /** `ages`, repeatable: the age groups a coach takes, as they word it (§21a). */
    val ages: List<String> = emptyList(),
    /**
     * `spot`, repeatable: the spot ids a coach covers (§21a).
     *
     * The spots they actually turn up at. A roaming coach with no fixed base
     * says where they work with the [geohash] instead -- §21a's "a `g` at
     * precision 4", which is a county-sized cell and is published by the same
     * `g` tags every other record uses, so no reader needs a second rule.
     *
     * The tag is `spot` because that is the word §21a uses; the field is
     * `covers` because that is what a reader of a coach's listing is asking.
     */
    val covers: List<String> = emptyList(),
    /** The event content. */
    val description: String = "",
) {

    /**
     * One price on the door, as the pipe-joined `label|amount|currency` of §12.
     *
     * The amount is a string rather than a number because it is a printed
     * price, not arithmetic: "8.00" and "8" are the same money and different
     * signs on a wall, and a record that arrives saying "8.50" should come
     * back out saying "8.50".
     */
    data class Price(val label: String, val amount: String, val currency: String = "GBP") {

        /**
         * The tag value.
         *
         * The separator is stripped from each field rather than escaped: a
         * label containing a pipe would otherwise parse back as a different
         * price altogether, and no reader of a three-field value should have to
         * know an escaping scheme to be safe.
         */
        fun encode(): String = listOf(label, amount, currency).joinToString("|") { it.replace('|', '/').trim() }

        companion object {
            fun parse(value: String): Price? {
                val parts = value.split('|')
                if (parts.size < 3) return null
                val label = parts[0].trim()
                val amount = parts[1].trim()
                val currency = parts[2].trim()
                if (label.isEmpty() || amount.isEmpty() || currency.isEmpty()) return null
                return Price(label, amount, currency)
            }
        }
    }

    /**
     * One repeating slot in a park's week, as `weekday|start|end|sports|title`.
     *
     * [weekday] is ISO: 1 is Monday and 7 is Sunday, which is what
     * `java.time.DayOfWeek.getValue()` returns, so no client has to guess
     * whether the week starts on Sunday.
     */
    data class Session(
        val weekday: Int,
        val start: String,
        val end: String,
        val sports: List<String> = emptyList(),
        val title: String = "",
    ) {
        fun encode(): String = listOf(
            weekday.toString(),
            start,
            end,
            sports.joinToString(",") { it.replace('|', '/').replace(',', ' ').trim() },
            title.replace('|', '/').trim(),
        ).joinToString("|")

        companion object {
            private val TIME = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

            fun parse(value: String): Session? {
                val parts = value.split('|')
                if (parts.size < 3) return null
                val weekday = parts[0].trim().toIntOrNull()?.takeIf { it in 1..7 } ?: return null
                val start = parts[1].trim().takeIf { TIME.matches(it) } ?: return null
                val end = parts[2].trim().takeIf { TIME.matches(it) } ?: return null
                return Session(
                    weekday = weekday,
                    start = start,
                    end = end,
                    sports = parts.getOrNull(3)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
                    title = parts.drop(4).joinToString("|").trim(),
                )
            }
        }
    }

    /** The addressable coordinate `30581:<pubkey>:<d>`. */
    fun address(pubkey: String): String = "$KIND:${pubkey.normaliseHex()}:$id"

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = description)

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", id))
        add(listOf("name", name))
        add(listOf("kind", kind))
        geohashTags(geohash).forEach { add(listOf("g", it)) }
        sports.filter { it.isNotBlank() }.forEach { add(listOf("sport", it)) }
        features.filter { it.isNotBlank() }.forEach { add(listOf("feature", it)) }
        surface?.takeIf { it.isNotBlank() }?.let { add(listOf("surface", it)) }
        areaM2?.let { add(listOf("area", it.toString())) }
        indoor?.let { add(listOf("indoor", it.toString())) }
        lit?.let { add(listOf("lit", it.toString())) }
        access?.takeIf { it.isNotBlank() }?.let { add(listOf("access", it)) }
        hours?.takeIf { it.isNotBlank() }?.let { add(listOf("hours", it)) }
        tz?.takeIf { it.isNotBlank() }?.let { add(listOf("tz", it)) }
        website?.takeIf { it.isNotBlank() }?.let { add(listOf("url", it)) }
        images.filter { it.isNotBlank() }.forEach { add(listOf("image", it)) }
        prices.forEach { add(listOf("price", it.encode())) }
        sessions.forEach { add(listOf("session", it.encode())) }
        calendarUrl?.takeIf { it.isNotBlank() }?.let { add(listOf("calendar", it)) }
        phone?.takeIf { it.isNotBlank() }?.let { add(listOf("phone", it)) }
        brands?.takeIf { it.isNotBlank() }?.let { add(listOf("brands", it)) }
        carries.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { add(listOf("carries", it)) }
        formats.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { add(listOf("format", it)) }
        minRiders?.takeIf { it > 0 }?.let { add(listOf("min_riders", it.toString())) }
        ages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { add(listOf("ages", it)) }
        covers.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { add(listOf("spot", it)) }
        addAll(BuiltBy.tagsFor(builtBy, builtYear))
        add(listOf("status", status))
        add(listOf("source", source))
        sourceRef?.takeIf { it.isNotBlank() }?.let { add(listOf("ref", it)) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    companion object {
        const val KIND: Int = SkativeKinds.SPOT

        /** A spot is a public place: twenty metres, not five kilometres (§12). */
        const val GEOHASH_PRECISION: Int = 8

        /** The shorter `g` tags a regional relay query filters on. */
        val PREFIX_PRECISIONS: List<Int> = listOf(6, 4)

        const val KIND_PARK: String = "park"

        /** Shops share the spot model: same 30581, same flags, same photos (§12). */
        const val KIND_SHOP: String = "shop"

        /** So do the businesses: a builder designs or builds parks (§13). */
        const val KIND_BUILDER: String = "builder"

        /** And a supplier sells ramps, modular equipment and surfaces (§13). */
        const val KIND_SUPPLIER: String = "supplier"

        /** And a brand makes what is under the rider's feet (§17). */
        const val KIND_BRAND: String = "brand"

        /**
         * And a coach is a person or a company who teaches, listing themselves
         * (decisions v0.2 §21a).
         *
         * The same 30581, the same claim flow, the same flags as a shop --
         * which is the point of putting a coach in the spot model rather than
         * inventing a kind: a coach's listing has to be claimable, and §12's
         * claim machinery already exists and is already understood.
         */
        const val KIND_COACH: String = "coach"
        const val STATUS_UNKNOWN: String = "unknown"
        const val SOURCE_USER: String = "user"

        /** Hand-curated from the business's own website, not extracted from anyone (§13). */
        const val SOURCE_CURATED: String = "curated"

        private val GEOHASH = Regex("^[0123456789bcdefghjkmnpqrstuvwxyz]{1,12}$")

        /**
         * The `g` values a record carries: its own cell, then the region
         * prefixes, longest first and never duplicated.
         */
        fun geohashTags(geohash: String?): List<String> {
            val own = normaliseGeohash(geohash) ?: return emptyList()
            return (listOf(own) + PREFIX_PRECISIONS.filter { it < own.length }.map { own.take(it) }).distinct()
        }

        /** Lower-cased, truncated to precision 8, or null if it is not a geohash at all. */
        fun normaliseGeohash(geohash: String?): String? = geohash?.trim()?.lowercase()
            ?.takeIf { GEOHASH.matches(it) }
            ?.take(GEOHASH_PRECISION)

        fun parse(event: NostrEvent): SkativeSpot? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): SkativeSpot? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /** Never throws. A tag that will not parse is dropped, not fatal. */
        fun parseTags(tags: List<List<String>>, content: String): SkativeSpot? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            fun all(name: String): List<String> =
                tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }.filter { it.isNotEmpty() }

            val id = first("d")
            val name = first("name")
            val built = BuiltBy.parse(tags)
            if (id == null || name == null) {
                null
            } else {
                SkativeSpot(
                    id = id,
                    name = name,
                    kind = first("kind") ?: KIND_PARK,
                    // The longest `g` is the spot's own cell; the others are
                    // the region prefixes it was published with, and taking one
                    // of those would move the spot several kilometres.
                    geohash = all("g").mapNotNull { normaliseGeohash(it) }.maxByOrNull { it.length },
                    sports = all("sport"),
                    features = all("feature"),
                    surface = first("surface"),
                    areaM2 = first("area")?.toIntOrNull()?.takeIf { it > 0 },
                    indoor = first("indoor")?.toBooleanStrictOrNull(),
                    lit = first("lit")?.toBooleanStrictOrNull(),
                    access = first("access"),
                    hours = first("hours"),
                    tz = first("tz"),
                    website = first("url"),
                    images = all("image"),
                    status = first("status") ?: STATUS_UNKNOWN,
                    source = first("source") ?: SOURCE_USER,
                    sourceRef = first("ref"),
                    prices = all("price").mapNotNull { Price.parse(it) },
                    sessions = all("session").mapNotNull { Session.parse(it) },
                    calendarUrl = first("calendar"),
                    phone = first("phone"),
                    brands = first("brands"),
                    carries = all("carries").map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                    formats = all("format").map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                    minRiders = first("min_riders")?.toIntOrNull()?.takeIf { it > 0 },
                    ages = all("ages").map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                    covers = all("spot").map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                    builtBy = built.builders,
                    builtYear = built.year,
                    description = content,
                )
            }
        } catch (_: Exception) {
            null
        }

        /**
         * Splits `30581:<pubkey>:<d>`.
         *
         * A spot id is routinely `osm:way:123456`, so everything after the
         * second colon is the id — the same rule [SkativeClaim.parseAddress]
         * uses, for the same reason.
         */
        fun parseAddress(address: String): Triple<Int, String, String>? {
            val parts = address.split(':')
            if (parts.size < 3) return null
            val kind = parts[0].toIntOrNull() ?: return null
            val pubkey = parts[1]
            if (!Regex("^[0-9a-fA-F]{64}$").matches(pubkey)) return null
            val id = parts.drop(2).joinToString(":")
            if (id.isEmpty()) return null
            return Triple(kind, pubkey.normaliseHex(), id)
        }
    }
}
