package dev.forgesworn.skative.core

import java.security.MessageDigest

/**
 * One variant in a rider's bag snapshot, and whether it is in the bag or only
 * landed (decisions-v0.2 §19a).
 *
 * The tier is the **sender's** reading under the sender's own in-the-bag
 * count: the receiving phone never recomputes it, because the two riders may
 * run different settings and the pool has to come out the same on both
 * phones.
 */
data class BagEntry(
    val variant: TrickVariantKey,
    val inTheBag: Boolean,
)

/**
 * What one rider shared for one game: every variant they have landed, at the
 * moment they shared it (§19a: "a snapshot for that game rather than a
 * subscription").
 */
data class BagSnapshot(
    /** Whose bag this is, lower-cased. A snapshot that is not one of the two riders' is ignored. */
    val ownerPubkey: String,
    val entries: List<BagEntry>,
    /**
     * Whether the snapshot counts as having arrived before its owner's first
     * move. Only the opponent's snapshot uses it: the challenger's rides on
     * the challenge itself, which precedes everything. The app decides it from
     * rumor times both phones hold, never from arrival order; see
     * [GameState.derive].
     */
    val beforeFirstMove: Boolean = true,
)

/**
 * A random trick from what you both have (decisions-v0.2 §19a, §35 session 10
 * part 3).
 *
 * Pure, so both phones reach the same trick from the same inputs with nobody
 * choosing: the pool is the intersection of the two snapshots, sorted by a key
 * both phones build the same way, and the draw is a hash of a seed neither
 * rider could know in advance -- the game id for the first set, and the clip
 * hash of the move before it for every set after.
 */
object BothBags {

    /** Which fallback the pool came from (§19a, plan item 4). */
    enum class Tier {
        /** Variants both riders have in the bag. */
        BAG,

        /** None in both bags: variants both have landed at least once (bagged counts as landed). */
        LANDED,

        /** Nothing landed in common. The mode cannot be played. */
        NONE,
    }

    data class Pool(val tier: Tier, val variants: List<TrickVariantKey>) {
        val isEmpty: Boolean get() = variants.isEmpty()
    }

    /** How many variants a snapshot carries at most (§19a plan: "at most 400"). */
    const val MAX_ENTRIES: Int = 400

    /**
     * The variant's sort key: `sport|trick|context|sorted,mods`, the very
     * string the app stores a variant under (`storageKey()` in :app, pinned
     * equal by a test there), so the pool's order is one both phones already
     * agree on.
     */
    fun key(variant: TrickVariantKey): String =
        listOf(variant.sport.id, variant.trickId, variant.contextId, variant.modifierIds.joinToString(","))
            .joinToString("|")

    /**
     * The pool for two snapshots: both bags, else both landed, else nothing.
     *
     * Symmetric in its arguments -- which phone is asking must not matter.
     */
    fun pool(a: BagSnapshot, b: BagSnapshot): Pool {
        val bagA = a.entries.filter { it.inTheBag }.map { it.variant }.toSet()
        val bagB = b.entries.filter { it.inTheBag }.map { it.variant }.toSet()
        val bothBagged = bagA intersect bagB
        if (bothBagged.isNotEmpty()) return Pool(Tier.BAG, sorted(bothBagged))
        val landedA = a.entries.map { it.variant }.toSet()
        val landedB = b.entries.map { it.variant }.toSet()
        val bothLanded = landedA intersect landedB
        if (bothLanded.isNotEmpty()) return Pool(Tier.LANDED, sorted(bothLanded))
        return Pool(Tier.NONE, emptyList())
    }

    private fun sorted(variants: Set<TrickVariantKey>): List<TrickVariantKey> = variants.sortedBy(::key)

    /**
     * `pool[ u64(sha256(seed ‖ ":" ‖ moveIndex)[0..8]) mod pool.size ]`.
     *
     * Null for an empty pool. The seed is UTF-8; the first eight bytes of the
     * digest are read big-endian as an unsigned 64-bit number.
     */
    fun pick(pool: Pool, seed: String, moveIndex: Int): TrickVariantKey? {
        if (pool.isEmpty) return null
        return pool.variants[draw(seed, moveIndex, pool.variants.size)]
    }

    /** The index [pick] takes, for a pool of [size]. */
    fun draw(seed: String, moveIndex: Int, size: Int): Int {
        require(size > 0) { "nothing to draw from" }
        val digest = MessageDigest.getInstance("SHA-256").digest("$seed:$moveIndex".toByteArray(Charsets.UTF_8))
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (digest[i].toLong() and 0xff)
        return java.lang.Long.remainderUnsigned(value, size.toLong()).toInt()
    }

    /**
     * A rider's snapshot from their own claims in one sport: every variant
     * they have landed, bagged first, then the most recently landed, at most
     * [limit] of them. Ties go to the sort key so the order is total.
     */
    fun snapshotOf(
        sport: Sport,
        facts: List<ClaimFact>,
        settings: ProgressionSettings = ProgressionSettings(),
        limit: Int = MAX_ENTRIES,
    ): List<BagEntry> {
        data class Row(val entry: BagEntry, val lastLanded: Long)
        return facts
            .groupBy { ClaimFact.VariantId(it.trickId, it.contextId, it.modifierIds.distinct().sorted()) }
            .mapNotNull { (id, group) ->
                val state = ProgressionRules.stateFor(group.map { it.evidence }, settings)
                if (state < ProgressionState.LANDED) return@mapNotNull null
                val variant = TrickVariantKey.of(sport, id.trickId, id.contextId, id.modifierIds)
                Row(
                    entry = BagEntry(variant, inTheBag = state == ProgressionState.IN_THE_BAG),
                    lastLanded = group.filter { it.outcome == Outcome.LANDED }.maxOf { it.performedAt },
                )
            }
            .sortedWith(
                compareByDescending<Row> { it.entry.inTheBag }
                    .thenByDescending { it.lastLanded }
                    .thenBy { key(it.entry.variant) },
            )
            .take(limit)
            .map { it.entry }
    }
}
