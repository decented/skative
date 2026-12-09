package dev.forgesworn.skative.ui.player

import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.social.PublicFeedMapping
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.friends.FeedThumb
import dev.forgesworn.skative.ui.friends.FeedThumbnail
import java.io.File

/**
 * The still a friend's or a stranger's clip is drawn as before its first frame,
 * and on a neighbouring row, which holds no player (navigation overhaul §4).
 *
 * The picture its feed card shows, by the card's own rules, so a page never
 * draws something its card would not: a friend's sticker only once this device
 * has opened it, a stranger's only from a web url. A [PlayerClipUi.poster] is a
 * file path or a web url, and the page tells them apart.
 *
 * Pure, so the rules are a test rather than something to squint at on a phone.
 */
object RemotePosters {

    /** A friend's clip: its sticker, decrypted or in the clear, or nothing (black) when there is none to show. */
    fun friend(claim: RemoteClaim, decrypted: File?): String? =
        when (val thumb = FeedThumbnail.of(claim, decrypted)) {
            is FeedThumb.Picture -> when (val model = thumb.model) {
                is File -> model.absolutePath
                is String -> model
                else -> null
            }
            else -> null
        }

    /** An Everyone clip: the event's own poster frame, when it is a web url. */
    fun everyone(row: PublicFeedEntity): String? = row.imageUrl?.takeIf { PublicFeedMapping.isWebUrl(it) }

    /** Whether a poster is a url to fetch rather than a file on this phone. */
    fun isUrl(poster: String): Boolean = PublicFeedMapping.isWebUrl(poster)
}
