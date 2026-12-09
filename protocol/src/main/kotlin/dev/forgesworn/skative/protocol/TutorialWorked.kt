package dev.forgesworn.skative.protocol

/**
 * "It worked for me": a rider's mark on an uploaded tutorial, kind 30597
 * (§29b, §35 session 14).
 *
 * Gift-wrapped to the tutorial's author alone and published nowhere in the
 * clear, so the mark never shows the author's tutorial to anyone the author
 * did not choose. The marker is whoever sent the wrap; the rumor names the
 * tutorial by its address, `30596:<author>:<d>` (a [TutorialVideo]'s).
 *
 * One mark per rider per tutorial, because the `d` tag is the address and the
 * newer `created_at` wins. The same kind with `["deleted", "1"]` takes the
 * mark back, and carries nothing else.
 */
data class TutorialWorked(
    /** The tutorial author's pubkey, lower-case hex. */
    val authorPubkey: String,
    /** The tutorial's `d` tag. */
    val tutorialId: String,
    /** True for a withdrawal: the author drops this rider's mark. */
    val deleted: Boolean = false,
) {

    /** The address of the tutorial marked. */
    val address: String get() = address(authorPubkey, tutorialId)

    fun toTags(): List<List<String>> = buildList {
        require(HEX64.matches(authorPubkey)) { "a worked-for-me mark names the author's pubkey" }
        require(tutorialId.isNotBlank()) { "a worked-for-me mark names a tutorial" }
        add(listOf("d", address))
        if (deleted) {
            add(listOf(TutorialLink.DELETED, "1"))
        } else {
            add(listOf("a", address))
            add(listOf("p", authorPubkey.normaliseHex()))
        }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the author. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** Kind 30597. The number is [SkativeKinds.TUTORIAL_WORKED]'s. */
        const val KIND: Int = SkativeKinds.TUTORIAL_WORKED

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        fun withdrawal(authorPubkey: String, tutorialId: String): TutorialWorked =
            TutorialWorked(authorPubkey, tutorialId, deleted = true)

        /** `30596:<author>:<d>`, the author's pubkey in lower case. */
        fun address(authorPubkey: String, tutorialId: String): String =
            "${TutorialVideo.KIND}:${authorPubkey.normaliseHex()}:$tutorialId"

        /**
         * Splits a tutorial address into the author's pubkey and the `d` tag,
         * or null when it is not a well-formed `30596:<author>:<d>`.
         */
        fun parseAddress(address: String): Pair<String, String>? {
            val (kind, pubkey, d) = SkativeClaim.parseAddress(address) ?: return null
            return if (kind == TutorialVideo.KIND && d.isNotEmpty() && TrickSuggestion.sane(d)) pubkey to d else null
        }

        /** Returns null for anything that is not a well-formed mark or withdrawal. Never throws. */
        fun parse(event: NostrEvent): TutorialWorked? =
            if (event.kind != KIND) null else parseTags(event.tags)

        fun parse(rumor: UnsignedEvent): TutorialWorked? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags)

        private fun parseTags(tags: List<List<String>>): TutorialWorked? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val (author, id) = first("d")?.let(::parseAddress) ?: return null
            if (first(TutorialLink.DELETED) == "1") {
                withdrawal(author, id)
            } else {
                // The d, the a and the p must all name the same tutorial and author.
                val a = first("a")?.let(::parseAddress)
                val p = first("p")
                if (a != (author to id) || p == null || !HEX64.matches(p) || p.normaliseHex() != author) {
                    null
                } else {
                    TutorialWorked(author, id)
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
