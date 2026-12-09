package dev.forgesworn.skative.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The values Skative's own pickers offer for a spot's closed-vocabulary
 * fields (decisions-v0.2 §12).
 *
 * A [Spot] holds these as plain strings, so a record from another client can
 * carry a value this build has never heard of and still be shown. These lists
 * are what the app *writes*, not what it will read.
 */
object SpotVocabulary {

    const val KIND_PARK = "park"

    /** Shops share the spot model: same record, same flags, same photos (§12). */
    const val KIND_SHOP = "shop"

    /** Designs or builds parks. A business, not a place to skate (§13). */
    const val KIND_BUILDER = "builder"

    /** Ramps, modular equipment, surfaces (§13). */
    const val KIND_SUPPLIER = "supplier"

    /**
     * A brand: a company whose boards, wheels or bearings are under people
     * rather than a place anybody skates (§17).
     *
     * A listing, not a shop -- [onlineOnly] is true by default and most brands
     * have no door -- and it shares the spot model for the same reason shops
     * and builders do: the same 30581, the same ownership flow, the same
     * flags.
     */
    const val KIND_BRAND = "brand"

    /**
     * A coach: a person or a company who teaches riding, listing themselves
     * (§21a).
     *
     * In the spot model for the same reason a shop is: the listing has to be
     * claimable, and §12's claim flow -- well-known file, or the verifier
     * fallback for the many coaches with no domain -- already exists.
     */
    const val KIND_COACH = "coach"
    const val STATUS_UNKNOWN = "unknown"
    const val SOURCE_USER = "user"
    const val SOURCE_OSM = "osm"
    const val SOURCE_CLASSIC = "classic"

    /** Hand-curated from the businesses' own websites, not extracted from anyone (§13). */
    const val SOURCE_CURATED = "curated"

    val kinds: List<String> = listOf(
        "park", "indoor", "street", "pump-track", "bowl", "diy", "classic", "shop", "builder", "supplier", "brand",
        "coach",
    )

    /** §21a's two ways to be taught. Free text on the wire; these are what the form writes. */
    const val FORMAT_ONE_TO_ONE = "1to1"
    const val FORMAT_GROUP = "group"

    val formats: List<String> = listOf(FORMAT_ONE_TO_ONE, FORMAT_GROUP)

    /**
     * "1to1" as "One to one".
     *
     * [label] would give "1to1", which is a tag value and not a sentence, so
     * the one value that does not read as English gets said properly.
     */
    fun formatLabel(value: String): String = when (value.trim().lowercase()) {
        FORMAT_ONE_TO_ONE -> "One to one"
        FORMAT_GROUP -> "Group"
        else -> label(value)
    }

    /**
     * The age groups the coach form offers.
     *
     * Suggestions, not a closed set: coaches word this themselves ("4-7",
     * "school years 3-6") and a listing that cannot say what it actually
     * takes is a listing a parent cannot use. [Spot.ages] is free text.
     */
    val ageGroups: List<String> = listOf("under 5s", "5-8", "9-12", "13-17", "adults", "all ages")

    /**
     * The kinds a session outdoors happens at (§21b).
     *
     * Used to default the "weather dependent" switch on: everything here is
     * open to the sky, and an indoor park or a shop is not.
     */
    val outdoorKinds: List<String> = listOf(KIND_PARK, "street", "diy", "pump-track", "bowl", "classic")

    /** Whether a lesson at a spot of this kind is at the mercy of the weather (§21b). */
    fun isOutdoorKind(kind: String): Boolean = outdoorKinds.any { it.equals(kind.trim(), ignoreCase = true) }

    /**
     * Whether *this* spot is open to the sky (§21b).
     *
     * The kind alone is not enough. Radlands in Northampton is a classic
     * concrete park -- `kind` = `classic`, which [outdoorKinds] rightly
     * includes -- and it is under a roof, and [Spot.indoor] is the field that
     * says so. A coach announcing a lesson there was opening the form with
     * "Weather dependent" already on, so the listing warned parents that a
     * session indoors might be cancelled for rain.
     *
     * [isOutdoorKind] stays for the callers who only have a kind to go on.
     */
    fun isOutdoors(spot: Spot): Boolean = spot.indoor != true && isOutdoorKind(spot.kind)

    val sports: List<String> = listOf("skate", "scooter", "bmx")

    val features: List<String> = listOf(
        "bowl", "mini-ramp", "vert", "street", "rails", "ledges", "stairs", "flat", "pump-track", "foam-pit",
    )

    val surfaces: List<String> = listOf("concrete", "wood", "tarmac", "metal", "mixed")

    val accesses: List<String> = listOf("free", "paid", "private")

    val statuses: List<String> = listOf("open", "closed", "unknown")

    /** "pump-track" as "Pump track": good enough for every value in these lists. */
    fun label(value: String): String =
        value.replace('-', ' ').replaceFirstChar { it.uppercase() }
}

/**
 * Who built a park, and what a builder has built (decisions-v0.2 §13).
 *
 * The link is stored once, on the park, as `builtBy`. A builder's own listing
 * stores nothing: "which parks did this firm build" is a question answered by
 * looking at the parks. The seed files carry `builtParks` on a builder as a
 * convenience for whoever curates them, and this deliberately ignores it --
 * two lists that have to agree are two lists that will not, and the park is
 * the one a rider is standing in front of when they want to know.
 *
 * In memory rather than in SQL, like [SpotSearch] and [SpotFilters] and for
 * the same reason: the directory is a couple of thousand small rows, and a
 * `LIKE` over a comma-joined column would be a second implementation of a
 * rule that only needs one.
 */
object SpotBuilders {

    /** Whether a kind is a business rather than somewhere to skate. */
    fun isBusiness(kind: String): Boolean =
        kind.equals(SpotVocabulary.KIND_BUILDER, ignoreCase = true) ||
            kind.equals(SpotVocabulary.KIND_SUPPLIER, ignoreCase = true)

    /**
     * Every park crediting [builderId], in name order.
     *
     * Name order rather than the directory's, because the directory's order is
     * whatever the seed generator emitted and a rider reading a list of forty
     * parks wants to find one. A business never lists itself, however it came
     * to be credited on its own record.
     */
    fun builtParks(spots: List<Spot>, builderId: String): List<Spot> {
        val wanted = builderId.trim()
        if (wanted.isEmpty()) return emptyList()
        return spots
            .filter { it.id != builderId && it.builtBy.any { credit -> credit.equals(wanted, ignoreCase = true) } }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * The businesses a park credits, in the order the record published them.
     *
     * Published order, not name order: a park with a main contractor and a
     * ramp supplier named them in that order and the record is the only place
     * that fact survives. An id no record on this device matches is dropped
     * rather than shown as a blank row -- the directory not having heard of a
     * firm is not something to put on a rider's screen.
     */
    fun buildersOf(spots: List<Spot>, park: Spot): List<Spot> {
        val byId = spots.associateBy { it.id.lowercase() }
        // One firm is one row however many times the record credits it. A
        // record written by this app cannot name a builder twice, but one off
        // a relay was written by somebody else's, and a screen that draws the
        // same firm twice is a screen keying two rows the same.
        return park.builtBy.mapNotNull { byId[it.trim().lowercase()] }.distinctBy { it.id }
    }
}

/**
 * Brands, and the shops that stock them (decisions-v0.2 §17).
 *
 * The link is stored once, on the **shop**, as `carries` -- the same shape as
 * §13's `builtBy` on a park, and for the same reason. A brand's own listing
 * keeps no reverse list, so "who stocks this" is derived by looking at the
 * shops and there is exactly one place the two sides could disagree: there
 * is not one. The exception §17 allows is a *claimed* brand's own well-known
 * `stockists`, which is the brand's word rather than the directory's and is
 * shown separately as verified.
 *
 * In memory rather than in SQL, like [SpotBuilders] and [SpotSearch]: the
 * directory is a couple of thousand small rows, and a `LIKE` over a
 * comma-joined column would be a second implementation of one rule.
 */
object SpotBrands {

    /** Whether a kind is a brand listing. */
    fun isBrand(kind: String): Boolean = kind.equals(SpotVocabulary.KIND_BRAND, ignoreCase = true)

    /** Every brand listing on the device, in name order. */
    fun brands(spots: List<Spot>): List<Spot> =
        spots.filter { isBrand(it.kind) }.sortedBy { it.name.lowercase() }

    /**
     * The brands a shop's record names, in the order it published them.
     *
     * Published order, not name order, for [SpotBuilders.buildersOf]'s reason:
     * the shop said what it leads with. An id no listing on this device
     * matches is dropped rather than shown as a blank chip -- the directory
     * not having heard of a brand is not something to put on a screen.
     */
    fun carriedBy(spots: List<Spot>, shop: Spot): List<Spot> {
        val byId = spots.associateBy { it.id.lowercase() }
        return shop.carries.mapNotNull { byId[it.trim().lowercase()] }
    }

    /**
     * The shops whose `carries` names [brandId]: nearest first when the rider
     * has said where they are, name order when they have not.
     *
     * A shop with no location sorts *after* the ones that have one rather than
     * dropping out. An online-only stockist is still somewhere to buy a board,
     * and hiding it because it has no door would be the list arguing with the
     * `onlineOnly` flag the record carries.
     *
     * A listing never counts as its own stockist, however its record came to
     * name itself.
     */
    fun stockedBy(spots: List<Spot>, brandId: String, near: String?): List<Spot> {
        val wanted = brandId.trim().lowercase()
        if (wanted.isEmpty()) return emptyList()
        val stockists = spots.filter { spot ->
            !spot.id.equals(brandId, ignoreCase = true) &&
                spot.carries.any { it.trim().lowercase() == wanted }
        }
        val here = near?.takeIf { Geohash.decode(it) != null }
        return stockists.sortedWith(
            compareBy<Spot> { spot -> here?.let { SpotSearch.distanceMetres(spot, it) } ?: Double.MAX_VALUE }
                .thenBy { it.name.lowercase() },
        )
    }

    /**
     * The listing id for a brand a rider typed rather than picked.
     *
     * §17 lets the tag step create an unclaimed listing from a typed name, so
     * the id has to be a pure function of that name: two riders who type
     * "Death Skateboards" a hundred miles apart must produce the same
     * `brand:death-skateboards`, or the brand page splits in two and neither
     * half has all the clips.
     *
     * Null when nothing usable survives the slug, because an id of
     * `brand:` would be a row nobody could ever find again.
     */
    fun slugId(name: String): String? {
        val slug = name.trim().lowercase()
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotEmpty() }
            .joinToString("-")
            .take(MAX_SLUG)
            .trim('-')
        return slug.takeIf { it.isNotEmpty() }?.let { "$PREFIX$it" }
    }

    /** What every minted brand id starts with, so one is recognisable on sight. */
    const val PREFIX: String = "brand:"

    /** A spot id is capped at 96 characters by `SpotsRepository.isSafeSpotId`; a slug stays well inside it. */
    private const val MAX_SLUG = 64
}

/**
 * Coaches, and the places they cover (decisions-v0.2 §21a).
 *
 * A coach's listing carries the spots it covers, exactly as a shop carries the
 * brands it stocks and a park carries the firms that built it: the link is
 * stored once, on the side that asserts it, and the other side is derived. So
 * "which coaches work at this park" is a question answered by looking at the
 * coaches, and there is nowhere for two lists to disagree.
 *
 * **Nothing here is an attestation.** A coach saying they cover Watford Oxhey
 * is a coach saying it; the venue's word for it is §21d's `coaches-at`, which
 * lives in `protocol` and is resolved at read time by [CoachTrust]. A screen
 * that mixes the two would be a screen presenting a self-declaration as a
 * check.
 */
object SpotCoaches {

    /** Whether a kind is a coach listing. */
    fun isCoach(kind: String): Boolean = kind.equals(SpotVocabulary.KIND_COACH, ignoreCase = true)

    /** Every coach listing on the device, in name order. */
    fun coaches(spots: List<Spot>): List<Spot> =
        spots.filter { isCoach(it.kind) }.sortedBy { it.name.lowercase() }

    /**
     * Whether [coach] says it covers [spotId].
     *
     * Only the coach's own `covers` list, never the area cell: an area is a
     * county, and "this coach might be within fifty miles" is not the sentence
     * a spot page's "Coaching here" should be making.
     */
    fun coversSpot(coach: Spot, spotId: String): Boolean {
        val wanted = spotId.trim()
        if (wanted.isEmpty()) return false
        return coach.covers.any { it.trim().equals(wanted, ignoreCase = true) }
    }

    /** The coaches whose own listing names [spotId], in name order. */
    fun coveringSpot(spots: List<Spot>, spotId: String): List<Spot> =
        coaches(spots).filter { coversSpot(it, spotId) }

    /**
     * The spot listings a coach names, dropping ids this device has never
     * heard of.
     *
     * Published order rather than name order, like [SpotBuilders.buildersOf]:
     * a coach who lists their home park first meant to.
     */
    fun coveredSpots(spots: List<Spot>, coach: Spot): List<Spot> {
        val byId = spots.associateBy { it.id.lowercase() }
        return coach.covers.mapNotNull { byId[it.trim().lowercase()] }.distinctBy { it.id }
    }

    /**
     * The coaches who cover any of [spotIds] -- the spots a rider has actually
     * used -- in name order (§21f's "Get coached").
     *
     * Name order and not "most spots in common", because a ranking by overlap
     * would read as a recommendation, and Skative does not recommend coaches.
     */
    fun coveringAnyOf(spots: List<Spot>, spotIds: Collection<String>): List<Spot> {
        val wanted = spotIds.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.lowercase() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        return coaches(spots).filter { coach -> coach.covers.any { it.trim().lowercase() in wanted } }
    }

    /**
     * "Group, needs 3" -- the one line a group listing owes a rider.
     *
     * Null when the coach named no format, because an empty chip row is worse
     * than none.
     */
    fun formatLine(coach: Spot): String? {
        if (coach.formats.isEmpty()) return null
        val formats = coach.formats.joinToString(" · ") { SpotVocabulary.formatLabel(it) }
        val minimum = coach.minRiders?.takeIf { it > 1 && coach.formats.any { f -> f.equals(SpotVocabulary.FORMAT_GROUP, ignoreCase = true) } }
        return if (minimum == null) formats else "$formats, needs $minimum"
    }
}

/** A seed file: the spots, and the version that says whether it is newer than what was loaded. */
data class SpotSeed(
    val spots: List<Spot>,
    val version: Int? = null,
    val attribution: String? = null,
)

/**
 * Reads the JSON seed files under `catalogue/spots`.
 *
 * The seed files are generated (`gb-osm.json`) or hand-curated
 * (`classic-gb.json`) and ship in the APK. They are trusted about as far as
 * any file is: a malformed one leaves the rider with no directory, which is
 * worse than a rider with most of a directory, so a broken entry is skipped
 * and a broken file parses to nothing rather than throwing on first launch.
 *
 * A file may omit `geohash` or `lat`/`lon`, and this fills in whichever is
 * missing from the other. It may not omit both: a spot with no location is
 * still a spot (the rider's own "the bank behind Tesco"), it just does not
 * sort by distance.
 */
object SpotSeedLoader {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The entry as the file writes it: nulls omitted, unknown keys ignored. */
    @Serializable
    private data class SeedSpot(
        val id: String? = null,
        val name: String? = null,
        val kind: String? = null,
        val geohash: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val sports: List<String> = emptyList(),
        val features: List<String> = emptyList(),
        val surface: String? = null,
        val areaM2: Int? = null,
        val indoor: Boolean? = null,
        val lit: Boolean? = null,
        val access: String? = null,
        val hours: String? = null,
        /** The IANA zone the spot's clock runs on, when the file says. */
        val tz: String? = null,
        val website: String? = null,
        val description: String? = null,
        val status: String? = null,
        val source: String? = null,
        val sourceRef: String? = null,
        val prices: List<SpotPrice> = emptyList(),
        val sessions: List<SpotSession> = emptyList(),
        val calendarUrl: String? = null,
        val phone: String? = null,
        val brands: String? = null,
        /** §17: the brand ids a shop stocks. Repeatable `carries` on the wire. */
        val carries: List<String> = emptyList(),
        val onlineOnly: Boolean? = null,
        /** §13: the businesses that built this park. Repeatable `built_by` on the wire. */
        val builtBy: List<String> = emptyList(),
        val builtYear: Int? = null,
        /** §21a: a coach's formats, minimum group size, ages and the spots covered. */
        val formats: List<String> = emptyList(),
        val minRiders: Int? = null,
        val ages: List<String> = emptyList(),
        val covers: List<String> = emptyList(),
        /**
         * Epoch seconds or an ISO-8601 instant: the OSM importer writes the
         * timestamp it generated the file at, and a hand-curated file may write
         * either. Read as a string (the parser is lenient, so a bare number
         * arrives here too) and converted once, because a type mismatch on one
         * optional field must not cost the file its 2,600 spots.
         */
        val updatedAt: String? = null,
    )

    fun parse(text: String): SpotSeed = try {
        when (val element = json.parseToJsonElement(text)) {
            is JsonArray -> SpotSeed(spots = spotsIn(element))
            is JsonObject -> SpotSeed(
                spots = (element["spots"] as? JsonArray)?.let { spotsIn(it) }.orEmpty(),
                version = number(element, "version") ?: number(element, "schemaVersion"),
                attribution = (element["attribution"] as? JsonPrimitive)?.contentOrNull,
            )
            else -> SpotSeed(emptyList())
        }
    } catch (_: Exception) {
        SpotSeed(emptyList())
    }

    /**
     * The entries of one `spots` array, one at a time.
     *
     * Decoded per entry rather than as a whole list, because a single entry
     * with a value of the wrong type -- a weekday spelled "tuesday", an area
     * that arrived as a string -- would otherwise take the file's other two
     * and a half thousand spots down with it. A seed file is generated by a
     * script this app does not run, so one bad row is a thing that happens.
     */
    private fun spotsIn(array: JsonArray): List<Spot> = array.mapNotNull { element ->
        runCatching { json.decodeFromJsonElement(SeedSpot.serializer(), element) }.getOrNull()?.toSpot()
    }

    private fun number(element: JsonObject, key: String): Int? =
        (element[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    /** Every spot across several seed files, later files winning a duplicate id. */
    fun merge(seeds: List<SpotSeed>): List<Spot> {
        val byId = LinkedHashMap<String, Spot>()
        seeds.forEach { seed -> seed.spots.forEach { byId[it.id] = it } }
        return byId.values.toList()
    }

    private fun SeedSpot.toSpot(): Spot? {
        val id = id?.takeIf { it.isNotBlank() } ?: return null
        val name = name?.takeIf { it.isNotBlank() } ?: return null
        val hash = geohash?.trim()?.lowercase()?.takeIf { Geohash.decode(it) != null }
            ?: lat?.let { latitude -> lon?.let { Geohash.encode(latitude, it, Geohash.SPOT_PRECISION) } }
        val decoded = hash?.let { Geohash.decode(it) }
        return Spot(
            id = id,
            name = name.trim(),
            geohash = hash,
            precision = hash?.length ?: 0,
            kind = kind?.takeIf { it.isNotBlank() } ?: SpotVocabulary.KIND_PARK,
            latitude = lat ?: decoded?.latitude,
            longitude = lon ?: decoded?.longitude,
            sports = sports,
            features = features,
            surface = surface,
            areaM2 = areaM2?.takeIf { it > 0 },
            indoor = indoor,
            lit = lit,
            access = access,
            hours = hours,
            tz = tz,
            website = website,
            description = description,
            status = status?.takeIf { it.isNotBlank() } ?: SpotVocabulary.STATUS_UNKNOWN,
            source = source?.takeIf { it.isNotBlank() } ?: SpotVocabulary.SOURCE_USER,
            sourceRef = sourceRef,
            prices = prices,
            sessions = sessions.filter { it.weekday in 1..7 },
            calendarUrl = calendarUrl?.takeIf { it.isNotBlank() },
            phone = phone?.takeIf { it.isNotBlank() },
            brands = brands?.takeIf { it.isNotBlank() },
            carries = carries.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            onlineOnly = onlineOnly,
            // `builtParks` on a builder entry is deliberately not read: the
            // link lives on the park, and SpotBuilders derives the rest.
            builtBy = builtBy.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            builtYear = builtYear?.takeIf { it in PLAUSIBLE_BUILT_YEARS },
            formats = formats.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            minRiders = minRiders?.takeIf { it > 0 },
            ages = ages.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            covers = covers.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            updatedAt = epochSeconds(updatedAt),
        )
    }

    /**
     * What a `builtYear` is allowed to be, matching the protocol's own range.
     *
     * Anything outside it is a typo or a timestamp, and a park in the Bronze
     * Age on somebody's screen is worse than a park with no year at all.
     */
    private val PLAUSIBLE_BUILT_YEARS: IntRange = 1900..2100

    /** Epoch seconds from a number or an ISO-8601 instant; 0 from anything else. */
    private fun epochSeconds(value: String?): Long {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        text.toLongOrNull()?.let { return it }
        return try {
            java.time.Instant.parse(text).epochSecond
        } catch (_: Exception) {
            0
        }
    }
}

/**
 * Whose record this is, which is the whole of the preference order.
 *
 * Declaration order *is* the precedence (§12): a verified owner first, then
 * the rider, then friends, then anyone. The owner comes above the rider on
 * purpose -- a park that has proved it is the park knows its own opening hours
 * and its own prices better than a rider who wrote them down last summer, and
 * an owner who is wrong can be flagged like anybody else.
 */
enum class SpotAuthorTier {
    /** Proved they own the spot: a domain check, or a pinned Skative verifier. */
    OWNER,
    SELF,
    FRIEND,
    ANYONE,
}

/** One kind 30581, with who published it and when. */
data class SpotRecord(
    val spot: Spot,
    val author: String,
    /** Seconds since the epoch, as the event was created. */
    val createdAt: Long,
    val tier: SpotAuthorTier = SpotAuthorTier.ANYONE,
    /** The event id, when there is one, so the screen can link to it. */
    val eventId: String? = null,
)

/** The record that wins, and everything that lost, so the history stays visible. */
data class SpotResolution(
    val winner: SpotRecord?,
    val history: List<SpotRecord>,
)

/**
 * Which of several kind 30581s for one spot the app shows (decisions-v0.2 §12).
 *
 * "Anyone may publish a record for any spot id" is the design, so the merge
 * rule is the only thing standing between the directory and whoever last
 * shouted. The order is a verified owner's record, then the rider's own, then
 * a friend's, then anyone's, newest within each tier -- so a stranger cannot overwrite what the
 * rider wrote about their own local park by publishing a second later, and a
 * friend standing at the spot beats a stranger who has never been.
 *
 * Nothing is deleted. [SpotResolution.history] is every record, newest first,
 * which is what makes a bad edit visible rather than silent.
 */
object SpotMerge {

    fun resolve(
        records: List<SpotRecord>,
        self: String?,
        friends: Set<String>,
        verifiedOwners: Set<String> = emptySet(),
    ): SpotResolution {
        val me = self?.lowercase()
        val friendKeys = friends.map { it.lowercase() }.toSet()
        val ownerKeys = verifiedOwners.map { it.lowercase() }.toSet()
        // 30581 is addressable: one record per author, the newest they sent.
        val newestPerAuthor = records
            .groupBy { it.author.lowercase() }
            .mapValues { (_, theirs) -> theirs.maxBy { it.createdAt } }
            .values
            .map { record ->
                val author = record.author.lowercase()
                record.copy(
                    tier = when {
                        author in ownerKeys -> SpotAuthorTier.OWNER
                        me != null && author == me -> SpotAuthorTier.SELF
                        author in friendKeys -> SpotAuthorTier.FRIEND
                        else -> SpotAuthorTier.ANYONE
                    },
                )
            }
        val winner = newestPerAuthor.minWithOrNull(
            compareBy<SpotRecord> { it.tier.ordinal }.thenByDescending { it.createdAt },
        )
        return SpotResolution(
            winner = winner,
            history = newestPerAuthor.sortedWith(compareByDescending<SpotRecord> { it.createdAt }.thenBy { it.author }),
        )
    }
}

/**
 * Finding a spot by typing, and ordering what is found by how near it is.
 *
 * Two things a rider actually types: the name of the park, and the name of the
 * town it is in. The town is not a field -- OpenStreetMap does not reliably
 * carry one for a leisure=skate_park -- so it is read off the front of the
 * description, which is where every seed generator puts it.
 *
 * Ordering is by match quality first and distance second, because a rider who
 * typed something meant it; with an empty query, distance is all there is.
 */
object SpotSearch {

    /** How well a spot matched. Lower is better; these are ranks, not scores. */
    private const val RANK_NAME_PREFIX = 0
    private const val RANK_NAME_WORD = 1
    private const val RANK_NAME_CONTAINS = 2
    private const val RANK_DESCRIPTION = 3

    fun search(
        spots: List<Spot>,
        query: String,
        near: String? = null,
        limit: Int = Int.MAX_VALUE,
    ): List<Spot> {
        val needle = query.trim().lowercase()
        val ranked = if (needle.isEmpty()) {
            spots.map { it to 0 }
        } else {
            spots.mapNotNull { spot -> rank(spot, needle)?.let { spot to it } }
        }
        val here = near?.takeIf { Geohash.decode(it) != null }
        val ordered = ranked.sortedWith(
            compareBy<Pair<Spot, Int>> { it.second }
                .thenBy { pair -> here?.let { distance(pair.first, it) } ?: Double.MAX_VALUE }
                .thenBy { it.first.name.lowercase() },
        )
        return ordered.map { it.first }.take(limit)
    }

    /** The nearest spots to a geohash, or plain name order when there is no location. */
    fun nearest(spots: List<Spot>, near: String?, limit: Int = 20): List<Spot> {
        val here = near?.takeIf { Geohash.decode(it) != null }
            ?: return spots.sortedBy { it.name.lowercase() }.take(limit)
        return spots
            .mapNotNull { spot -> distance(spot, here)?.let { spot to it } }
            .sortedBy { it.second }
            .map { it.first }
            .take(limit)
    }

    /** Metres from [near] to [spot], or null when the spot has no location. */
    fun distanceMetres(spot: Spot, near: String?): Double? {
        val here = near ?: return null
        return distance(spot, here)
    }

    /**
     * The town-ish part of a description.
     *
     * Everything after the first comma ("Restored bumps, Hackney, London" ->
     * "Hackney, London"), or the whole first line when it is short enough to be
     * a place name on its own ("Portsmouth").
     *
     * The length cap is what stops a comma in prose being read as an address:
     * a hand-written description of a classic spot is a paragraph with commas
     * in it, and its second clause is not a town. A place name is short, so
     * anything that is not is refused rather than shown under a row where it
     * would push the useful part of the line off the screen.
     */
    fun town(spot: Spot): String? {
        val line = spot.description?.lineSequence()?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val afterComma = line.substringAfter(',', "").trim().trimEnd('.')
        if (afterComma.isNotEmpty()) return afterComma.takeIf { placeNameish(it) }
        return line.trimEnd('.').takeIf { placeNameish(it) && it.firstOrNull()?.isUpperCase() == true }
    }

    /** Short enough, and few enough words, to be somewhere rather than something. */
    private fun placeNameish(text: String): Boolean =
        text.length <= MAX_TOWN_CHARS &&
            text.split(' ', ',').count { it.isNotBlank() } <= MAX_TOWN_WORDS

    private fun rank(spot: Spot, needle: String): Int? {
        val name = spot.name.lowercase()
        return when {
            name.startsWith(needle) -> RANK_NAME_PREFIX
            name.split(' ', '-', '/').any { it.startsWith(needle) } -> RANK_NAME_WORD
            name.contains(needle) -> RANK_NAME_CONTAINS
            spot.description?.lowercase()?.contains(needle) == true -> RANK_DESCRIPTION
            else -> null
        }
    }

    private fun distance(spot: Spot, here: String): Double? =
        spot.geohash?.let { Geohash.distanceMetres(here, it) }

    private const val MAX_TOWN_WORDS = 4
    private const val MAX_TOWN_CHARS = 40
}
