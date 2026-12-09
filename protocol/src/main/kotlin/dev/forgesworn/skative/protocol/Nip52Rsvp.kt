package dev.forgesworn.skative.protocol

/** Whether the rider is coming. NIP-52's `status` tag, a closed set. */
enum class RsvpStatus(val tagValue: String) {
    ACCEPTED("accepted"),
    DECLINED("declined"),
    TENTATIVE("tentative"),
    ;

    companion object {
        fun fromTag(value: String?): RsvpStatus? = entries.firstOrNull { it.tagValue == value }
    }
}

/** Whether the rider's calendar is blocked out for it. NIP-52's `fb` tag. */
enum class RsvpFreeBusy(val tagValue: String) {
    FREE("free"),
    BUSY("busy"),
    ;

    companion object {
        fun fromTag(value: String?): RsvpFreeBusy? = entries.firstOrNull { it.tagValue == value }
    }
}

/**
 * An answer to a [SkativeEvent]: NIP-52 kind 31925.
 *
 * The `d` tag defaults to the event's own coordinate rather than a fresh UUID.
 * Addressable semantics then give one answer per rider per event, so a rider
 * who accepts and later declines *replaces* their answer instead of publishing
 * two contradictory ones -- which is what a head count needs. The NIP allows
 * any identifier, so a client that generated a UUID still parses here.
 *
 * [parse] never throws: RSVPs arrive from strangers.
 */
data class SkativeRsvp(
    /** The `a` tag: the `31922:<pubkey>:<d>` coordinate being answered. */
    val eventAddress: String,
    /** The `d` tag. One answer per rider per event unless a caller overrides it. */
    val id: String = eventAddress,
    val status: RsvpStatus,
    /**
     * The `fb` tag. NIP-52 says it must be omitted when the answer is
     * `declined`, so the builder drops it and the parser ignores it there --
     * somebody who is not coming has said nothing about their afternoon.
     */
    val freeBusy: RsvpFreeBusy? = null,
    /** The `p` tag: whoever published the event, so they can find the answers. */
    val hostPubkey: String? = null,
    /** The `e` tag: the id of the exact revision being answered, if it matters. */
    val eventId: String? = null,
    /** Relay hint, shared by the `a` and `e` tags. */
    val relayHint: String? = null,
    /** Free text, which is the event content. */
    val note: String = "",
) {

    /** The addressable coordinate `31925:<pubkey>:<d>`. */
    fun address(pubkey: String): String = "$KIND:${pubkey.normaliseHex()}:$id"

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    fun toTags(): List<List<String>> = buildList {
        val hint = relayHint?.takeIf { it.isNotBlank() }
        add(listOfNotNull("a", eventAddress, hint))
        eventId?.takeIf { it.isNotBlank() }?.let { add(listOfNotNull("e", it, hint)) }
        add(listOf("d", id))
        add(listOf("status", status.tagValue))
        if (status != RsvpStatus.DECLINED) freeBusy?.let { add(listOf("fb", it.tagValue)) }
        hostPubkey?.takeIf { it.isNotBlank() }?.let { add(listOf("p", it)) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    companion object {
        /** NIP-52 calendar event RSVP, from [SkativeKinds]. */
        const val KIND: Int = SkativeKinds.RSVP

        fun parse(event: NostrEvent): SkativeRsvp? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parse(rumor: UnsignedEvent): SkativeRsvp? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /**
         * Never throws. Returns null without the three things that make an
         * answer an answer: which event, which slot, and what the answer is.
         */
        fun parseTags(tags: List<List<String>>, content: String): SkativeRsvp? = try {
            fun tag(name: String): List<String>? = tags.firstOrNull { it.size >= 2 && it[0] == name && it[1].isNotEmpty() }
            fun first(name: String): String? = tag(name)?.get(1)

            val aTag = tags.firstOrNull { it.size >= 2 && it[0] == "a" && SkativeEvent.parseAddress(it[1]) != null }
            val id = first("d")
            val status = RsvpStatus.fromTag(first("status"))

            if (aTag == null || id == null || status == null) {
                null
            } else {
                val eTag = tag("e")
                SkativeRsvp(
                    eventAddress = aTag[1],
                    id = id,
                    status = status,
                    freeBusy = if (status == RsvpStatus.DECLINED) null else RsvpFreeBusy.fromTag(first("fb")),
                    hostPubkey = first("p"),
                    eventId = eTag?.get(1),
                    relayHint = (aTag.getOrNull(2) ?: eTag?.getOrNull(2))?.takeIf { it.isNotEmpty() },
                    note = content,
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
