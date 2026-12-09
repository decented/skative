package dev.forgesworn.skative.protocol

/**
 * "Try this one": kind 30590, a friend suggesting a trick (§36b, §35 session 10).
 *
 * Gift-wrapped (NIP-59) to the rider alone and published nowhere else, like
 * the game kinds. The suggestion names a variant the way a claim does -- a
 * trick, an optional context, and any modifiers -- plus a short note, which
 * is the event content.
 *
 * Addressable only in the sense of the kind number: the `d` tag is the
 * suggestion's own id, and the wrap is one copy to one recipient.
 */
data class TrickSuggestion(
    val id: String,
    /** The rider the suggestion is for: the `p` tag. */
    val riderPubkey: String,
    val sport: String,
    val trick: String,
    val context: String? = null,
    val modifiers: List<String> = emptyList(),
    /** Optional, at most [MAX_NOTE] characters; longer is cut on parse. */
    val note: String = "",
) {

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank()) { "a suggestion has an id" }
        require(PUBKEY_HEX.matches(riderPubkey)) { "p must be a 32-byte pubkey in hex, got '$riderPubkey'" }
        require(sport.isNotBlank() && trick.isNotBlank()) { "a suggestion names a sport and a trick" }
        add(listOf("d", id))
        add(listOf("p", riderPubkey.normaliseHex()))
        add(listOf("sport", sport))
        add(listOf("trick", trick))
        context?.let { add(listOf("context", it)) }
        modifiers.forEach { add(listOf(MODIFIER, it)) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the rider. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = cutNote(note))

    companion object {
        /** Kind 30590. The number is [SkativeKinds.TRICK_SUGGESTION]'s. */
        const val KIND: Int = SkativeKinds.TRICK_SUGGESTION

        /** The tag naming one modifier, as on a claim; zero or more per suggestion. */
        const val MODIFIER: String = "m"

        /** The longest id, trick, context or modifier accepted off the wire. */
        const val MAX_ID: Int = 64

        /** The most modifiers one suggestion may carry. */
        const val MAX_MODIFIERS: Int = 8

        /**
         * Whether a value is fit to store: bounded, and free of the two
         * characters (`,` and `|`) the app joins variants with.
         */
        internal fun sane(value: String): Boolean = value.length <= MAX_ID && ',' !in value && '|' !in value

        /** The longest note, in characters (code points, so an emoji is one). */
        const val MAX_NOTE: Int = 140

        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        internal fun cutNote(note: String): String =
            if (note.codePointCount(0, note.length) <= MAX_NOTE) note
            else note.substring(0, note.offsetByCodePoints(0, MAX_NOTE))

        /** Returns null for anything that is not a well-formed suggestion. Never throws. */
        fun parse(event: NostrEvent): TrickSuggestion? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): TrickSuggestion? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): TrickSuggestion? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")
            val rider = first("p")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            val sport = first("sport")
            val trick = first("trick")
            val context = first("context")
            val modifiers = tags.filter { it.size >= 2 && it[0] == MODIFIER && it[1].isNotEmpty() }.map { it[1] }
            if (id == null || rider == null || sport == null || trick == null) {
                null
            } else if (modifiers.size > MAX_MODIFIERS || !(listOf(id, trick) + listOfNotNull(context) + modifiers).all(::sane)) {
                null
            } else {
                TrickSuggestion(
                    id = id,
                    riderPubkey = rider,
                    sport = sport,
                    trick = trick,
                    context = context,
                    modifiers = modifiers,
                    note = cutNote(content),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * "I landed it": kind 30591, the rider telling the suggester (§36b).
 *
 * Gift-wrapped to the suggester alone. It names the suggestion it answers and
 * nothing else about the clip: the rider shares clips as they always do, and
 * the suggester's app only needs to flip the suggestion to landed.
 */
data class SuggestionLanded(
    /** This notice's own id: a fresh UUID, the `d` tag. */
    val id: String,
    /** The id of the [TrickSuggestion] this answers: the `suggestion` tag. */
    val suggestionId: String,
    /** The suggester, who the notice is for: the `p` tag. */
    val suggesterPubkey: String,
    val sport: String,
) {

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank() && suggestionId.isNotBlank()) { "a landed notice has an id and names a suggestion" }
        require(PUBKEY_HEX.matches(suggesterPubkey)) { "p must be a 32-byte pubkey in hex, got '$suggesterPubkey'" }
        require(sport.isNotBlank()) { "a landed notice names a sport" }
        add(listOf("d", id))
        add(listOf(SUGGESTION, suggestionId))
        add(listOf("p", suggesterPubkey.normaliseHex()))
        add(listOf("sport", sport))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the suggester. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** Kind 30591. The number is [SkativeKinds.SUGGESTION_LANDED]'s. */
        const val KIND: Int = SkativeKinds.SUGGESTION_LANDED

        const val SUGGESTION: String = "suggestion"

        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        /** Returns null for anything that is not a well-formed notice. Never throws. */
        fun parse(event: NostrEvent): SuggestionLanded? =
            if (event.kind != KIND) null else parseTags(event.tags)

        fun parse(rumor: UnsignedEvent): SuggestionLanded? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags)

        private fun parseTags(tags: List<List<String>>): SuggestionLanded? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")
            val suggestion = first(SUGGESTION)
            val suggester = first("p")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            val sport = first("sport")
            if (id == null || suggestion == null || suggester == null || sport == null) null
            else if (!TrickSuggestion.sane(id) || !TrickSuggestion.sane(suggestion)) null
            else SuggestionLanded(id, suggestion, suggester, sport)
        } catch (_: Exception) {
            null
        }
    }
}
