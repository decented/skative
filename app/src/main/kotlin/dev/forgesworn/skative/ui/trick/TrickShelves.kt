package dev.forgesworn.skative.ui.trick

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.ui.player.Shelf

/**
 * The trick page's rows of clips, in screen order (navigation overhaul §2, §3).
 *
 * One row per variant, in "Your variants" order -- the furthest along first --
 * each holding that variant's clips newest first; then "Clip history", every
 * clip of the trick as it reads there, oldest first. The one function both the
 * trick page and the player build their rows with.
 *
 * The orders are total, because the page reads one sport's claims and the
 * player reads every claim: ties are broken by the clip, never by which
 * database query happened to return them first.
 */
object TrickShelves {

    const val HISTORY = "history"

    /** The route's deck key for one trick: `skate:kickflip`. A trick id is only unique inside its sport. */
    fun key(sport: Sport, trickId: String): String = "${sport.id}:$trickId"

    /** Reads [key] back, or null when the sport is not one this build knows. */
    fun parseKey(key: String): Pair<Sport, String>? {
        val sport = Sport.fromIdOrNull(key.substringBefore(':')) ?: return null
        return sport to key.substringAfter(':', "")
    }

    /** The row id of one variant, by its storage key. */
    fun variantRowId(variantKey: String): String = "variant:$variantKey"

    /** One variant of the trick as the page lists it: its state and its clips, newest first. */
    data class Variant(
        val key: String,
        val contextId: String,
        val modifierIds: List<String>,
        val state: ProgressionState,
        val details: List<ClaimDetail>,
    ) {
        val rowId: String get() = variantRowId(key)
        val newest: ClaimDetail get() = details.first()
    }

    /** What the trick page and the player say a variant is called: "Switch · Ledge". */
    fun interface Labels {
        fun variant(contextId: String, modifierIds: List<String>): String
    }

    /** [Labels] from a catalogue: modifier names, then the context's, joined by a dot. */
    fun labels(catalogue: Catalogue): Labels = Labels { contextId, modifierIds ->
        (modifierIds.mapNotNull { catalogue.modifier(it)?.name } + (catalogue.context(contextId)?.name ?: contextId))
            .joinToString(" · ")
    }

    /** Newest clip first, with the id as a tie-break. */
    private val NEWEST_FIRST: Comparator<ClaimDetail> =
        compareByDescending<ClaimDetail> { it.claim.performedAt }.thenBy { it.claim.id }

    /** Oldest clip first, with the id as a tie-break: how the Clip history row reads. */
    private val OLDEST_FIRST: Comparator<ClaimDetail> =
        compareBy<ClaimDetail> { it.claim.performedAt }.thenBy { it.claim.id }

    /** The trick's own claims (one sport, one trick) out of any list of claims. */
    fun claimsOf(claims: List<ClaimDetail>, sport: Sport, trickId: String): List<ClaimDetail> =
        claims.filter { it.claim.sport == sport && it.claim.trickId == trickId }

    /**
     * The variants of the trick, furthest along first, then the one filmed
     * most recently, then by key.
     */
    fun variants(trickClaims: List<ClaimDetail>, settings: ProgressionSettings): List<Variant> =
        trickClaims.groupBy { it.claim.variantKey.storageKey() }
            .map { (key, group) ->
                val details = group.sortedWith(NEWEST_FIRST)
                val variantKey = details.first().claim.variantKey
                Variant(
                    key = key,
                    contextId = variantKey.contextId,
                    modifierIds = variantKey.modifierIds,
                    state = ProgressionRules.stateFor(details.map { it.evidence() }, settings),
                    details = details,
                )
            }
            .sortedWith(
                compareByDescending<Variant> { it.state.ordinal }
                    .thenComparing { a, b -> NEWEST_FIRST.compare(a.newest, b.newest) }
                    .thenBy { it.key },
            )

    /** Every clip of the trick, oldest first. */
    fun history(trickClaims: List<ClaimDetail>): List<ClaimDetail> = trickClaims.sortedWith(OLDEST_FIRST)

    /** The page's rows, non-empty only, in screen order: each variant, then the history. */
    fun shelves(
        trickClaims: List<ClaimDetail>,
        settings: ProgressionSettings,
        labels: Labels,
        historyTitle: String,
    ): List<Shelf> {
        val variantRows = variants(trickClaims, settings).map { variant ->
            Shelf(variant.rowId, labels.variant(variant.contextId, variant.modifierIds), variant.details.map { it.claim.id })
        }
        val historyRow = Shelf(HISTORY, historyTitle, history(trickClaims).map { it.claim.id })
        return (variantRows + historyRow).filter { it.items.isNotEmpty() }
    }
}
