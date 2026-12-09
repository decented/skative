package dev.forgesworn.skative.core

/**
 * Renders a claim as the human-readable label published alongside the ids
 * (decisions-v0.2 §3, §6) so a client without the catalogue can still show it.
 *
 * Reads as `Switch Backside Kickflip to fakie on Ledge`: stance, rotation,
 * count, grab and hand modifiers lead; landing modifiers follow the trick.
 */
object ClaimLabel {

    private val LEADING_GROUPS = listOf(
        ModifierGroup.STANCE,
        ModifierGroup.ROTATION,
        ModifierGroup.COUNT,
        ModifierGroup.GRAB,
        ModifierGroup.HAND,
    )

    fun build(
        catalogue: Catalogue,
        trickId: String,
        contextId: String,
        modifierIds: List<String>,
    ): String {
        val resolved = modifierIds.map { id -> id to catalogue.modifier(id) }
        val leading = LEADING_GROUPS.flatMap { group ->
            resolved.filter { (_, modifier) -> modifier?.group == group }.map { (_, modifier) -> modifier!!.name }
        }
        val trailing = resolved
            .filter { (_, modifier) -> modifier?.group == ModifierGroup.LANDING }
            .map { (_, modifier) -> modifier!!.name.replaceFirstChar { it.lowercase() } }
        val unknown = resolved.filter { (_, modifier) -> modifier == null }.map { (id, _) -> id }

        val trickName = catalogue.trick(trickId)?.name ?: trickId
        val contextName = catalogue.context(contextId)?.name ?: contextId

        val words = unknown + leading + listOf(trickName) + trailing
        return "${words.joinToString(" ")} on $contextName"
    }
}
