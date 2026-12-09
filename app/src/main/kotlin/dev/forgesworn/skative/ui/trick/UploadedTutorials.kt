package dev.forgesworn.skative.ui.trick

import androidx.annotation.StringRes
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.ClaimLabel
import dev.forgesworn.skative.core.FirstTutorial
import dev.forgesworn.skative.core.SavedTutorial
import dev.forgesworn.skative.core.TutorialOrder
import dev.forgesworn.skative.core.TutorialSections
import dev.forgesworn.skative.core.UploadedTutorial
import dev.forgesworn.skative.protocol.TutorialVideo
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.Verdict
import dev.forgesworn.skative.social.ReportFilter
import dev.forgesworn.skative.social.ReportItems
import dev.forgesworn.skative.social.SaveUploadResult
import dev.forgesworn.skative.social.UploadedTutorialItem
import dev.forgesworn.skative.ui.common.ClipFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

/** One uploaded tutorial's row on the trick page (§29a): a title, who made it, how long it runs. No thumbnail. */
data class UploadedRowUi(
    /** The tutorial's address: its only key. */
    val key: String,
    /** The wire `d`; with [fromPubkey] it names the player's route. */
    val id: String,
    /** The friend who shared it, or null for the rider's own upload. */
    val fromPubkey: String?,
    val title: String,
    /** The friend's name for "Tutorial by <name>"; null for the rider's own. */
    val authorName: String?,
    val durationMs: Long,
    /** The variant, when it is not plain flat ground. */
    val variantLabel: String?,
    val shared: Boolean,
    /** Set when the report filter put a note or a blur on it; the row carries the flag line. */
    val flag: ClipFlag?,
    /** Consent is bound to this exact video; null on a local-only upload. */
    val blobHash: String? = null,
)

/** One row of the Tutorials section, in §32a's order: a saved YouTube link or an upload. */
sealed interface TutorialListItem {
    val key: String

    data class Link(val row: TutorialRowUi) : TutorialListItem {
        override val key: String get() = row.key
    }

    data class Upload(val row: UploadedRowUi) : TutorialListItem {
        override val key: String get() = row.key
    }
}

/**
 * What the screens do with an uploaded tutorial beyond what core knows (§29a,
 * §35 session 14), pure so it can be tested without a view model: the filter's
 * verdicts onto rows and the chip, the copy that is built from data, and the
 * mapping of a save's result to the line the rider is shown.
 */
object TutorialUploads {

    /**
     * Every upload through the report filter: `Hide` is gone from the list
     * (and so from every count and the chip), the rest come with their
     * verdict. The rider's own are never flagged for them.
     */
    fun judged(
        filter: ReportFilter,
        items: Flow<List<UploadedTutorialItem>>,
    ): Flow<List<Pair<UploadedTutorialItem, Verdict>>> =
        filter.filter(items) { ReportItems.filterItem(it) }

    /** The wire `d` an uploaded tutorial is keyed by, from its address; null for anything that is not one. */
    fun idOf(tutorial: UploadedTutorial): String? = TutorialWorked.parseAddress(tutorial.address)?.second

    /** The flag a verdict puts on a row or a player, or null for a plain `Show`. */
    fun flagFor(item: UploadedTutorialItem, verdict: Verdict): ClipFlag? =
        if (verdict is Verdict.Show) null else ClipFlag(ReportItems.key(item), verdict, item.notForU18)

    /** What the player's title line says: a covered tutorial's title is the sharer's text, so it stays behind the cover. */
    fun shownTitle(title: String, covered: Boolean, hidden: String): String = if (covered) hidden else title

    /** The trick page's order (§32a) over the saved links and the uploads that survived the filter. */
    fun sections(saved: List<SavedTutorial>, judged: List<Pair<UploadedTutorialItem, Verdict>>): TutorialSections =
        TutorialOrder.sections(saved, judged.map { it.first.tutorial })

    /** The row for [item], with the flag its [verdict] puts on it. */
    fun row(
        item: UploadedTutorialItem,
        verdict: Verdict,
        authorName: String?,
        variantLabel: String?,
    ): UploadedRowUi {
        val tutorial = item.tutorial
        return UploadedRowUi(
            key = ReportItems.key(item),
            id = item.id,
            fromPubkey = tutorial.fromPubkey,
            title = tutorial.title,
            authorName = authorName.takeUnless { item.isOwn },
            durationMs = tutorial.durationMs,
            variantLabel = variantLabel,
            shared = tutorial.shared,
            flag = flagFor(item, verdict),
            blobHash = item.blobHash,
        )
    }

    /**
     * What each trick's "Tutorial" chip opens (§32a): the section order's
     * first, but an upload only counts when its verdict is plain `Show`. A
     * blurred or noted one is on the trick page and not the card.
     */
    fun chips(
        savedByTrick: Map<String, List<SavedTutorial>>,
        judged: List<Pair<UploadedTutorialItem, Verdict>>,
    ): Map<String, FirstTutorial> {
        val shown = judged.filter { it.second is Verdict.Show }.map { it.first.tutorial }.groupBy { it.trickId }
        return (savedByTrick.keys + shown.keys).mapNotNull { trick ->
            TutorialOrder.sections(savedByTrick[trick].orEmpty(), shown[trick].orEmpty()).firstTutorial?.let { trick to it }
        }.toMap()
    }

    /** "Flick · Switch": the variant when it is not plain flat ground, else null. */
    fun plainVariantLabel(catalogue: Catalogue, contextId: String, modifierIds: List<String>): String? {
        val plain = (contextId.isBlank() || contextId == "flat") && modifierIds.isEmpty()
        if (plain) return null
        return (modifierIds.map { catalogue.modifier(it)?.name ?: it } +
            listOfNotNull(contextId.takeIf { it.isNotBlank() }?.let { catalogue.context(it)?.name ?: it }))
            .joinToString(" · ")
    }

    /** The player's variant label, as a clip's ([ClaimLabel]): "Switch Kickflip on Flat". No context, no "on". */
    fun playerLabel(catalogue: Catalogue, tutorial: UploadedTutorial): String =
        ClaimLabel.build(catalogue, tutorial.trickId, tutorial.contextId, tutorial.modifierIds).removeSuffix(" on ")

    /** "1:05": minutes and seconds, the way a row shows how long a tutorial runs. */
    fun duration(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(seconds / 60, seconds % 60)
    }

    /** "Worked for Sam, Alex" for one or two friends, "Worked for 3 friends" from three: [TutorialOrder.savedBy]'s shape. */
    fun workedFor(names: List<String>): String? = when {
        names.isEmpty() -> null
        names.size <= NAMED_LIMIT -> "Worked for " + names.joinToString(", ")
        else -> "Worked for ${names.size} friends"
    }

    private const val NAMED_LIMIT = 2

    /** The 3 minute cap, in the milliseconds the trim bar works in. */
    const val MAX_LENGTH_MS: Long = TutorialVideo.MAX_SECONDS * 1000L

    /**
     * What the rider is told of a save that did not happen: the plan's Copy
     * for a cut over the cap and a file over 200 MB, and the add flows' usual
     * line for any other failure.
     */
    enum class Problem(@StringRes val message: Int) {
        TOO_LONG(R.string.tutorial_trim_cap),
        TOO_BIG(R.string.tutorial_upload_too_big),
        FAILED(R.string.share_failed),
    }

    /** What came of a save, for the add flow. */
    sealed interface SaveOutcome {
        data class Saved(val id: String) : SaveOutcome
        data class Refused(val problem: Problem) : SaveOutcome
    }

    /**
     * The same for a save that may have thrown: a logout during the transcode, a Room failure. It is a line, not
     * a crash; cancelling the scope is not a failure and is passed on.
     */
    fun outcome(result: Result<SaveUploadResult>): SaveOutcome = result.fold(
        onSuccess = { outcome(it) },
        onFailure = { failure ->
            if (failure is CancellationException) throw failure
            SaveOutcome.Refused(Problem.FAILED)
        },
    )

    fun outcome(result: SaveUploadResult): SaveOutcome = when (result) {
        is SaveUploadResult.Saved -> SaveOutcome.Saved(result.id)
        SaveUploadResult.TooLong -> SaveOutcome.Refused(Problem.TOO_LONG)
        SaveUploadResult.TooBig -> SaveOutcome.Refused(Problem.TOO_BIG)
        is SaveUploadResult.Failed -> SaveOutcome.Refused(Problem.FAILED)
    }
}
