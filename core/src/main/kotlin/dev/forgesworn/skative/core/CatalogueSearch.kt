package dev.forgesworn.skative.core

/**
 * Relevance-sorted lookups over one sport's catalogue. Pure functions so the
 * tagging step of the add-clip flow holds no logic of its own.
 */
object CatalogueSearch {

    /** Groups in the order the tagging step shows them. */
    private val GROUP_ORDER = listOf(
        ModifierGroup.STANCE,
        ModifierGroup.ROTATION,
        ModifierGroup.COUNT,
        ModifierGroup.GRAB,
        ModifierGroup.HAND,
        ModifierGroup.LANDING,
    )

    /**
     * Tricks matching [query] against name and aliases, most relevant first.
     * An empty query lists everything, easiest first, which is what the rider
     * sees before they start typing.
     */
    fun tricks(catalogue: Catalogue, query: String, limit: Int = 20): List<Trick> {
        val needle = normalise(query)
        val ranked = if (needle.isEmpty()) {
            catalogue.tricks.map { it to Int.MAX_VALUE }
        } else {
            catalogue.tricks.mapNotNull { trick -> score(trick, needle)?.let { trick to it } }
        }
        return ranked
            .sortedWith(compareBy({ it.second }, { it.first.difficulty }, { it.first.name }))
            .take(limit)
            .map { it.first }
    }

    /** The trick's own contexts first, then everything else the sport offers. */
    fun contextsFor(catalogue: Catalogue, trickId: String): List<Context> {
        val preferred = catalogue.trick(trickId)?.contexts.orEmpty().toSet()
        return catalogue.contexts.sortedBy { if (it.id in preferred) 0 else 1 }
    }

    /** Non-empty modifier groups in display order, with their modifiers. */
    fun modifiersByGroup(catalogue: Catalogue): List<Pair<ModifierGroup, List<Modifier>>> =
        GROUP_ORDER.mapNotNull { group ->
            val inGroup = catalogue.modifiers.filter { it.group == group }
            if (inGroup.isEmpty()) null else group to inGroup
        }

    /** Sibling tricks the catalogue links to, resolved and de-selfed. */
    fun relatedTo(catalogue: Catalogue, trickId: String): List<Trick> =
        catalogue.trick(trickId)?.related.orEmpty()
            .filter { it != trickId }
            .mapNotNull { catalogue.trick(it) }

    /** Where this trick leads next, with the catalogue's hint. */
    fun nextAfter(catalogue: Catalogue, trickId: String): List<Pair<Trick, String>> =
        catalogue.progressions
            .filter { it.from == trickId && it.to != trickId }
            .mapNotNull { progression -> catalogue.trick(progression.to)?.let { it to progression.hint } }

    /** What leads to this trick, with the catalogue's hint. */
    fun prerequisitesOf(catalogue: Catalogue, trickId: String): List<Trick> =
        catalogue.trick(trickId)?.prerequisites.orEmpty().mapNotNull { catalogue.trick(it) }

    private fun score(trick: Trick, needle: String): Int? {
        val name = normalise(trick.name)
        val aliases = trick.aliases.map { normalise(it) }
        return when {
            name == needle -> 0
            aliases.any { it == needle } -> 1
            name.startsWith(needle) -> 2
            aliases.any { it.startsWith(needle) } -> 3
            name.contains(needle) -> 4
            aliases.any { it.contains(needle) } -> 5
            else -> null
        }
    }

    private fun normalise(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }
}
