package dev.forgesworn.skative.core

/**
 * The map of the rider's own tricks (decisions-v0.2 §20c).
 *
 * One pin per **spot**, never per clip. Where inside a park a trick happened
 * is not something the app knows -- §4 caps a claim's own precision at a 5 km
 * cell and no coordinate is ever stored on a claim -- and a spread of pins
 * across one skatepark would be inventing exactly that. So the coordinate on
 * a pin is the *spot's* own, out of the directory, and the number on it is how
 * many of the rider's clips are there.
 *
 * Pure, over claims and a directory lookup, for the same reason [BagSections]
 * and [ProgressionRules] are pure: what a count means is worth being able to
 * read and check without a database, a screen or a tile server.
 */
object TricksMap {

    /** One spot with the rider's clips on it. */
    data class Pin(
        val spotId: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
        /** The rider's clips at this spot, after the filters. */
        val clipCount: Int,
        /** How many distinct trick variants those clips are of. */
        val trickCount: Int,
        val landedCount: Int,
        /** Both not-landed outcomes together, as §20a keeps them. */
        val attemptCount: Int,
    )

    /**
     * The pins, and the clips the map cannot draw.
     *
     * [noSpotCount] is the chip §20c asks for. It is the honest remainder:
     * every clip that survived the filters and did not end up under a pin, so
     * the numbers on the screen add up to what the rider filmed.
     *
     * [filmedSpotIds] is every spot id the rider has *any* clip at, for
     * [sport] but before the "Fails & Bails" chip -- §39's "whether a spot
     * appears" is never filtered, only the count on it, so this is read off
     * the sport-only set rather than off [pins] itself.
     */
    data class Pins(val pins: List<Pin>, val noSpotCount: Int, val filmedSpotIds: Set<String> = emptySet())

    /** One spot in the directory the rider has never filmed at (§39). */
    data class NotYetPin(
        val spotId: String,
        val name: String,
        val latitude: Double,
        val longitude: Double,
    )

    /**
     * The pins for a set of claims.
     *
     * [sport] is a filter rather than a required argument because the Bag is
     * already per sport -- the tab *is* the chip -- and null is what the
     * Timeline or a test wants when it means "all of them".
     * [failsAndBailsOnly] is §20c's other chip: the same claims, counted for
     * the slams alone.
     */
    fun pins(
        claims: List<Claim>,
        spotsById: Map<String, Spot>,
        sport: Sport? = null,
        failsAndBailsOnly: Boolean = false,
    ): Pins {
        val bySport = claims.filter { sport == null || it.sport == sport }
        val chosen = bySport
            // §30: sketchy has its own row, so "Fails & Bails" stays the two
            // outcomes its name says, not every not-landed clip.
            .filter { !failsAndBailsOnly || it.outcome.isFailOrBail }

        // A claim naming a spot this phone has no record of counts as "no
        // spot". It is not the same fact -- the rider did tag a park -- but it
        // is the same thing for a map: there is no coordinate to draw it at. A
        // spot id can outlive its record (a directory row cleared, a spot a
        // friend's claim named and this phone never seeded), and both
        // alternatives are worse than counting it: dropping the clip silently
        // would leave the chips adding up to less than the Bag, and guessing a
        // coordinate would put a pin somewhere the rider has never been.
        val (placed, unplaced) = chosen.partition { claim ->
            val spot = claim.spotId?.let { spotsById[it] }
            spot != null && position(spot) != null
        }

        val pins = placed
            .groupBy { it.spotId!! }
            .mapNotNull { (spotId, atSpot) ->
                val spot = spotsById[spotId] ?: return@mapNotNull null
                val position = position(spot) ?: return@mapNotNull null
                Pin(
                    spotId = spotId,
                    name = spot.name,
                    latitude = position.first,
                    longitude = position.second,
                    clipCount = atSpot.size,
                    trickCount = atSpot.map { it.variantKey }.toSet().size,
                    landedCount = atSpot.count { it.outcome == Outcome.LANDED },
                    attemptCount = atSpot.count { it.outcome.isAttempt },
                )
            }
            // Busiest first, then alphabetical: a stable order, so a sheet
            // opened from a list and a pin tapped on the map cannot disagree,
            // and so a test can name what it expects.
            .sortedWith(compareByDescending<Pin> { it.clipCount }.thenBy { it.name })

        return Pins(
            pins = pins,
            noSpotCount = unplaced.size,
            filmedSpotIds = bySport.mapNotNull { it.spotId }.toSet(),
        )
    }

    /**
     * Every spot and park in the directory for [sport], marked "not yet"
     * (§39): the Bag's map shows the whole directory, not only the spots
     * the rider has a pin on.
     *
     * [filmedSpotIds] is [Pins.filmedSpotIds] -- a spot already filmed gets
     * its ordinary [Pin] and never a second, muted one here.
     */
    fun notYet(allSpots: List<Spot>, sport: Sport?, filmedSpotIds: Set<String>): List<NotYetPin> =
        allSpots
            .asSequence()
            .filter { sport == null || sport.id in it.sports }
            .filterNot { it.id in filmedSpotIds }
            .mapNotNull { spot ->
                val position = position(spot) ?: return@mapNotNull null
                NotYetPin(spotId = spot.id, name = spot.name, latitude = position.first, longitude = position.second)
            }
            .sortedBy { it.name }
            .toList()

    /**
     * Where a spot is, or null when nobody has ever said.
     *
     * The stored coordinate first and the geohash's centre second: §12 keeps
     * both, the coordinate is what a seeded record carries, and a precision-8
     * cell is about twenty metres, which is the same park either way.
     */
    private fun position(spot: Spot): Pair<Double, Double>? {
        val lat = spot.latitude
        val lon = spot.longitude
        if (lat != null && lon != null) return lat to lon
        val cell = spot.geohash?.takeIf { it.isNotBlank() }?.let { Geohash.decode(it) } ?: return null
        return cell.latitude to cell.longitude
    }
}
