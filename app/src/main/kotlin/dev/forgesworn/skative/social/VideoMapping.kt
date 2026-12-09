package dev.forgesworn.skative.social

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.media.MediaGeometry
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.SkativeClaim

/**
 * The second event a Public claim publishes: its NIP-71 video (§14).
 *
 * A Public claim goes out twice. The kind 30580 is Skative talking to Skative
 * -- the trick, the context, the modifiers, the spot -- and no other client
 * knows what any of that means. The kind 21 or 22 is the same clip as an
 * ordinary Nostr video, so Amethyst, Primal and Olas show it, and its `a` tag
 * points back at the 30580 for anything that does understand the rest.
 *
 * Pure, and separate from [Publisher], because what leaves the phone under the
 * rider's name is worth being able to read and test without a relay. The two
 * mappings are deliberately siblings: [ClaimMapping] decides what the
 * structured claim says, this decides what the open feed sees.
 *
 * What it never carries is anything [ClaimMapping] holds back. There is no
 * geohash, no spot id and no spot name on a video event at all -- a NIP-71
 * video has nowhere to put them that a stranger's client would render, and
 * inventing a place would be publishing the one thing §4 exists to withhold.
 */
object VideoMapping {

    /** The `30580:<pubkey>:<d>` coordinate the video's `a` tag points at. */
    fun claimAddress(authorPubkey: String, claimId: String): String =
        "${SkativeClaim.KIND}:${authorPubkey.lowercase()}:$claimId"

    /**
     * The video event for a claim that has just been uploaded.
     *
     * [videoUrl], [blobSha256] and [imageUrl] come from the Blossom upload
     * rather than from the local files, exactly as [ClaimMapping]'s do: the
     * hash that matters to a reader is the hash of the blob they can fetch.
     *
     * The dimensions are the *exported* ones, not the source's:
     * [dev.forgesworn.skative.media.ClipTrimmer] caps the shorter side at
     * 1080, and a `dim` naming a 4K source would make every player letterbox a
     * video that is not that shape. A source with no dimensions recorded
     * yields no `dim` at all, which is honest and, per
     * [Nip71Video.fromClaim]'s rule, keeps the event at kind 21.
     *
     * The clip's own measured size wins over any of that when it is there.
     * Predicting the export from the source was always a guess -- the rider
     * can turn a clip a quarter on the trim step, and a device's encoder is
     * allowed to fall back to a size it can actually do -- so a row that has
     * been measured off the written file is the only number worth publishing.
     */
    fun toVideo(
        claim: Claim,
        clip: Clip?,
        source: SourceVideo?,
        videoUrl: String,
        blobSha256: String? = null,
        imageUrl: String? = null,
        authorPubkey: String,
        createdAt: Long = System.currentTimeMillis() / 1000,
        maxShortSide: Int = MediaGeometry.MAX_SHORT_SIDE,
        /** The names for the brands the claim tags, where the device knows them (§17). */
        brandNames: Map<String, String> = emptyMap(),
    ): Nip71Video {
        val exported = exportedSize(clip, source, maxShortSide)
        return Nip71Video.fromClaim(
            sport = claim.sport.id,
            // A claim always has a label; falling back to the trick id keeps a
            // row from being titled with an empty string if one ever does not.
            label = claim.label.takeIf { it.isNotBlank() } ?: claim.trickId,
            videoUrl = videoUrl,
            sha256 = blobSha256,
            imageUrl = imageUrl,
            width = exported?.first,
            height = exported?.second,
            // The claim's range, which is what is uploaded: for an accepted
            // whole train (§42) that is the cut of the rider's segment.
            durationSeconds = clip?.durationMs?.takeIf { it > 0 }?.let { it / 1000.0 },
            outcome = ClaimMapping.wireOutcome(claim.outcome),
            claimAddress = claimAddress(authorPubkey, claim.id),
            // §17: the brands go on the video too. The open feed is where a
            // brand's clips are actually watched, by clients that have never
            // heard of kind 30580 -- unlike the geohash and the spot, which
            // are withheld here on purpose, a brand tag says nothing about
            // where the rider was.
            brandIds = claim.brandIds,
            brandNames = brandNames.filterKeys { it in claim.brandIds },
            contentWarningU18 = claim.notForU18,
            createdAt = createdAt,
        )
    }

    /**
     * What the trimmer actually wrote: the clip's measured size where one was
     * taken, and otherwise the source capped on its shorter side.
     */
    internal fun exportedSize(clip: Clip?, source: SourceVideo?, maxShortSide: Int): Pair<Int, Int>? {
        val measured = clip?.width to clip?.height
        if (measured.first != null && measured.second != null &&
            measured.first!! > 0 && measured.second!! > 0
        ) {
            return measured.first!! to measured.second!!
        }
        if (source == null || source.width <= 0 || source.height <= 0) return null
        val turned = MediaGeometry.orientedSize(source.width, source.height, clip?.rotation ?: 0)
        return MediaGeometry.cappedSize(turned.first, turned.second, maxShortSide) ?: turned
    }
}
