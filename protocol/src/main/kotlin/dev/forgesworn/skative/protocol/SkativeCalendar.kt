package dev.forgesworn.skative.protocol

/**
 * The compiled-in identity of the aggregated events calendar: the key the
 * crawler in `tools/events` signs its listings with (decisions v0.2 §18b).
 *
 * A **fourth** pinned key, and deliberately not one of the other three. The
 * release key ([dev.forgesworn.skative.protocol.release.ReleaseTrust]) says
 * "this APK is genuine" and lives offline; the project key ([SkativeProject])
 * says "this shop chipped in"; the verifier keys ([SkativeVerifiers]) say who
 * may vouch for a spot. This one says only "we read this on a venue's public
 * page", it lives on a laptop that runs a crawler on a cron line, and it must
 * be rotatable without shipping a release -- which is exactly why it cannot be
 * any of the others.
 *
 * **Nothing signed by this key is a claim about a venue.** It is a listing
 * with a `source` link back to the page it was taken from. The venue may claim
 * its spot (§12) and publish its own events, which then rank above these
 * (§18b), and may ask for its listings to be withdrawn, which the tool honours
 * through its denylist.
 *
 * The pubkey ships as 64 zeros until the ceremony -- the secret half is
 * bootstrapped by the tool into `~/.skative-calendar/calendar-key.hex` exactly
 * as `publish-release.mjs` does for the release key, and never lives in this
 * repo. 64 zeros can never verify a Schnorr signature, so while
 * [isConfigured] is false nothing is ever attributed to the calendar and the
 * app simply shows those events as anybody else's.
 */
object SkativeCalendar {

    /**
     * The calendar key's pubkey: the key `tools/events/publish.mjs`
     * bootstrapped on the owner's machine on 2026-09-08
     * (`~/.skative-calendar/calendar-key.hex`). Rotating it means shipping a
     * release with the new value here, which is the point of it being a
     * separate key from the release key (§18b).
     */
    const val CALENDAR_PUBKEY_HEX: String =
        "0daaf67de4d094623de651b7abbb795144cb41857978014269a7065a6ee8a35c"

    /**
     * What the app calls this author on a card and a detail screen.
     *
     * A name rather than a truncated npub, because "Skative calendar" is the
     * honest answer to "who says so" and an npub is not an answer at all.
     */
    const val DISPLAY_NAME: String = "Skative calendar"

    /** False while [CALENDAR_PUBKEY_HEX] is still the all-zero placeholder. */
    val isConfigured: Boolean
        get() = CALENDAR_PUBKEY_HEX.any { it != '0' }

    /** Whether [pubkey] is the calendar key. Case-insensitive, like every hex comparison here. */
    fun isCalendarKey(pubkey: String?): Boolean =
        isConfigured && pubkey != null && pubkey.hexEquals(CALENDAR_PUBKEY_HEX)
}
