package dev.forgesworn.skative.protocol

/**
 * A tutorial video a rider uploaded against a trick variant and shared with
 * their Kin and Kith: kind 30596 (§29a, §35 session 14).
 *
 * Gift-wrapped (NIP-59), one wrap per friend, and published nowhere in the
 * clear, like [TutorialLink]. The video is encrypted with [ClipCrypto] and
 * uploaded to Blossom the way a Friends clip is; the content is the
 * [ClipCrypto.ClipKey] JSON a friend needs to fetch and open it. The `d` tag
 * is the uploader's own row id, so sending the same `d` again updates the
 * receiver's copy; the same kind with `["deleted", "1"]` withdraws it, and
 * carries nothing else.
 *
 * The tutorial's address, `30596:<author>:<d>`, is its only key: edits,
 * withdrawals, reports and "worked for me" all name it. The blob hash is
 * never the key.
 *
 * One variant per tutorial, named the way a claim names it: sport, trick, an
 * optional context, and `m` tags for the modifiers.
 *
 * Nothing here is trusted for being well formed. The receiving app still
 * checks the sender is a friend and fetches the blob by [blobHash].
 */
data class TutorialVideo(
    val id: String,
    /** At most [TutorialLink.MAX_TITLE] characters, tidied. Blank for a withdrawal. */
    val title: String = "",
    val sport: String = "",
    val trick: String = "",
    val context: String? = null,
    val modifiers: List<String> = emptyList(),
    /** The https Blossom URL of the encrypted blob. Blank for a withdrawal. */
    val url: String = "",
    /** The key material; its [ClipCrypto.ClipKey.blobHash] is the `x` tag. Null for a withdrawal. */
    val key: ClipCrypto.ClipKey? = null,
    /** Whole seconds, 1 to [MAX_SECONDS]. */
    val durationSeconds: Int = 0,
    /** The video's size in pixels, both or neither. */
    val width: Int? = null,
    val height: Int? = null,
    /** The uploader's own "not for under-18s". */
    val contentWarningU18: Boolean = false,
    /** True for a withdrawal: the receiver deletes its copy of [id]. */
    val deleted: Boolean = false,
) {

    /** The sha256 of the encrypted blob, in lower-case hex. Blank for a withdrawal. */
    val blobHash: String get() = key?.blobHash.orEmpty()

    /** The tutorial's address, given the uploader's pubkey. */
    fun address(authorPubkey: String): String = TutorialWorked.address(authorPubkey, id)

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank()) { "a tutorial video has an id" }
        add(listOf("d", id))
        if (deleted) {
            add(listOf(TutorialLink.DELETED, "1"))
        } else {
            val clipKey = requireNotNull(key) { "a tutorial video carries its key" }
            require(url.isNotBlank()) { "a tutorial video has a url" }
            require(sport.isNotBlank() && trick.isNotBlank()) { "a tutorial video names a sport and a trick" }
            require(durationSeconds in 1..MAX_SECONDS) { "a tutorial video runs 1 to $MAX_SECONDS seconds" }
            require((width == null) == (height == null)) { "a tutorial video has both dimensions or neither" }
            val tidy = TutorialLink.tidyTitle(title)
            require(tidy.isNotEmpty()) { "a tutorial video has a title" }
            add(listOf("title", tidy))
            add(listOf("sport", sport))
            add(listOf("trick", trick))
            context?.let { add(listOf("context", it)) }
            modifiers.forEach { add(listOf(MODIFIER, it)) }
            add(listOf("url", url))
            add(listOf("x", clipKey.blobHash))
            add(listOf("duration", durationSeconds.toString()))
            if (width != null && height != null) add(listOf("dim", "${width}x$height"))
            if (contentWarningU18) add(listOf(SkativeClaim.CONTENT_WARNING_TAG, SkativeClaim.CONTENT_WARNING_U18))
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to a friend. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(
            kind = KIND,
            createdAt = createdAt,
            tags = toTags(),
            content = if (deleted) "" else key?.toJson()?.toString().orEmpty(),
        )

    companion object {
        /** Kind 30596. The number is [SkativeKinds.TUTORIAL_VIDEO]'s. */
        const val KIND: Int = SkativeKinds.TUTORIAL_VIDEO

        /** The tag naming one modifier, as on a claim and a suggestion. */
        const val MODIFIER: String = TrickSuggestion.MODIFIER

        /** The longest tutorial, in seconds (§29a: three minutes). */
        const val MAX_SECONDS: Int = 180

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
        private val DIM = Regex("^([0-9]{1,5})x([0-9]{1,5})$")

        fun withdrawal(id: String): TutorialVideo = TutorialVideo(id = id, deleted = true)

        /** Returns null for anything that is not a well-formed share or withdrawal. Never throws. */
        fun parse(event: NostrEvent): TutorialVideo? =
            if (event.kind != KIND) null else parseParts(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): TutorialVideo? =
            if (rumor.kind != KIND) null else parseParts(rumor.tags, rumor.content)

        private fun parseParts(tags: List<List<String>>, content: String): TutorialVideo? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")
            if (id == null || !TrickSuggestion.sane(id)) {
                null
            } else if (first(TutorialLink.DELETED) == "1") {
                withdrawal(id)
            } else {
                val url = first("url")
                val x = first("x")
                val sport = first("sport")
                val trick = first("trick")
                val context = first("context")
                val modifiers = tags.filter { it.size >= 2 && it[0] == MODIFIER && it[1].isNotEmpty() }.map { it[1] }
                val parts = listOfNotNull(sport, trick, context) + modifiers
                val seconds = first("duration")?.takeIf { it.length <= 4 }?.toIntOrNull()
                val title = TutorialLink.tidyTitle(first("title").orEmpty())
                val clipKey = ClipCrypto.ClipKey.parse(content)
                if (url == null || sport == null || trick == null || x == null || seconds == null) {
                    null
                } else if (!url.startsWith("https://", ignoreCase = true) || url.length > TutorialLink.MAX_URL) {
                    null
                } else if (!HEX64.matches(x) || clipKey == null || clipKey.blobHash != x.normaliseHex()) {
                    null
                } else if (seconds !in 1..MAX_SECONDS || title.isEmpty()) {
                    null
                } else if (modifiers.size > TrickSuggestion.MAX_MODIFIERS || !parts.all(TrickSuggestion::sane)) {
                    null
                } else {
                    val dim = first("dim")?.let { DIM.matchEntire(it) }
                        ?.destructured?.let { (w, h) -> w.toInt() to h.toInt() }
                        ?.takeIf { (w, h) -> w > 0 && h > 0 }
                    TutorialVideo(
                        id = id,
                        title = title,
                        sport = sport,
                        trick = trick,
                        context = context,
                        modifiers = modifiers,
                        url = url,
                        key = clipKey,
                        durationSeconds = seconds,
                        width = dim?.first,
                        height = dim?.second,
                        contentWarningU18 = SkativeClaim.hasU18Warning(tags),
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
