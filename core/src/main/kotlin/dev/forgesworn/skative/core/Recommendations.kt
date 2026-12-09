package dev.forgesworn.skative.core

/** The kinds of "what should I try next?" suggestion (spec §17, decisions §36a). */
enum class SuggestionKind {
    /** The same trick, on a context the rider hasn't tried it on yet. */
    NEW_CONTEXT,

    /** A new trick: nothing claimed on it yet, and everything it builds on is landed or in the bag (decisions §36a). */
    PROGRESSION,

    /** Something the rider marked "working on" and has not landed yet. */
    WORKING_ON,

    /** A variant in the bag, tried with one stance modifier (fakie, nollie, switch). */
    NEW_MODIFIER,

    /** A variant one landed clip short of being in the bag. */
    ALMOST_IN_BAG,

    /** A catalogue starter trick, for a rider with no claims yet. */
    STARTER,

    /**
     * A trick a friend suggested (§36b). Never produced by [Recommendations]:
     * the app builds these cards from its own store and lists them ahead of
     * [WORKING_ON]. It is here so a card can say what it is.
     */
    FRIEND_SUGGESTED,
}

/** One suggestion, with a human-readable reason (spec §17.2). */
data class Suggestion(
    val kind: SuggestionKind,
    val trickId: String,
    val trickName: String,
    val contextId: String,
    val contextName: String,
    val modifierIds: List<String> = emptyList(),
    val reason: String,
    /** The names of [modifierIds], in the same order, for a title like "Switch Kickflip". */
    val modifierNames: List<String> = emptyList(),
    /** The variant's [Difficulty], null when unknown. */
    val difficulty: Int? = null,
) {
    /**
     * What a lazy row keys this suggestion by.
     *
     * [ALMOST_IN_BAG][SuggestionKind.ALMOST_IN_BAG] is one suggestion per
     * *variant*, and a variant is trick, context **and** modifiers -- so a
     * rider who is one clip short on both the plain and the switch version of
     * the same trick on the same context has two suggestions that a key of
     * trick and context alone cannot tell apart, and Compose throws rather
     * than drawing the row. The modifiers are in the key, in the order the
     * variant holds them, and the fields are separated for
     * [SearchResult.rowKey]'s reason.
     */
    val rowKey: String
        get() = (listOf(kind.name, trickId, contextId) + modifierIds).joinToString(FIELD_SEPARATOR)

    private companion object {
        /** Not a character a catalogue id or an enum name can contain. */
        const val FIELD_SEPARATOR = "|"
    }
}

/** The two rows the home screen shows (spec §33): general suggestions, and near-misses. */
data class RecommendationSet(
    val suggestions: List<Suggestion>,
    val almostInBag: List<Suggestion>,
)

/** A "working on" goal, as [Recommendations] needs it (decisions §36a). */
data class GoalFact(val trickId: String, val contextId: String, val createdAt: Long)

/** What the rider said "not for me" to: these tricks and these contexts never come back as suggestions. */
data class HiddenSuggestions(
    val trickIds: Set<String> = emptySet(),
    val contextIds: Set<String> = emptySet(),
)

/**
 * The words that open a stance trick's name or id, in every sport ("Fakie
 * ollie", `switch-tailwhip`, `opposite-barspin`). BMX and scooter have
 * `switch-` tricks but no `switch` modifier, so the list is shared rather
 * than read from a sport's modifiers.
 */
val STANCE_WORDS: Set<String> = setOf("fakie", "nollie", "switch", "opposite")

/** A trick that is already a stance on another: its id starts with `<word>-` or its name with `<Word> `. */
fun Trick.isStanceTrick(): Boolean =
    STANCE_WORDS.any { id.startsWith("$it-") || name.startsWith("$it ", ignoreCase = true) }

/**
 * "What should I try next?" (spec §17, decisions §36a): reads the rider's
 * level from their bag, then suggests what they said they are working on,
 * variants in a stretch band just above that level (new tricks, the same
 * trick on the next obstacle, a stance on something already in the bag), and
 * variants one landed clip short of the bag. Beginners with no claims get
 * [starters] instead.
 */
object Recommendations {

    /** At most this many "same trick, next obstacle" suggestions in a row. */
    private const val NEW_CONTEXT_CAP = 2

    /** At most this many "same variant, new stance" suggestions in a row. */
    private const val NEW_MODIFIER_CAP = 2

    /** At most this many "working on" suggestions, oldest first. */
    private const val WORKING_ON_CAP = 3

    /** The stretch band is `level..level + BAND`; new tricks may widen it to `level + WIDEST_BAND`. */
    private const val BAND = 2
    private const val WIDEST_BAND = 4

    /** A next obstacle is at most this many steps above the hardest one the trick has been landed on. */
    private const val MAX_STEP_JUMP = 2

    fun forSport(
        catalogue: Catalogue,
        claimsBySport: List<ClaimFact>,
        settings: ProgressionSettings = ProgressionSettings(),
        limit: Int = 6,
        goals: List<GoalFact> = emptyList(),
        hidden: HiddenSuggestions = HiddenSuggestions(),
    ): RecommendationSet {
        if (claimsBySport.isEmpty()) return RecommendationSet(emptyList(), emptyList())

        // ClaimFact.VariantId does not normalise the order of its modifiers,
        // so a switch-indy and an indy-switch kickflip would be two variants.
        fun ClaimFact.key() = ClaimFact.VariantId(trickId, contextId, modifierIds.sorted())

        val byVariant: Map<ClaimFact.VariantId, List<ClaimFact>> = claimsBySport.groupBy { it.key() }
        val stateByVariant: Map<ClaimFact.VariantId, ProgressionState> = byVariant.mapValues { (_, facts) ->
            ProgressionRules.stateFor(facts.map { it.evidence }, settings)
        }
        val landedCountByVariant: Map<ClaimFact.VariantId, Int> = byVariant.mapValues { (_, facts) ->
            ProgressionRules.distinctLandedCount(facts.map { it.evidence }, settings)
        }

        val attemptedTricks: Set<String> = claimsBySport.map { it.trickId }.toSet()
        val landedVariants: List<ClaimFact.VariantId> = byVariant.keys
            .filter { stateByVariant.getValue(it) >= ProgressionState.LANDED }
        val landedOrBaggedTricks: Set<String> = landedVariants.map { it.trickId }.toSet()
        val landedContexts: Set<String> = landedVariants.map { it.contextId }.toSet()
        val baggedVariants: List<ClaimFact.VariantId> = byVariant.keys
            .filter { stateByVariant.getValue(it) == ProgressionState.IN_THE_BAG }

        fun stepOf(contextId: String): Int = catalogue.context(contextId)?.step ?: 0
        fun nameOfContext(contextId: String): String = catalogue.context(contextId)?.name ?: contextId

        // The rider's level (§36a): the median of their three hardest bagged
        // variants (landed ones if nothing is bagged yet); with two, the
        // lower; with one, that one. With nothing landed, one below the
        // catalogue's easiest trick.
        // Difficulties first, then the fallback: a bagged variant of a trick the
        // catalogue no longer has must not hide the landed ones that it does.
        fun difficulties(variants: List<ClaimFact.VariantId>) =
            variants.mapNotNull { Difficulty.of(catalogue, it.trickId, it.contextId, it.modifierIds) }
        val pool = difficulties(baggedVariants).ifEmpty { difficulties(landedVariants) }
            .sortedDescending()
            .take(3)
        val level: Int = if (pool.isEmpty()) {
            (catalogue.tricks.minOfOrNull { it.difficulty } ?: 1) - 1
        } else {
            pool[minOf(1, pool.size - 1)]
        }
        val target = level + 1

        fun suggestion(
            kind: SuggestionKind,
            trickId: String,
            contextId: String,
            modifierIds: List<String>,
            reason: String,
        ): Suggestion? {
            val trick = catalogue.trick(trickId) ?: return null
            return Suggestion(
                kind = kind,
                trickId = trickId,
                trickName = trick.name,
                contextId = contextId,
                contextName = nameOfContext(contextId),
                modifierIds = modifierIds,
                reason = reason,
                modifierNames = modifierIds.map { catalogue.modifier(it)?.name ?: it },
                difficulty = Difficulty.of(catalogue, trickId, contextId, modifierIds),
            )
        }

        /** Nearest to the middle of the band first, then easier, then by name, so the output is deterministic. */
        val order: Comparator<Suggestion> = compareBy<Suggestion>(
            { kotlin.math.abs((it.difficulty ?: target) - target) },
            { it.difficulty ?: Int.MAX_VALUE },
            { it.trickName },
            { it.contextName },
            { it.modifierIds.joinToString(",") },
        )

        // 1. What the rider said they are working on. The rider chose these,
        // so hiding a trick or context does not remove them.
        val workingOn = goals
            .sortedWith(compareBy({ it.createdAt }, { it.trickId }, { it.contextId }))
            .distinctBy { it.trickId to it.contextId }
            .filter { goal ->
                // Landed on this trick and context, with or without modifiers.
                landedVariants.none { it.trickId == goal.trickId && it.contextId == goal.contextId }
            }
            .mapNotNull { goal ->
                if (catalogue.context(goal.contextId) == null) return@mapNotNull null
                suggestion(SuggestionKind.WORKING_ON, goal.trickId, goal.contextId, emptyList(), "You said you're working on this.")
            }
            .take(WORKING_ON_CAP)
        val workingVariants = workingOn.map { it.trickId to it.contextId }.toSet()

        // 2. One clip from the bag: the existing row, unchanged.
        val almostInBag = byVariant.entries
            .filter { (variant, _) ->
                stateByVariant.getValue(variant) == ProgressionState.LANDED &&
                    landedCountByVariant.getValue(variant) == settings.inTheBagCount - 1
            }
            .mapNotNull { (variant, facts) ->
                val trick = catalogue.trick(variant.trickId) ?: return@mapNotNull null
                val context = catalogue.context(variant.contextId)
                facts.maxOf { it.performedAt } to suggestion(
                    SuggestionKind.ALMOST_IN_BAG,
                    variant.trickId,
                    variant.contextId,
                    variant.modifierIds,
                    "One more landed clip and ${trick.name} on ${context?.name ?: variant.contextId} is in the bag.",
                )!!
            }
            .sortedWith(
                compareByDescending<Pair<Long, Suggestion>> { it.first }
                    .thenBy { it.second.trickName }
                    .thenBy { it.second.contextName }
                    .thenBy { it.second.modifierIds.joinToString(",") },
            )
            .map { it.second }

        // 3. The stretch band. Hidden tricks and contexts, and any variant the
        // rider already has a claim on, are out.
        fun allowed(trickId: String, contextId: String) =
            trickId !in hidden.trickIds && contextId !in hidden.contextIds

        // The context the rider is most recently proficient at for a trick,
        // used to phrase "you've got this on X, try Y next". Keyed by trick
        // *and* context: pooling recency by context alone once told a rider
        // "You've got the kickflip on Flat ground" for a trick they had never
        // landed there.
        val latestByTrickAndContext: Map<Pair<String, String>, Long> = landedVariants
            .flatMap { variant -> byVariant.getValue(variant).map { (variant.trickId to variant.contextId) to it.performedAt } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, performedAt) -> performedAt.max() }

        val highestLandedStep: Int = landedVariants.maxOfOrNull { stepOf(it.contextId) } ?: 0

        // Same trick, next obstacle: one per landed trick, the best context in the band.
        val nextObstacle: List<Suggestion> = landedOrBaggedTricks.mapNotNull { trickId ->
            val trick = catalogue.trick(trickId) ?: return@mapNotNull null
            val ownedContexts = byVariant.keys.filter { it.trickId == trickId }.map { it.contextId }.toSet()
            val hardestStep = landedVariants.filter { it.trickId == trickId }.maxOf { stepOf(it.contextId) }
            val fromContext = landedVariants
                .filter { it.trickId == trickId }
                .sortedWith(
                    compareByDescending<ClaimFact.VariantId> { latestByTrickAndContext[trickId to it.contextId] ?: 0L }
                        .thenBy { it.contextId },
                )
                .first().contextId
            trick.contexts
                // Not the rider's own goal either: it is already in the row, and the trick's next best obstacle is offered instead.
                .filter { it !in ownedContexts && catalogue.context(it) != null && allowed(trickId, it) && (trickId to it) !in workingVariants }
                .filter { stepOf(it) <= hardestStep + MAX_STEP_JUMP }
                .mapNotNull { contextId ->
                    suggestion(
                        SuggestionKind.NEW_CONTEXT, trickId, contextId, emptyList(),
                        "You've got the ${trick.name} on ${nameOfContext(fromContext)}. Try it on ${nameOfContext(contextId)} next.",
                    )
                }
                .filter { (it.difficulty ?: Int.MIN_VALUE) in level..level + BAND }
                .minWithOrNull(order)
        }.sortedWith(order)

        // A stance on something already in the bag. Only stances: the
        // catalogue does not say which grabs or rotations go with which trick.
        val stances = catalogue.modifiers.filter { it.group == ModifierGroup.STANCE }
        val newStance: List<Suggestion> = baggedVariants
            .filter { variant -> variant.modifierIds.none { catalogue.modifier(it)?.group == ModifierGroup.STANCE } }
            .filter { allowed(it.trickId, it.contextId) }
            .mapNotNull { variant ->
                val bagTrick = catalogue.trick(variant.trickId) ?: return@mapNotNull null
                // A stance trick (a "Fakie ollie") does not take a second stance.
                if (bagTrick.isStanceTrick()) return@mapNotNull null
                val trickName = bagTrick.name
                stances
                    .map { (variant.modifierIds + it.id).sorted() to it }
                    .filter { (modifierIds, _) -> byVariant.keys.none { v -> v.trickId == variant.trickId && v.contextId == variant.contextId && v.modifierIds == modifierIds } }
                    // "Fakie ollie" is a trick of its own in the catalogue, by id (`nollie-ollie`, named
                    // "Nollie") or by name: no second card for it. It comes through as a new trick.
                    .filter { (_, stance) ->
                        catalogue.trick("${stance.id}-${variant.trickId}") == null &&
                            catalogue.tricks.none { it.name.equals("${stance.name} $trickName", ignoreCase = true) }
                    }
                    .mapNotNull { (modifierIds, stance) ->
                        suggestion(
                            SuggestionKind.NEW_MODIFIER, variant.trickId, variant.contextId, modifierIds,
                            "The $trickName on ${nameOfContext(variant.contextId)} is in your bag. Try it ${stance.name.lowercase()}.",
                        )
                    }
                    .filter { (it.difficulty ?: Int.MIN_VALUE) in level..level + BAND }
                    .minWithOrNull(order)
            }.sortedWith(order)

        // New tricks, with the band's top as a parameter so it can widen. Easier ones rank after those in the band.
        fun newTricks(hi: Int): List<Suggestion> = catalogue.tricks.mapNotNull { trick ->
            if (trick.id in attemptedTricks || trick.id in hidden.trickIds) return@mapNotNull null
            val edge = catalogue.progressions.firstOrNull { it.to == trick.id && it.from in landedOrBaggedTricks }
            if (edge == null && !trick.prerequisites.all { it in landedOrBaggedTricks }) return@mapNotNull null

            val contexts = trick.contexts.filter { catalogue.context(it) != null && it !in hidden.contextIds }
            fun difficultyOn(contextId: String) = Difficulty.of(catalogue, trick.id, contextId, emptyList())!!
            val lowestStep = compareBy<String>({ stepOf(it) }, { nameOfContext(it) }, { it })
            // The easiest obstacle the rider has landed anything on, never a harder
            // one to fit the band; failing that, the trick's easiest, if it is at
            // most one step above anything they have landed. A new trick has no
            // lower edge to the band: an easy one is still worth a look.
            val contextId = contexts
                .filter { it in landedContexts }
                .minWithOrNull(lowestStep)
                ?: contexts.minWithOrNull(lowestStep)?.takeIf { stepOf(it) <= highestLandedStep + 1 }
                ?: return@mapNotNull null
            if (difficultyOn(contextId) > hi) return@mapNotNull null

            val reason = when {
                edge != null -> edge.hint
                trick.prerequisites.isNotEmpty() -> "You've landed everything ${trick.name} needs. Time to try it."
                else -> "A step up from what's in your bag."
            }
            suggestion(SuggestionKind.PROGRESSION, trick.id, contextId, emptyList(), reason)
        }.sortedWith(compareBy<Suggestion> { if ((it.difficulty ?: level) < level) 1 else 0 }.then(order))

        // 4. The mix. Working on first; then at most two next obstacles and
        // two stances, and new tricks for the rest -- always leaving room for
        // at least one new trick when there is one. A band that has run dry
        // widens, for new tricks only, one step at a time. The caps are never
        // broken to fill the row.
        val slots = (limit - workingOn.size).coerceAtLeast(0)
        // The goal's own trick and context, plain, is already in the row.
        fun fresh(list: List<Suggestion>) =
            list.filter { it.modifierIds.isNotEmpty() || (it.trickId to it.contextId) !in workingVariants }

        fun widenedNewTricks(needed: Int): List<Suggestion> {
            var found = fresh(newTricks(level + BAND))
            var hi = level + BAND
            while (found.size < needed && hi < level + WIDEST_BAND) {
                hi++
                found = fresh(newTricks(hi))
            }
            return found
        }

        val sameTrickPool = fresh(nextObstacle).take(NEW_CONTEXT_CAP) to newStance.take(NEW_MODIFIER_CAP)
        val sameTrick = interleave(sameTrickPool.first, sameTrickPool.second)
        val anyNewTrick = widenedNewTricks(1).isNotEmpty()
        val sameBudget = if (anyNewTrick) (slots - 1).coerceAtLeast(0) else slots
        val sameChosen = sameTrick.take(sameBudget)
        val newChosen = widenedNewTricks(slots - sameChosen.size).take((slots - sameChosen.size).coerceAtLeast(0))

        // Alternate, starting with whichever kind has more to place, so two
        // "same trick" suggestions sit side by side only when no new trick is
        // left to go between them (S N S with one new trick and two sames).
        val mixed = buildList {
            val news = newChosen.toMutableList()
            val sames = sameChosen.toMutableList()
            var nextIsSame = sames.size > news.size
            while (news.isNotEmpty() || sames.isNotEmpty()) {
                val from = if ((nextIsSame && sames.isNotEmpty()) || news.isEmpty()) sames else news
                add(from.removeAt(0))
                nextIsSame = from !== sames
            }
        }

        val suggestions = (workingOn + mixed)
            .distinctBy { Triple(it.trickId, it.contextId, it.modifierIds) }
            .take(limit)

        return RecommendationSet(
            suggestions = suggestions,
            almostInBag = almostInBag.take(limit),
        )
    }

    /** a0, b0, a1, b1, ... then whatever is left of the longer list. */
    private fun <T> interleave(a: List<T>, b: List<T>): List<T> = buildList {
        for (i in 0 until maxOf(a.size, b.size)) {
            a.getOrNull(i)?.let(::add)
            b.getOrNull(i)?.let(::add)
        }
    }

    /** The catalogue's easiest tricks, for a rider with nothing claimed yet (spec §38.4). */
    fun starters(catalogue: Catalogue, limit: Int = 3): List<Suggestion> =
        catalogue.tricks
            .sortedWith(compareBy({ it.difficulty }, { it.name }))
            .take(limit)
            .mapNotNull { trick ->
                val contextId = trick.contexts.firstOrNull() ?: return@mapNotNull null
                Suggestion(
                    kind = SuggestionKind.STARTER,
                    trickId = trick.id,
                    trickName = trick.name,
                    contextId = contextId,
                    contextName = catalogue.context(contextId)?.name ?: contextId,
                    reason = "A good place to start.",
                )
            }
}
