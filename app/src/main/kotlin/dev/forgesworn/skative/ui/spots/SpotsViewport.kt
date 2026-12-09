package dev.forgesworn.skative.ui.spots

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.ui.events.MapPoint
import dev.forgesworn.skative.ui.events.MapViewport
import kotlin.math.floor
import kotlin.math.min

/**
 * Which spots a map of the directory should be asked for (decisions-v0.2 §25n).
 *
 * §25n's one warning about making Spots a map: "a map of 2,638 seeded parks is
 * the first thing in the app that could feel slow on a Pixel 4a, so pins per
 * viewport is part of the work, not a refinement of it". This is that part,
 * and it is pure so it can be tested without a renderer.
 *
 * Two steps, deliberately separate:
 *
 * - [regions] turns the box the rider can see into a short list of geohash
 *   prefixes. That is the *query* -- the same shape §12 already uses to ask a
 *   relay for a region, and the same shape a `LIKE 'gcpu%'` would take if the
 *   directory ever outgrows being held in memory. The precision is chosen so
 *   the box is covered by a handful of cells rather than a grid of thousands:
 *   the whole country comes back as a few coarse prefixes, one town as a few
 *   fine ones;
 * - [visible] applies it, then throws away everything genuinely off screen and
 *   caps what is left. The cap is what makes the first open honest: opening on
 *   Great Britain matches every seeded park by prefix, and only [MAX_PINS] of
 *   them are ever handed to the style engine.
 */
object SpotsViewport {

    /**
     * How many prefixes a viewport is allowed to become.
     *
     * Small on purpose: this is a query, and a query of two hundred `#g`
     * filters is not one any relay should be sent (§12). Twenty-four covers a
     * wide screen comfortably at whichever precision fits.
     */
    const val MAX_REGIONS: Int = 24

    /**
     * How many pins ever reach the map at once.
     *
     * Clustering is the style engine's, but the GeoJSON is ours, and 2,638
     * features rebuilt on every camera idle is the Pixel 4a problem §25n
     * names. Two hundred and fifty is more than a screen can tell apart and
     * far less than the seed.
     */
    const val MAX_PINS: Int = 250

    /**
     * The finest prefix worth asking for: about 1.2 km across.
     *
     * Beyond this a prefix is narrower than the spots inside it are apart, so
     * it costs cells without excluding anything, and §12 tags a spot record at
     * precisions 4 and 6 -- going finer would be a query no relay can answer.
     */
    const val FINEST_PRECISION: Int = 6

    /**
     * The geohash prefixes covering what the rider can see.
     *
     * Longitude wraps, so the walk goes east from [MapViewport.west] by whole
     * cells until it has travelled the width of the box; latitude clamps at
     * the poles. Cells are sampled a whole cell apart, which is what makes the
     * cover complete: two samples that far apart are in the same cell or in
     * neighbouring ones, so nothing in between is skipped.
     *
     * Empty for a box with no height, which is a map that has not laid out yet.
     */
    fun regions(viewport: MapViewport, maxRegions: Int = MAX_REGIONS): List<String> {
        val south = viewport.south.coerceIn(-90.0, 90.0)
        val north = viewport.north.coerceIn(-90.0, 90.0)
        if (north < south) return emptyList()
        val west = MapViewport.normaliseLongitude(viewport.west)
        val east = MapViewport.normaliseLongitude(viewport.east)
        // A box that wraps the antimeridian has west > east; the modulus is
        // how wide it really is, rather than how wide subtracting says.
        val width = ((east - west) % FULL_TURN + FULL_TURN) % FULL_TURN
        val height = north - south

        for (precision in FINEST_PRECISION downTo 1) {
            val cells = (floor(height / latitudeStep(precision)) + 2) *
                (floor(width / longitudeStep(precision)) + 2)
            if (cells <= maxRegions) return walk(south, north, west, width, precision, maxRegions)
        }
        // A viewport big enough that even the coarsest cells overflow the cap
        // is the whole world, and the cap is the answer: the pin limit below
        // is what keeps that screen honest, not the query.
        return walk(south, north, west, width, 1, maxRegions)
    }

    /**
     * The spots to draw for this viewport: in the box, spread across it, and
     * never more than [limit].
     *
     * Prefix first and bounds second, rather than bounds alone, because the
     * prefix step is the one that survives the directory moving into SQL --
     * and because it is the step this can be tested on.
     *
     * **The cap thins by cell, not by distance** (review round 1). Taking the
     * [limit] nearest the middle of the screen is a disc, and at the opening
     * zoom the middle of the screen is the middle of Britain: two hundred and
     * fifty pins round Birmingham, and London, Cornwall and most of Scotland
     * with nothing on them at all -- which is a map that looks broken rather
     * than full. So the survivors are taken a cell at a time, in turn, from
     * the very [regions] the query was built out of: every cell with anything
     * in it keeps at least one pin, and the cells go on taking turns until
     * the budget runs out, so a dense city still gets most of it. Within a
     * cell the nearest its own middle go first, so a cell that is truncated
     * thins at its edges rather than piling into a corner.
     */
    fun visible(
        spots: List<Spot>,
        viewport: MapViewport,
        limit: Int = MAX_PINS,
        maxRegions: Int = MAX_REGIONS,
    ): List<Spot> {
        val prefixes = regions(viewport, maxRegions)
        if (prefixes.isEmpty() || limit <= 0) return emptyList()

        // Bucketed by the first prefix that covers each spot, so a spot is
        // counted once however many cells its hash could be read into.
        val buckets = LinkedHashMap<String, MutableList<Pair<Spot, MapPoint>>>()
        spots.forEach { spot ->
            val hash = spot.geohash?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return@forEach
            val prefix = prefixes.firstOrNull { covers(it, hash) } ?: return@forEach
            val cell = Geohash.decode(hash) ?: return@forEach
            val at = MapPoint(cell.latitude, cell.longitude)
            if (!viewport.contains(at)) return@forEach
            buckets.getOrPut(prefix) { mutableListOf() } += spot to at
        }
        if (buckets.isEmpty()) return emptyList()

        val centre = viewport.centre
        val queues = buckets.entries
            // The cells nearest the middle of the screen take their turn
            // first, so a round that runs out of budget part-way spends what
            // is left on what the rider is actually looking at.
            .sortedBy { (prefix, _) ->
                Geohash.decode(prefix)
                    ?.let { squaredDistance(centre, MapPoint(it.latitude, it.longitude)) }
                    ?: Double.MAX_VALUE
            }
            .map { (prefix, held) ->
                val middle = Geohash.decode(prefix)
                    ?.let { MapPoint(it.latitude, it.longitude) }
                    ?: centre
                held.sortedBy { squaredDistance(middle, it.second) }
            }

        val out = ArrayList<Spot>(minOf(limit, spots.size))
        var round = 0
        val deepest = queues.maxOf { it.size }
        while (round < deepest && out.size < limit) {
            for (queue in queues) {
                if (round >= queue.size) continue
                out += queue[round].first
                if (out.size >= limit) break
            }
            round++
        }
        return out
    }

    /**
     * Whether a prefix and a spot's geohash are the same place.
     *
     * Either way round: a seeded spot is precision 8 and a region prefix is
     * shorter, but a spot added by hand can carry a geohash shorter than the
     * prefix, and dropping it would be the rider's own spot missing from the
     * map of the town they added it in.
     */
    private fun covers(prefix: String, hash: String): Boolean =
        hash.startsWith(prefix) || prefix.startsWith(hash)

    private fun walk(
        south: Double,
        north: Double,
        west: Double,
        width: Double,
        precision: Int,
        cap: Int,
    ): List<String> {
        val latStep = latitudeStep(precision)
        val lonStep = longitudeStep(precision)
        val out = LinkedHashSet<String>()
        var latitude = south
        while (true) {
            var travelled = 0.0
            while (true) {
                val longitude = MapViewport.normaliseLongitude(west + travelled)
                out += Geohash.encode(latitude.coerceIn(-90.0, 90.0), longitude, precision)
                if (out.size >= cap) return out.toList()
                if (travelled >= width) break
                travelled = min(travelled + lonStep, width)
            }
            if (latitude >= north) break
            latitude = min(latitude + latStep, north)
        }
        return out.toList()
    }

    /**
     * How tall a cell is at [precision], in degrees.
     *
     * A geohash character is five bits, handed out longitude first and
     * alternating, so an odd-length hash has one more longitude bit than
     * latitude bits and its cells are twice as wide as they are tall.
     */
    internal fun latitudeStep(precision: Int): Double {
        val bits = (5 * precision) / 2
        return HALF_TURN / Math.pow(2.0, bits.toDouble())
    }

    /** How wide a cell is at [precision], in degrees. */
    internal fun longitudeStep(precision: Int): Double {
        val bits = (5 * precision + 1) / 2
        return FULL_TURN / Math.pow(2.0, bits.toDouble())
    }

    private fun squaredDistance(a: MapPoint, b: MapPoint): Double {
        val dLat = a.latitude - b.latitude
        val dLon = MapViewport.normaliseLongitude(a.longitude - b.longitude)
        return dLat * dLat + dLon * dLon
    }

    private const val FULL_TURN = 360.0
    private const val HALF_TURN = 180.0
}
