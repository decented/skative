package dev.forgesworn.skative.ui.player

/**
 * What a page of the player actually has to play (decisions-v0.2 §20b).
 *
 * §20b asks for one composable for the rider's own clips, a friend's, and the
 * Everyone feed's, and the only real difference between the three is where the
 * bytes come from. Saying that as a type rather than as three screens is what
 * lets the gestures, the overlay, the orientation handling and the player pool
 * be written once: the page reads this, and nothing else about the page cares
 * whose clip it is.
 */
sealed interface PlayerVideo {

    /**
     * A file on this device.
     *
     * The rider's own clip in the scrapbook, or a friend's clip already
     * fetched and decrypted into the cache -- the same thing to play, and
     * deliberately the same case, because the difference is about who owns it
     * rather than about how it is decoded.
     */
    data class Local(val path: String) : PlayerVideo

    /**
     * A friend's clip that has not been fetched yet.
     *
     * Fetched on a tap rather than on sight, as it always was: it is a
     * download of somebody else's video onto the rider's phone, over whatever
     * connection they are on, and the app does not make that decision for
     * them. [progressPercent] is non-null while one is running.
     */
    data class Fetchable(
        val address: String,
        val encrypted: Boolean,
        val progressPercent: Int? = null,
        val error: String? = null,
    ) : PlayerVideo {
        val fetching: Boolean get() = progressPercent != null
    }

    /**
     * A url played straight off the network (§14).
     *
     * Streamed rather than downloaded: this is a stranger's video, and nothing
     * about watching it should leave a file in the rider's scrapbook. Media3's
     * own cache is the only copy, and it lives and dies with the OS's cache.
     */
    data class Stream(val url: String) : PlayerVideo

    /** Nothing playable: a claim with no clip, a feed row with no `imeta` url. */
    data object None : PlayerVideo
}

/**
 * Whose sheet a tap on the overlay opens.
 *
 * The rider's own clip gets everything the old clip screen had. Somebody
 * else's gets what the old remote and feed screens had, which is a different
 * vocabulary entirely -- vouching, muting, reporting -- and pretending
 * otherwise would put "Delete" on a stranger's video.
 */
sealed interface SheetTarget {
    /** The rider's own claim: [dev.forgesworn.skative.ui.clip.ClipSheet]. */
    data class Own(val claimId: String) : SheetTarget

    /** A claim somebody else made: vouch, mute, report, open the author. */
    data class Remote(val address: String, val authorPubkey: String) : SheetTarget

    /** A row of the Everyone feed: mute, report, hand it on, open the claim behind it. */
    data class Feed(val eventId: String, val authorPubkey: String) : SheetTarget
}
