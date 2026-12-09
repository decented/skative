package dev.forgesworn.skative.core

/** What kind of thing a [SearchResult] points at (spec §34). */
enum class SearchResultKind { TRICK, CONTEXT, SPOT, CLAIM }

/** One match, with enough to render a row and navigate on tap. */
data class SearchResult(
    val kind: SearchResultKind,
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val sport: Sport? = null,
) {
    /**
     * What a lazy list keys this row by, and the reason it is written here
     * rather than in the composable.
     *
     * A trick id is only unique inside its own sport's catalogue -- 69 ids,
     * "one-hander" among them, are in both scooter's and BMX's -- and search
     * lists every sport at once, so a key of kind and id alone put two rows on
     * the same key and Compose threw `Key "TRICKone-hander" was already used`
     * rather than drawing the results. The sport is in the key, and so is a
     * separator: gluing the fields together end to end makes
     * (sport `bmx`, id `one-hander`) and (no sport, id `bmxone-hander`) the
     * same string, which is the same bug one field further along.
     */
    val rowKey: String get() = listOf(kind.name, sport?.id.orEmpty(), id).joinToString(FIELD_SEPARATOR)

    private companion object {
        /** Not a character an id, a sport id or an enum name can contain. */
        const val FIELD_SEPARATOR = "|"
    }
}

/** Search results grouped the way the search screen shows them (spec §34). */
data class SearchResults(
    val tricks: List<SearchResult>,
    val contexts: List<SearchResult>,
    val spots: List<SearchResult>,
    val claims: List<SearchResult>,
) {
    val isEmpty: Boolean get() = tricks.isEmpty() && contexts.isEmpty() && spots.isEmpty() && claims.isEmpty()

    companion object {
        val EMPTY = SearchResults(emptyList(), emptyList(), emptyList(), emptyList())
    }
}

/** A named place, independent of any one sport. */
data class SearchableSpot(val id: String, val name: String)

/** The rider's own claim, reduced to what search matches against. */
data class SearchableClaim(val claimId: String, val sport: Sport, val label: String)

/**
 * Finds tricks, contexts, spots and the rider's own claims by name (spec
 * §34). Searching a trick family name (e.g. "tailwhip") surfaces every trick
 * and claim that mentions it, not one database row.
 */
object SearchIndex {

    fun search(
        catalogues: Map<Sport, Catalogue>,
        spots: List<SearchableSpot>,
        claims: List<SearchableClaim>,
        query: String,
        limit: Int = 20,
    ): SearchResults {
        val needle = normalise(query)
        if (needle.isEmpty()) return SearchResults.EMPTY

        val tricks = catalogues.entries
            .flatMap { (sport, catalogue) -> catalogue.tricks.map { sport to it } }
            .mapNotNull { (sport, trick) ->
                val score = matchScore(trick.name, trick.aliases, needle) ?: return@mapNotNull null
                score to SearchResult(
                    kind = SearchResultKind.TRICK,
                    id = trick.id,
                    title = trick.name,
                    subtitle = catalogues.getValue(sport).sport.name,
                    sport = sport,
                )
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(limit)

        val contexts = catalogues.entries
            .flatMap { (sport, catalogue) -> catalogue.contexts.map { sport to it } }
            .mapNotNull { (sport, context) ->
                val score = matchScore(context.name, context.aliases, needle) ?: return@mapNotNull null
                score to SearchResult(
                    kind = SearchResultKind.CONTEXT,
                    id = context.id,
                    title = context.name,
                    subtitle = catalogues.getValue(sport).sport.name,
                    sport = sport,
                )
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(limit)

        val spotResults = spots
            .mapNotNull { spot ->
                val score = matchScore(spot.name, emptyList(), needle) ?: return@mapNotNull null
                score to SearchResult(kind = SearchResultKind.SPOT, id = spot.id, title = spot.name)
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(limit)

        val claimResults = claims
            .mapNotNull { claim ->
                val score = matchScore(claim.label, emptyList(), needle) ?: return@mapNotNull null
                score to SearchResult(
                    kind = SearchResultKind.CLAIM,
                    id = claim.claimId,
                    title = claim.label,
                    subtitle = claim.sport.displayName,
                    sport = claim.sport,
                )
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(limit)

        return SearchResults(tricks = tricks, contexts = contexts, spots = spotResults, claims = claimResults)
    }

    /** Lower is more relevant; null means no match. Substring anywhere still matches (§34: find the family). */
    private fun matchScore(name: String, aliases: List<String>, needle: String): Int? {
        val normalisedName = normalise(name)
        val normalisedAliases = aliases.map { normalise(it) }
        return when {
            normalisedName == needle -> 0
            normalisedAliases.any { it == needle } -> 1
            normalisedName.startsWith(needle) -> 2
            normalisedAliases.any { it.startsWith(needle) } -> 3
            normalisedName.contains(needle) -> 4
            normalisedAliases.any { it.contains(needle) } -> 5
            else -> null
        }
    }

    private fun normalise(value: String): String = value.lowercase().filter { it.isLetterOrDigit() }
}
