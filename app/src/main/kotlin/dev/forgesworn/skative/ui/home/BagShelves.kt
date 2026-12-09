package dev.forgesworn.skative.ui.home

import android.content.res.Resources
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.ui.player.Shelf

/**
 * The Bag's rows of clips, in screen order (navigation overhaul §2, §3).
 *
 * The one function both the Bag and the player build their rows with: the
 * screen turns each shelf's ids into cards ([BagCards.rows]), the player turns
 * them into pages. "What you see is what you swipe" is this function being the
 * only place the rows are decided.
 *
 * - **Your latest clips:** the newest [RECENT_COUNT], one per clip. The screen
 *   ends the row with "See all", which opens the Timeline.
 * - **In the bag / Landed / Working on:** one item per variant, its face
 *   ([BagSections.face]), newest face first. Swiping along the row is the next
 *   trick; the "N more of this trick" chip is the way into a variant.
 * - **Fails & Bails / Sketchy:** one item per clip, newest first (§14, §30).
 *
 * In the sparse case -- the latest clips are exactly the whole progression
 * collection ([BagSections.repeatsWholeCollection]) -- Latest goes last rather
 * than repeating the rows under it at the top.
 */
object BagShelves {

    const val LATEST = "latest"
    const val IN_THE_BAG = "in-the-bag"
    const val LANDED = "landed"
    const val WORKING = "working"
    const val BAILS = "bails"
    const val SKETCHY = "sketchy"

    /** How many clips the Latest row holds; the rest are a "See all" away. */
    const val RECENT_COUNT = 12

    /** The row titles: the same strings on the Bag and over the player. */
    data class Titles(
        val latest: String,
        val inTheBag: String,
        val landed: String,
        val working: String,
        val bails: String,
        val sketchy: String,
    ) {
        companion object {
            fun from(resources: Resources) = Titles(
                latest = resources.getString(R.string.ux_latest_clips),
                inTheBag = resources.getString(R.string.section_in_the_bag),
                landed = resources.getString(R.string.section_landed),
                working = resources.getString(R.string.section_working),
                bails = resources.getString(R.string.section_bails),
                sketchy = resources.getString(R.string.outcome_sketchy),
            )
        }
    }

    /** One variant as the progression rows see it: its clips, its state, and its face. */
    data class Variant(val details: List<ClaimDetail>, val state: ProgressionState, val face: ClaimDetail)

    /**
     * Every variant of [claims] with its state. Every claim counts, bails
     * included: a bail is evidence of attempting ([BagSections.progressionInput]).
     */
    fun variants(claims: List<ClaimDetail>, settings: ProgressionSettings): List<Variant> =
        BagSections.progressionInput(claims)
            .groupBy { it.claim.variantKey }
            .mapNotNull { (_, details) ->
                val face = BagSections.face(details) ?: return@mapNotNull null
                Variant(details, ProgressionRules.stateFor(details.map { it.evidence() }, settings), face)
            }

    /** One sport's rows, non-empty only, in screen order. */
    fun shelves(claims: List<ClaimDetail>, settings: ProgressionSettings, titles: Titles): List<Shelf> {
        val variants = variants(claims, settings)
        fun faces(state: ProgressionState) = variants
            .filter { it.state == state }
            .map { it.face }
            .sortedWith(NEWEST_FIRST)
            .map { it.claim.id }

        val latest = Shelf(LATEST, titles.latest, claims.sortedWith(NEWEST_FIRST).take(RECENT_COUNT).map { it.claim.id })
        val inTheBag = Shelf(IN_THE_BAG, titles.inTheBag, faces(ProgressionState.IN_THE_BAG))
        val landed = Shelf(LANDED, titles.landed, faces(ProgressionState.LANDED))
        val working = Shelf(WORKING, titles.working, faces(ProgressionState.ATTEMPTING))
        val bails = Shelf(BAILS, titles.bails, BagSections.bails(claims).sortedWith(NEWEST_FIRST).map { it.claim.id })
        val sketchy = Shelf(SKETCHY, titles.sketchy, BagSections.sketchy(claims).sortedWith(NEWEST_FIRST).map { it.claim.id })

        val sparse = BagSections.repeatsWholeCollection(
            latest.items,
            inTheBag.items + landed.items + working.items,
        )
        val ordered = if (sparse) {
            listOf(inTheBag, landed, working, bails, sketchy, latest)
        } else {
            listOf(latest, inTheBag, landed, working, bails, sketchy)
        }
        return ordered.filter { it.items.isNotEmpty() }
    }

    /** Whether rows with these ids, in this order, came out in the sparse order: Latest last. */
    fun isSparse(rowIds: List<String>): Boolean = rowIds.size > 1 && rowIds.last() == LATEST

    /** The rows that stand for variants: the progression collection. */
    val PROGRESSION: Set<String> = setOf(IN_THE_BAG, LANDED, WORKING)

    /**
     * Newest first, with the id as a tie-break, so the Bag (which reads one
     * sport) and the player (which reads every sport and filters) cannot put
     * two clips filmed in the same millisecond in different orders.
     */
    val NEWEST_FIRST: Comparator<ClaimDetail> =
        compareByDescending<ClaimDetail> { it.claim.performedAt }.thenBy { it.claim.id }
}

/** One row of the Bag on screen: a shelf, with a card for each of its items. */
data class BagRow(val id: String, val title: String, val cards: List<StickerCardUi>)

/**
 * The Bag's cards for its shelves: what each item of each row looks like.
 *
 * Pure, over the catalogue and a sticker path, so the test that holds the
 * screen to the player can build the very rows the screen draws.
 */
object BagCards {

    fun rows(
        shelves: List<Shelf>,
        claims: List<ClaimDetail>,
        settings: ProgressionSettings,
        catalogue: Catalogue,
        stickerPath: (clipId: String) -> String,
    ): List<BagRow> {
        val byId = claims.associateBy { it.claim.id }
        val variants = BagShelves.variants(claims, settings)
        val variantOf = variants.flatMap { variant -> variant.details.map { it.claim.id to variant } }.toMap()
        val faces = variants.associateBy { it.face.claim.id }

        fun card(detail: ClaimDetail, details: List<ClaimDetail>, state: ProgressionState): StickerCardUi {
            val claim = detail.claim
            return StickerCardUi(
                claimId = claim.id,
                variantKey = claim.variantKey.storageKey(),
                trickId = claim.trickId,
                contextId = claim.contextId,
                stickerPath = stickerPath(claim.clipId),
                trickName = catalogue.trick(claim.trickId)?.name ?: claim.trickId,
                contextName = catalogue.context(claim.contextId)?.name ?: claim.contextId,
                modifierNames = claim.modifierIds.mapNotNull { catalogue.modifier(it)?.name },
                state = state,
                clipCount = details.size,
                performedAt = claim.performedAt,
                outcome = claim.outcome,
            )
        }

        return shelves.map { shelf ->
            val cards = shelf.items.mapNotNull { id ->
                val detail = byId[id] ?: return@mapNotNull null
                when (shelf.id) {
                    // A face stands for its variant: the variant's state, and how many clips it has.
                    BagShelves.IN_THE_BAG, BagShelves.LANDED, BagShelves.WORKING ->
                        faces[id]?.let { card(detail, it.details, it.state) }
                    // A latest clip that is its variant's face is drawn as the
                    // variant's card; any other is itself, wearing the variant's state.
                    BagShelves.LATEST -> faces[id]?.let { card(detail, it.details, it.state) }
                        ?: card(detail, listOf(detail), variantOf[id]?.state ?: ProgressionState.ATTEMPTING)
                    // One card per clip: three slams on one rail are three things that happened.
                    else -> card(detail, listOf(detail), ProgressionState.ATTEMPTING)
                }
            }
            BagRow(shelf.id, shelf.title, cards)
        }
    }
}
