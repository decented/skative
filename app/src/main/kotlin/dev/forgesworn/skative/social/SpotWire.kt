package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.core.SpotSession
import dev.forgesworn.skative.protocol.SkativeSpot

/**
 * The local [Spot] as the kind 30581 of decisions v0.2 §12, and back again.
 *
 * The claim mapping's job is largely privacy -- blur the geohash, publish a
 * date and never a time. A spot needs none of that: it is a public place, and
 * the record is meant to help a stranger find it. So this mapping is nearly
 * total, and the two asymmetries in it are both about shape rather than
 * secrecy:
 *
 * - the description is the event *content*, so an empty description and no
 *   description are the same thing on the wire and are read back as none;
 * - a price's `note` and a session's `note`/`price` are local colour: §12's
 *   `price` tag is three fields wide and its `session` tag five, so those two
 *   do not travel and are read back as none;
 * - `onlineOnly` has no tag either. A record with a geohash is a place with a
 *   door, and a shop that is only a website is one the app's own seed says so
 *   about;
 * - coordinates are not tags. Precision 8 is about twenty metres, which is
 *   accurate enough to walk to, so a record that arrives from a stranger's
 *   client gets its latitude and longitude from the geohash.
 */
object SpotWire {

    fun toRecord(spot: Spot): SkativeSpot = SkativeSpot(
        id = spot.id,
        name = spot.name,
        kind = spot.kind,
        geohash = spot.geohash,
        sports = spot.sports,
        features = spot.features,
        surface = spot.surface,
        areaM2 = spot.areaM2,
        indoor = spot.indoor,
        lit = spot.lit,
        access = spot.access,
        hours = spot.hours,
        tz = spot.tz,
        website = spot.website,
        images = spot.photos,
        status = spot.status,
        source = spot.source,
        sourceRef = spot.sourceRef,
        prices = spot.prices.map { SkativeSpot.Price(it.label, it.amount, it.currency) },
        sessions = spot.sessions.map {
            SkativeSpot.Session(
                weekday = it.weekday,
                start = it.start,
                end = it.end,
                sports = it.sports,
                title = it.title,
            )
        },
        calendarUrl = spot.calendarUrl,
        phone = spot.phone,
        brands = spot.brands,
        carries = spot.carries,
        builtBy = spot.builtBy,
        builtYear = spot.builtYear,
        formats = spot.formats,
        minRiders = spot.minRiders,
        ages = spot.ages,
        covers = spot.covers,
        description = spot.description.orEmpty(),
    )

    fun toSpot(record: SkativeSpot, author: String, createdAt: Long): Spot {
        val decoded = record.geohash?.let { Geohash.decode(it) }
        return Spot(
            id = record.id,
            name = record.name,
            geohash = record.geohash,
            precision = record.geohash?.length ?: 0,
            kind = record.kind,
            latitude = decoded?.latitude,
            longitude = decoded?.longitude,
            sports = record.sports,
            features = record.features,
            surface = record.surface,
            areaM2 = record.areaM2,
            indoor = record.indoor,
            lit = record.lit,
            access = record.access,
            hours = record.hours,
            tz = record.tz,
            website = record.website,
            description = record.description.takeIf { it.isNotBlank() },
            photos = record.images,
            status = record.status,
            source = record.source,
            sourceRef = record.sourceRef,
            prices = record.prices.map { SpotPrice(it.label, it.amount, it.currency) },
            sessions = record.sessions.map {
                SpotSession(
                    title = it.title,
                    sports = it.sports,
                    weekday = it.weekday,
                    start = it.start,
                    end = it.end,
                )
            },
            calendarUrl = record.calendarUrl,
            phone = record.phone,
            brands = record.brands,
            carries = record.carries,
            builtBy = record.builtBy,
            builtYear = record.builtYear,
            formats = record.formats,
            minRiders = record.minRiders,
            ages = record.ages,
            covers = record.covers,
            updatedAt = createdAt,
            updatedBy = author.lowercase(),
        )
    }
}

/**
 * Which row a flag lives in.
 *
 * A flag is written the instant the rider taps Send, under a local id,
 * because they should see it whether or not there is signal in the car park.
 * The same flag then comes back off the relay under its event id -- and the
 * rider's own spot showed two flags where they had raised one. Re-keying the
 * row to the event id at publish time makes the relay's copy land on the row
 * that is already there.
 */
object SpotFlagRows {

    private val EVENT_ID = Regex("^[0-9a-f]{64}$")

    fun rowId(localId: String, eventId: String?): String =
        eventId?.takeIf { EVENT_ID.matches(it) } ?: localId
}
