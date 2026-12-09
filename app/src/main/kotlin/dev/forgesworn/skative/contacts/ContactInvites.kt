package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.ContactInvite
import dev.forgesworn.signet.contacts.wire.encodeContactInvite
import dev.forgesworn.signet.contacts.wire.parseContactInvite
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

internal fun contactInviteLink(invite: ContactInvite): String =
    "https://mysignet.app/#contact-invite=" + URLEncoder.encode(encodeContactInvite(invite), "UTF-8")

/** Read the fragment locally. The mailbox capability never goes to an HTTP server. */
internal fun parseInviteText(text: String, now: Long): ContactInvite? {
    if (text.length > 8192) return null
    val raw = text.trim()
    return runCatching {
        val json = if (raw.startsWith("https://")) {
            val uri = URI(raw)
            val matches = uri.rawFragment.orEmpty().split('&').mapNotNull { part ->
                val pair = part.split('=', limit = 2)
                if (pair.size == 2 && URLDecoder.decode(pair[0], "UTF-8") == "contact-invite")
                    URLDecoder.decode(pair[1], "UTF-8") else null
            }
            matches.singleOrNull() ?: return null
        } else raw
        parseContactInvite(json, now)
    }.getOrNull()
}
