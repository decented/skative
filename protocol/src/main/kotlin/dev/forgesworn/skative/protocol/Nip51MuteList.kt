package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

/**
 * A NIP-51 mute list: kind 10000, replaceable, one per identity.
 *
 * The open feed is unmoderated (decisions v0.2 §14), so muting is the rider's
 * own moderation. NIP-51 gives every list two halves: entries in the event's
 * `tags`, which the world can read, and entries in a NIP-44 payload encrypted
 * **to the author's own key**, which only they can. Skative mutes privately by
 * default -- a public mute list is a public accusation, and a rider blocking
 * somebody who bullies them should not have to announce it.
 *
 * Only the two entry types the feed acts on are modelled: `p` (a pubkey) and
 * `t` (a hashtag). NIP-51 also allows `e` (threads) and `word` (a muted
 * string), which Skative has no UI for -- but the list is *replaceable*, so
 * publishing one built from a parse would erase whatever the rider set in
 * another client. Everything not modelled is therefore carried through
 * verbatim in [otherPublicTags] and [otherPrivateTags].
 *
 * Nothing throws. A mute list arrives from a relay like everything else, and a
 * list that fails to decrypt still has a readable public half.
 */
data class Nip51MuteList(
    /** Muted pubkeys anybody can see. */
    val publicPubkeys: List<String> = emptyList(),
    /** Muted hashtags anybody can see. */
    val publicHashtags: List<String> = emptyList(),
    /** Muted pubkeys carried in the encrypted section. */
    val privatePubkeys: List<String> = emptyList(),
    /** Muted hashtags carried in the encrypted section. */
    val privateHashtags: List<String> = emptyList(),
    /** Public entries this client does not model, kept so a replace does not lose them. */
    val otherPublicTags: List<List<String>> = emptyList(),
    /** The same, for the encrypted half. */
    val otherPrivateTags: List<List<String>> = emptyList(),
) {

    /** The public half: exactly what goes in the event's `tags`. */
    fun toTags(): List<List<String>> = buildList {
        publicPubkeys.forEach { add(listOf("p", it)) }
        publicHashtags.forEach { add(listOf("t", it)) }
        addAll(otherPublicTags)
    }

    /**
     * The replaceable event for this list.
     *
     * Takes the [signer] rather than a key because the private half is
     * encrypted to the author's own pubkey, and for a Signet identity that
     * encryption is a NIP-46 round trip. An empty private half writes empty
     * content rather than an encrypted empty array: a payload that decrypts to
     * nothing is a pointless 150 bytes on every relay, and its presence would
     * suggest to an observer that something is being hidden.
     */
    suspend fun toUnsigned(signer: Signer, createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent {
        val private = privateTags()
        val content = if (private.isEmpty()) "" else signer.nip44Encrypt(signer.pubkeyHex, encodeTags(private))
        return UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = content)
    }

    private fun privateTags(): List<List<String>> = buildList {
        privatePubkeys.forEach { add(listOf("p", it)) }
        privateHashtags.forEach { add(listOf("t", it)) }
        addAll(otherPrivateTags)
    }

    companion object {
        /** NIP-51's mute list. Not a Skative kind, so not in [SkativeKinds]. */
        const val KIND: Int = 10000

        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * Reads a mute list. [signer] is the reader's own signer, used to
         * decrypt the private half; pass null (or somebody else's) and only
         * the public half comes back.
         *
         * [expectedAuthor] is who the list is supposed to be by. It is optional
         * because a client reading somebody else's public mute list is a
         * legitimate thing to do -- but a client reading its *own* must pass
         * it. Kind 10000 is replaceable and the list is republished whole on
         * every change, so a foreign one accepted here comes back signed by the
         * reader a moment later, with everybody they had blocked silently
         * unblocked. A relay is free to answer an `authors` filter with
         * anything at all, so the filter is not the check.
         *
         * Returns null for the wrong kind or the wrong author. A mute list with
         * unreadable content is not a broken list, it is a list whose private
         * half is not ours to read.
         */
        suspend fun parse(event: NostrEvent, signer: Signer? = null, expectedAuthor: String? = null): Nip51MuteList? {
            if (event.kind != KIND) return null
            if (expectedAuthor != null && !event.pubkey.equals(expectedAuthor, ignoreCase = true)) return null
            val private = if (signer == null || event.content.isEmpty()) {
                emptyList()
            } else {
                try {
                    decodeTags(signer.nip44Decrypt(signer.pubkeyHex, event.content))
                } catch (_: Exception) {
                    emptyList()
                }
            }
            return Nip51MuteList(
                publicPubkeys = values(event.tags, "p"),
                publicHashtags = values(event.tags, "t"),
                privatePubkeys = values(private, "p"),
                privateHashtags = values(private, "t"),
                otherPublicTags = others(event.tags),
                otherPrivateTags = others(private),
            )
        }

        /** Whether [pubkey] is muted, in either half. Hex case never decides it. */
        fun isMuted(pubkey: String, list: Nip51MuteList): Boolean {
            val wanted = pubkey.normaliseHex()
            return (list.publicPubkeys + list.privatePubkeys).any { it.normaliseHex() == wanted }
        }

        /** Whether [hashtag] is muted, in either half. */
        fun isHashtagMuted(hashtag: String, list: Nip51MuteList): Boolean {
            val wanted = hashtag.lowercase()
            return (list.publicHashtags + list.privateHashtags).any { it.lowercase() == wanted }
        }

        /**
         * The replacement event that adds [pubkey] to [list].
         *
         * Kind 10000 is replaceable, so a mute is not an increment: it is the
         * whole list published again. The caller must therefore hand over the
         * list it last read, or it will silently unmute everybody else.
         *
         * Already-muted is a no-op that still produces an event, so a double
         * tap in the UI cannot produce a duplicate entry.
         */
        suspend fun mute(
            pubkey: String,
            list: Nip51MuteList,
            signer: Signer,
            private: Boolean = true,
            createdAt: Long = System.currentTimeMillis() / 1000,
        ): NostrEvent {
            val next = when {
                isMuted(pubkey, list) -> list
                private -> list.copy(privatePubkeys = list.privatePubkeys + pubkey.normaliseHex())
                else -> list.copy(publicPubkeys = list.publicPubkeys + pubkey.normaliseHex())
            }
            return signer.sign(next.toUnsigned(signer, createdAt))
        }

        /** The replacement event that removes [pubkey] from both halves of [list]. */
        suspend fun unmute(
            pubkey: String,
            list: Nip51MuteList,
            signer: Signer,
            createdAt: Long = System.currentTimeMillis() / 1000,
        ): NostrEvent {
            val wanted = pubkey.normaliseHex()
            val next = list.copy(
                publicPubkeys = list.publicPubkeys.filterNot { it.normaliseHex() == wanted },
                privatePubkeys = list.privatePubkeys.filterNot { it.normaliseHex() == wanted },
            )
            return signer.sign(next.toUnsigned(signer, createdAt))
        }

        /**
         * Every entry that is not a `p` or a `t`. A malformed `p`/`t` is not
         * carried through -- it named nothing to begin with, and re-emitting
         * it would spread one client's bug.
         */
        private fun others(tags: List<List<String>>): List<List<String>> =
            tags.filter { it.isNotEmpty() && it[0] != "p" && it[0] != "t" }

        private fun values(tags: List<List<String>>, name: String): List<String> =
            tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }.filter { it.isNotEmpty() }

        /** The private half is a stringified tags array, per NIP-51. */
        private fun encodeTags(tags: List<List<String>>): String = tagsToJson(tags).toString()

        private fun decodeTags(json: String): List<List<String>> =
            tagsFromJson(JSON.parseToJsonElement(json).jsonArray)
    }
}
