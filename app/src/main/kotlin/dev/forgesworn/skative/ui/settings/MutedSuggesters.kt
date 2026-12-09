package dev.forgesworn.skative.ui.settings

import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.social.Friend

/** A rider the logged-in rider has muted for trick suggestions, as Settings lists them. */
data class MutedSuggester(val pubkey: String, val name: String)

object MutedSuggesters {

    /**
     * The muted riders by name, A to Z. A name is the rider's own label for
     * the friend (as everywhere in the app), and for someone who is no longer
     * in their Kin or Kith, a short npub: they can still be unmuted.
     */
    fun rows(muted: Set<String>, friends: List<Friend>): List<MutedSuggester> {
        val byPubkey = friends.associateBy { it.pubkey.lowercase() }
        return muted
            .map { pubkey -> MutedSuggester(pubkey, byPubkey[pubkey.lowercase()]?.displayName ?: shortNpub(pubkey)) }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.pubkey }))
    }

    private fun shortNpub(pubkey: String): String =
        runCatching { Nip19.encodeNpub(pubkey).take(12) + "…" }.getOrDefault(pubkey.take(8))
}
