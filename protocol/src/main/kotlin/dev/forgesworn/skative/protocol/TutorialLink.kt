package dev.forgesworn.skative.protocol

/**
 * A YouTube link a rider saved against a trick variant and shared with their
 * Kin and Kith: kind 30593 (§32, §35 session 11).
 *
 * Gift-wrapped (NIP-59), one wrap per friend, and published nowhere in the
 * clear, like the suggestion kinds. The `d` tag is the saver's own row id, so
 * sending the same `d` again updates the receiver's copy; the same kind with
 * `["deleted", "1"]` withdraws it, and carries nothing else.
 *
 * The variant is named the way a claim names it: sport, trick, an optional
 * context, and `m` tags for the modifiers.
 *
 * This type does not judge the URL. The protocol module knows nothing of
 * YouTube; the receiving app cleans [url] again with `YouTubeLinks` and drops
 * the rumor if it is refused. Nothing here is trusted for being well formed.
 */
data class TutorialLink(
    val id: String,
    /** The canonical URL the saver's app cleaned. Blank for a withdrawal. */
    val url: String = "",
    /** Fetched by the saver's phone at save time, or typed. At most [MAX_TITLE] characters. */
    val title: String = "",
    val sport: String = "",
    val trick: String = "",
    val context: String? = null,
    val modifiers: List<String> = emptyList(),
    /** True for a withdrawal: the receiver deletes its copy of [id]. */
    val deleted: Boolean = false,
) {

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank()) { "a tutorial link has an id" }
        add(listOf("d", id))
        if (deleted) {
            add(listOf(DELETED, "1"))
        } else {
            require(url.isNotBlank()) { "a tutorial link has a url" }
            require(sport.isNotBlank() && trick.isNotBlank()) { "a tutorial link names a sport and a trick" }
            add(listOf("url", url))
            add(listOf("title", tidyTitle(title)))
            add(listOf("sport", sport))
            add(listOf("trick", trick))
            context?.let { add(listOf("context", it)) }
            modifiers.forEach { add(listOf(MODIFIER, it)) }
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to a friend. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** Kind 30593. The number is [SkativeKinds.TUTORIAL_LINK]'s. */
        const val KIND: Int = SkativeKinds.TUTORIAL_LINK

        /** The tag naming one modifier, as on a claim and a suggestion. */
        const val MODIFIER: String = TrickSuggestion.MODIFIER

        const val DELETED: String = "deleted"

        /** The longest title, in characters (code points), cut on parse. */
        const val MAX_TITLE: Int = 120

        /** The longest URL accepted off the wire; a canonical one is about 130. */
        const val MAX_URL: Int = 200

        fun withdrawal(id: String): TutorialLink = TutorialLink(id = id, deleted = true)

        /**
         * Control characters and every kind of space become one space, runs of
         * whitespace collapse, the ends are trimmed, and the rest is cut to
         * [MAX_TITLE] code points: a title is a stranger's text drawn in a list.
         *
         * Format characters (Unicode Cf) are dropped: bidi overrides and
         * isolates, zero-width characters (the joiner too, so an emoji
         * sequence falls apart into its parts), soft hyphens and the byte
         * order mark have no business in a title and can make one read as
         * something it is not.
         */
        fun tidyTitle(title: String): String {
            val out = StringBuilder(title.length)
            title.codePoints().forEach { cp ->
                when {
                    Character.getType(cp) == Character.FORMAT.toInt() -> Unit
                    Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp) -> out.append(' ')
                    else -> out.appendCodePoint(cp)
                }
            }
            val tidy = out.toString().replace(Regex(" {2,}"), " ").trim()
            return if (tidy.codePointCount(0, tidy.length) <= MAX_TITLE) tidy
            else tidy.substring(0, tidy.offsetByCodePoints(0, MAX_TITLE)).trimEnd()
        }

        /**
         * Whether the parts of a saved link are fit to send: the bounds [parse]
         * holds a received one to, for a row that came from somewhere other
         * than this phone's own save sheet (a backup file, say).
         */
        fun fitsWire(id: String, sport: String, trickId: String, contextId: String, modifierIds: List<String>): Boolean =
            sport.isNotEmpty() && trickId.isNotEmpty() && id.isNotEmpty() &&
                modifierIds.size <= TrickSuggestion.MAX_MODIFIERS &&
                (listOf(id, sport, trickId) + listOf(contextId) + modifierIds).all(TrickSuggestion::sane)

        /** Returns null for anything that is not a well-formed share or withdrawal. Never throws. */
        fun parse(event: NostrEvent): TutorialLink? =
            if (event.kind != KIND) null else parseTags(event.tags)

        fun parse(rumor: UnsignedEvent): TutorialLink? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags)

        private fun parseTags(tags: List<List<String>>): TutorialLink? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")
            if (id == null || !TrickSuggestion.sane(id)) {
                null
            } else if (first(DELETED) == "1") {
                withdrawal(id)
            } else {
                val url = first("url")
                val sport = first("sport")
                val trick = first("trick")
                val context = first("context")
                val modifiers = tags.filter { it.size >= 2 && it[0] == MODIFIER && it[1].isNotEmpty() }.map { it[1] }
                val parts = listOfNotNull(sport, trick, context) + modifiers
                if (url == null || sport == null || trick == null || url.length > MAX_URL) {
                    null
                } else if (modifiers.size > TrickSuggestion.MAX_MODIFIERS || !parts.all(TrickSuggestion::sane)) {
                    null
                } else {
                    TutorialLink(
                        id = id,
                        url = url,
                        title = tidyTitle(tags.firstOrNull { it.size >= 2 && it[0] == "title" }?.get(1).orEmpty()),
                        sport = sport,
                        trick = trick,
                        context = context,
                        modifiers = modifiers,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
