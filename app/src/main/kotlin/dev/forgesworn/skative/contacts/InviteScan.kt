package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.ContactInvite

/** What the scanner does with a piece of scanned or pasted text. */
internal sealed interface InviteScan {
    /** A usable invite from somebody else, and contacts are connected: hand it to My Signet. */
    data class Forward(val invite: ContactInvite) : InviteScan

    /** Nothing is handed over, and My Signet is not opened. [message] says why, in plain words. */
    data class Refuse(val message: String) : InviteScan
}

internal const val INVITE_UNUSABLE = "That invite isn't usable. Ask for a new one from My Signet."
internal const val PROFILE_CODE_NOT_INVITE =
    "That's a profile code, not a friend invite. Ask them for their friend code."
internal const val INVITE_OWN = "That's your own invite."
internal const val CONTACTS_NOT_CONNECTED = "Connect My Signet contacts first."

/**
 * Whether Skative's contacts are connected to My Signet: approved, not
 * revoked, and not still waiting for the six-digit code to be entered.
 */
internal fun contactsConnected(state: ContactsDirectoryState): Boolean =
    state.pairing != null && !state.contacts.revoked && state.pairingCode == null

/**
 * Decides what a scan does. The invite goes to My Signet only when contacts
 * are connected; otherwise the rider is told so and My Signet is left alone.
 * Opening it regardless (as the scanner once did, with a bare link) loses the
 * invite whenever the hand-over then fails, and tells the rider nothing.
 */
internal fun scanInvite(text: String, now: Long, ownPubkey: String?, directory: ContactsDirectoryState): InviteScan {
    val invite = parseInviteText(text, now)
        ?: return InviteScan.Refuse(if (looksLikeProfileCode(text)) PROFILE_CODE_NOT_INVITE else INVITE_UNUSABLE)
    if (invite.recipient == ownPubkey) return InviteScan.Refuse(INVITE_OWN)
    if (!contactsConnected(directory)) return InviteScan.Refuse(CONTACTS_NOT_CONNECTED)
    return InviteScan.Forward(invite)
}

private val PROFILE_CODE = Regex("^(?:npub|nprofile)1[023456789acdefghjklmnpqrstuvwxyz]{20,}$", RegexOption.IGNORE_CASE)
private val PUBKEY_HEX = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)

/**
 * Whether scanned text is somebody's profile (an npub, an nprofile, a bare
 * public key, with or without `nostr:` or a web link around it) rather than a
 * friend invite. The Identity screen's "Show npub" QR is the likely mistake,
 * and "That invite isn't usable" does not tell the rider what they scanned.
 */
internal fun looksLikeProfileCode(text: String): Boolean {
    if (text.length > 1024) return false
    var raw = text.trim()
    if (raw.startsWith("nostr:", ignoreCase = true)) raw = raw.substring(6)
    else if (raw.startsWith("https://", ignoreCase = true)) {
        // A profile link ends in the code: https://host/npub1..., or #npub1...
        raw = raw.substringBefore('?').trimEnd('/').substringAfterLast('/').substringAfterLast('#')
    }
    return PROFILE_CODE.matches(raw) || PUBKEY_HEX.matches(raw)
}
