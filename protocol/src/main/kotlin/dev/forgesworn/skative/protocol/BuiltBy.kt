package dev.forgesworn.skative.protocol

/**
 * Who built a park, and when: the repeatable `built_by` tag and `built_year`
 * of decisions v0.2 §13.
 *
 * These belong on a kind 30581 spot record, but they are written here as pure
 * functions over a tag list rather than as fields on [SkativeSpot] so that a
 * park record and a builder's own listing can be read and written by the same
 * code, and so that a caller holding only the tags of an event off a relay --
 * a search result, a cached row -- can ask the question without rebuilding the
 * whole spot.
 *
 * A `built_by` value is a spot id (`osm:way:123456`, a UUID, or whatever the
 * builder's own listing is keyed by), because in this model a builder *is* a
 * spot: decisions v0.2 §13 gives builders and suppliers the same 30581 record
 * as shops, with `onlineOnly` standing in for a location. So a park points at
 * its builder with the same kind of id it would use to point at a shop, and
 * the builder's detail screen is a query for every park carrying its id.
 */
object BuiltBy {

    /** The repeatable tag naming a business that designed or built the park. */
    const val BUILT_BY: String = "built_by"

    /** The year the park opened, single-valued. */
    const val BUILT_YEAR: String = "built_year"

    /**
     * The range a `built_year` is allowed to fall in.
     *
     * Skateparks postdate 1900 by some margin, and the upper bound leaves room
     * for a park that is announced before it opens. Anything outside it is a
     * typo or a timestamp, and publishing it would put a park in the Bronze Age
     * on somebody's screen.
     */
    val PLAUSIBLE_YEARS: IntRange = 1900..2100

    /** What [parse] found: the builders in published order, and the year. */
    data class Built(val builders: List<String> = emptyList(), val year: Int? = null)

    /**
     * The tags for a park built by [builtBy] in [builtYear].
     *
     * Blank ids are dropped and repeats collapsed, so the caller can hand over
     * whatever a form produced; an implausible year is dropped rather than
     * published, on the same principle as [SkativeSpot]'s parser -- a field
     * that cannot be true is worse than an absent one.
     */
    fun tagsFor(builtBy: List<String>, builtYear: Int? = null): List<List<String>> = buildList {
        builtBy.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .forEach { add(listOf(BUILT_BY, it)) }
        builtYear?.takeIf { it in PLAUSIBLE_YEARS }?.let { add(listOf(BUILT_YEAR, it.toString())) }
    }

    /** Reads both tags out of a spot's tag list. Never throws. */
    fun parse(tags: List<List<String>>): Built = Built(
        builders = tags.filter { it.size >= 2 && it[0] == BUILT_BY }
            .map { it[1].trim() }
            .filter { it.isNotEmpty() }
            .distinct(),
        year = tags.firstOrNull { it.size >= 2 && it[0] == BUILT_YEAR }
            ?.get(1)?.trim()?.toIntOrNull()?.takeIf { it in PLAUSIBLE_YEARS },
    )
}
