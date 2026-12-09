package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.social.PublicFeedMapping
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import java.io.File

/** What the square at the left of a Friends feed card shows. */
sealed interface FeedThumb {
    /** A sticker: a url in the clear, or a file this device decrypted. */
    data class Picture(val model: Any) : FeedThumb

    /** Friends-only, the key is held, and the sticker is still being opened (or could not be fetched). */
    data object Opening : FeedThumb

    /** Friends-only and this device has no key for it: the one case a padlock is honest. */
    data object Locked : FeedThumb

    /** Nothing to show: a public claim with no sticker. */
    data object None : FeedThumb
}

/**
 * The Friends feed's thumbnail, decided (§35 item 2).
 *
 * The card used to draw a padlock whenever `isEncrypted` was true -- and
 * `isEncrypted` means *a content key is held*, so the padlock went up in
 * exactly the cases where the app could open the sticker, and never where it
 * could not. The padlock now means what it says: a Friends clip whose key never
 * reached this device.
 *
 * Pure, so the rule is testable without an image loader.
 */
object FeedThumbnail {

    fun of(claim: RemoteClaim, decrypted: File?): FeedThumb = when {
        claim.isEncrypted && decrypted != null -> FeedThumb.Picture(decrypted)
        keyMissing(claim) -> FeedThumb.Locked
        claim.isEncrypted -> if (claim.imageUrl != null) FeedThumb.Opening else FeedThumb.None
        // A clear sticker is a url off somebody else's event: loaded only if
        // it is a web url, for [PublicFeedMapping.isWebUrl]'s reason.
        PublicFeedMapping.isWebUrl(claim.imageUrl) -> FeedThumb.Picture(requireNotNull(claim.imageUrl))
        else -> FeedThumb.None
    }

    /** Whether there is an encrypted sticker this device holds the key to, and so should fetch. */
    fun wantsDecrypt(claim: RemoteClaim): Boolean = claim.isEncrypted && claim.imageUrl != null

    /**
     * A Friends clip that arrived without its key: the sticker, if any, is
     * ciphertext, and nothing on this device can open it.
     */
    private fun keyMissing(claim: RemoteClaim): Boolean =
        claim.visibility == WireVisibility.FRIENDS && !claim.isEncrypted
}
