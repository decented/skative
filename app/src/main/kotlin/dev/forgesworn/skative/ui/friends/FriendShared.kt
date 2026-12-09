package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.protocol.ClaimOutcome

/**
 * One claim of theirs as the friend page needs it: the variant and how it
 * went, nothing else. Read off the stored row rather than `RemoteClaim`, which
 * drops the context and the modifiers (§36b, Part A.2).
 */
data class SharedClaimFact(
    val sportId: String,
    val trickId: String,
    /** Null or blank for a claim with no context. */
    val contextId: String?,
    val modifierIds: List<String>,
    /** The wire's own word: `landed`, `bail`, `fail`, `sketchy`. */
    val outcome: String,
)

/** One of the rider's own claims, for "they've landed, you haven't". */
data class MyClaimFact(val key: TrickVariantKey, val outcome: Outcome)

/** A variant a friend has shared as landed, and how many times they shared it. */
data class SharedVariant(val key: TrickVariantKey, val times: Int)

/** What a friend has shared with the rider, and the part of it the rider has not landed. */
data class SharedWithYou(
    /** Every variant they shared as landed, newest first. */
    val shared: List<SharedVariant>,
    /** The subset the rider has no landed claim of. */
    val notYetYours: List<SharedVariant>,
)

object FriendShared {

    /**
     * The two lists on a friend's page, from [theirs] (newest first, as the
     * store returns them) and [mine].
     *
     * Only a landed claim counts on either side: a bail or a fail of theirs is
     * not "landed", and a bail of the rider's is not a landed claim they could
     * point to. A variant is its sport, trick, context and modifier set, the
     * set unordered; a claim shared twice is one row, counted. A claim with an
     * unknown sport is skipped, and an outcome this build does not know reads
     * as landed, the way the stored row documents it.
     */
    fun of(theirs: List<SharedClaimFact>, mine: List<MyClaimFact>): SharedWithYou {
        val counts = LinkedHashMap<TrickVariantKey, Int>()
        for (claim in theirs) {
            if ((ClaimOutcome.fromTag(claim.outcome) ?: ClaimOutcome.LANDED) != ClaimOutcome.LANDED) continue
            val sport = Sport.fromIdOrNull(claim.sportId) ?: continue
            if (claim.trickId.isBlank()) continue
            val key = TrickVariantKey.of(sport, claim.trickId, claim.contextId.orEmpty(), claim.modifierIds)
            counts[key] = (counts[key] ?: 0) + 1
        }
        val shared = counts.map { (key, times) -> SharedVariant(key, times) }
        val landed = mine.filter { it.outcome == Outcome.LANDED }.map { it.key }.toSet()
        return SharedWithYou(shared, shared.filter { it.key !in landed })
    }

    /** "×3" for a variant shared more than once; blank for once. */
    fun timesMark(times: Int): String = if (times > 1) "×$times" else ""

    /** Their rows grouped by sport, in the order sports are listed; a sport with no rows has no group. */
    fun <T> bySport(variants: List<T>, sportOf: (T) -> Sport): List<Pair<Sport, List<T>>> =
        Sport.entries.mapNotNull { sport ->
            variants.filter { sportOf(it) == sport }.takeIf { it.isNotEmpty() }?.let { sport to it }
        }
}

/** The stored row as a [SharedClaimFact]. */
fun RemoteClaimEntity.toSharedFact() = SharedClaimFact(
    sportId = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds.split(',').filter { it.isNotBlank() },
    outcome = outcome,
)
