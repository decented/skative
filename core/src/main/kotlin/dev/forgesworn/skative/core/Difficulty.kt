package dev.forgesworn.skative.core

/**
 * The difficulty matrix (decisions §36a): one number for a variant, so the
 * suggestions can rank "an ollie on a kerb" against "a kickflip on flat".
 */
object Difficulty {

    /**
     * The trick's difficulty, plus the context's step, plus every modifier's
     * [Modifier.difficultyDelta]. Null when the trick or the context is not in
     * the catalogue; a context without a step counts 0 and an unknown modifier
     * counts 0.
     */
    fun of(catalogue: Catalogue, trickId: String, contextId: String, modifierIds: List<String>): Int? {
        val trick = catalogue.trick(trickId) ?: return null
        val context = catalogue.context(contextId) ?: return null
        return trick.difficulty + (context.step ?: 0) +
            modifierIds.sumOf { catalogue.modifier(it)?.difficultyDelta ?: 0 }
    }

    /**
     * A trick's 1-10 rating as five marks, each worth two points (1-2 is one
     * filled, 9-10 is five). It used to be `repeat(difficulty)` against five
     * stars, which drew every rating from 5 up as the same five stars. One
     * function for the trick page, the Tricks list and the tag step.
     */
    fun marks(difficulty: Int): String {
        val filled = ((difficulty + 1) / 2).coerceIn(1, 5)
        return "\u2605".repeat(filled) + "\u2606".repeat(5 - filled)
    }
}
