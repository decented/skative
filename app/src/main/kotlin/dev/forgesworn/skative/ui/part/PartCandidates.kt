package dev.forgesworn.skative.ui.part

import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionRules
import dev.forgesworn.skative.core.ProgressionSettings
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.ClaimDetail
import dev.forgesworn.skative.data.AppContainer
import dev.forgesworn.skative.media.ClipSpeed
import dev.forgesworn.skative.media.PartClip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import java.io.File

/** A claim the part editor can pick: it has a clip (§37a.1). */
data class PartCandidate(
    val claimId: String,
    val label: String,
    val stickerPath: String?,
    val performedAt: Long,
    /** This claim was landed (not a bail, a fail or sketchy). */
    val landed: Boolean,
    /** Landed, and its variant is in the bag. */
    val inTheBag: Boolean,
    val filePath: String,
    val rangeStartInFileMs: Long,
    val durationMs: Long,
    val width: Int? = null,
    val height: Int? = null,
    /** Where the clip says it was ([ClaimDetail.spotLabel]), for a one-tap text overlay. */
    val spotLabel: String? = null,
    val trickId: String = "",
    /** The clip's own "Not for under-18s": a part made from it carries the flag and cannot clear it. */
    val notForU18: Boolean = false,
)

/** A picked clip in the part, with the cut the rider made of it (0 to its length) and its speed. */
data class PartRow(
    val candidate: PartCandidate,
    val inMs: Long,
    val outMs: Long,
    val speed: ClipSpeed = ClipSpeed.NORMAL,
) {
    val claimId: String get() = candidate.claimId

    fun toClip(): PartClip = PartClip(
        claimId = candidate.claimId,
        label = candidate.label,
        filePath = candidate.filePath,
        rangeStartInFileMs = candidate.rangeStartInFileMs,
        claimDurationMs = candidate.durationMs,
        inMs = inMs,
        outMs = outMs,
        width = candidate.width,
        height = candidate.height,
        speed = speed,
        performedAt = candidate.performedAt,
    )

    val lengthMs: Long get() = toClip().lengthMs

    /** How long it runs in the part, slow motion counted. */
    val playedMs: Long get() = toClip().playedMs

    companion object {
        /** A freshly picked clip: the whole of it. */
        fun whole(candidate: PartCandidate) = PartRow(candidate, 0L, candidate.durationMs)
    }
}

/** Where the part editor's clips come from: a seam, so the view model is tested without a database. */
fun interface PartSource {
    /** Every pickable claim in the sport, newest first. */
    fun candidates(): Flow<PartCandidates.Found>
}

object PartCandidates {

    /** The pickable claims, and how many were left out because their clip file is not on the phone. */
    data class Found(val candidates: List<PartCandidate>, val missing: Int = 0)

    /**
     * Every claim in [claims] with a clip, newest first. Rolls and To sort are not sources in
     * phase 1: they are raw footage with no clip until a trick is cut from them.
     *
     * In the bag is per variant, worked out from every claim (bails included, as the Bag does);
     * a bail of a bagged trick is not itself "in the bag".
     *
     * A claim whose clip file is not on the phone ([fileExists] says no) cannot go in a part, so
     * it is dropped and counted in [Found.missing]. This reads the disk: call it off the main thread.
     */
    fun from(
        claims: List<ClaimDetail>,
        settings: ProgressionSettings,
        fileExists: (String) -> Boolean = { File(it).exists() },
        stickerPath: (Clip) -> String?,
    ): Found {
        val stateByVariant = claims
            .groupBy { it.claim.variantKey }
            .mapValues { (_, details) -> ProgressionRules.stateFor(details.map { it.evidence() }, settings) }
        var missing = 0
        val candidates = claims
            .mapNotNull { detail ->
                val clip = detail.clip ?: return@mapNotNull null
                if (!fileExists(clip.filePath)) {
                    missing++
                    return@mapNotNull null
                }
                val claim = detail.claim
                val landed = claim.outcome == Outcome.LANDED
                PartCandidate(
                    claimId = claim.id,
                    label = claim.label,
                    stickerPath = stickerPath(clip),
                    performedAt = claim.performedAt,
                    landed = landed,
                    inTheBag = landed && stateByVariant[claim.variantKey] == ProgressionState.IN_THE_BAG,
                    filePath = clip.filePath,
                    rangeStartInFileMs = clip.rangeStartInFileMs,
                    durationMs = clip.durationMs,
                    width = clip.width,
                    height = clip.height,
                    spotLabel = detail.spotLabel,
                    trickId = claim.trickId,
                    notForU18 = claim.notForU18,
                )
            }
            .sortedByDescending { it.performedAt }
        return Found(candidates, missing)
    }
}

/** The real [PartSource]: the sport's claims from the scrapbook, with the rider's in-the-bag count. */
class ScrapbookPartSource(private val container: AppContainer, private val sport: Sport) : PartSource {
    override fun candidates(): Flow<PartCandidates.Found> =
        combine(container.scrapbook.observeClaims(sport), container.progressionPreferences.settings) { claims, settings ->
            PartCandidates.from(claims, settings) { clip ->
                // The sticker, or the thumbnail for a clip from before stickers.
                val sticker = container.mediaStorage.stickerFile(clip.id)
                when {
                    sticker.exists() -> sticker.absolutePath
                    File(clip.thumbnailPath).exists() -> clip.thumbnailPath
                    else -> null
                }
            }
        }.flowOn(Dispatchers.IO)
}
