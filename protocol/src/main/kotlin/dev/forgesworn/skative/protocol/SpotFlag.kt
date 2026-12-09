package dev.forgesworn.skative.protocol

/** Why somebody flagged a spot. Exactly the five reasons of decisions v0.2 §12. */
enum class SpotFlagReason(val tagValue: String) {
    /** Gone: fenced off, demolished, built on. */
    CLOSED("closed"),

    /** Still there, but the record no longer describes it. */
    OUTDATED("outdated"),

    /** The pin is in the wrong place. */
    WRONG_LOCATION("wrong-location"),

    /** Nobody can tell what it is like from what is here. */
    NEEDS_PHOTOS("needs-photos"),

    /** The same spot is in the directory twice. */
    DUPLICATE("duplicate"),
    ;

    companion object {
        fun fromTag(value: String?): SpotFlagReason? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }
    }
}

/**
 * A flag on a spot: a NIP-32 label, kind 1985, in the `skative-spot`
 * namespace (decisions v0.2 §12).
 *
 * A flag never edits the record. It marks it for whoever will: the Spots
 * screen lists flagged spots so somebody who is standing there can fix it.
 * That separation is deliberate — a stranger saying "this is closed" should
 * not silently rewrite a park's opening hours, and a rider looking at a
 * disputed spot should see both the record and the doubt.
 *
 * [parse] never throws and refuses anything that is not a Skative spot flag:
 * a label in another namespace, an unknown reason, or an `a` tag naming
 * something that is not a kind 30581.
 */
data class SpotFlag(
    /** The `a` tag: `30581:<pubkey>:<spot id>`. */
    val spotAddress: String,
    val reason: SpotFlagReason,
    /** The optional note, which is the event content. */
    val note: String = "",
    /**
     * The flagged spot's geohash, repeated at precisions 8, 6 and 4 like the
     * record's own.
     *
     * Not in the §12 tag list, and not load-bearing: without it a flag is
     * still a valid flag. It is here because the Spots screen subscribes to a
     * region by `#g` prefix, and a flag with no `g` tag can only be found by
     * asking for one spot at a time -- which means the "flagged near you"
     * section could only ever show spots the rider already had.
     */
    val geohash: String? = null,
) {

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    fun toTags(): List<List<String>> = buildList {
        add(listOf("L", NAMESPACE))
        add(listOf("l", reason.tagValue, NAMESPACE))
        add(listOf("a", spotAddress))
        SkativeSpot.geohashTags(geohash).forEach { add(listOf("g", it)) }
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The spot id this flag is about, if the address names one. */
    fun spotId(): String? = SkativeSpot.parseAddress(spotAddress)?.third

    companion object {
        const val KIND: Int = SkativeKinds.SPOT_FLAG

        /** The NIP-32 label namespace. */
        const val NAMESPACE: String = "skative-spot"

        fun parse(event: NostrEvent): SpotFlag? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        fun parseTags(tags: List<List<String>>, content: String): SpotFlag? = try {
            // NIP-32: ["l", <value>, <namespace>]. The namespace is what makes
            // this ours; a label from another app that happens to say "closed"
            // is not a Skative flag.
            val label = tags.firstOrNull { it.size >= 3 && it[0] == "l" && it[2] == NAMESPACE }
            val reason = SpotFlagReason.fromTag(label?.get(1))
            val address = tags.firstOrNull { it.size >= 2 && it[0] == "a" }?.get(1)
            val addressed = address?.let { SkativeSpot.parseAddress(it) }
            if (reason == null || address == null || addressed?.first != SkativeSpot.KIND) {
                null
            } else {
                SpotFlag(
                    spotAddress = address,
                    reason = reason,
                    note = content,
                    geohash = tags.filter { it.size >= 2 && it[0] == "g" }
                        .mapNotNull { SkativeSpot.normaliseGeohash(it[1]) }
                        .maxByOrNull { it.length },
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * An owner answering a flag (decisions v0.2 §12).
 *
 * A kind 1985 that carries an `e` tag to the flag's event id and its words in
 * the content, rather than a label of its own. That shape is deliberate: the
 * reply is *about* the flag, and giving it an `l` value would make it a second
 * flag on the spot -- so a park owner explaining that the gate code changed
 * would appear on every reader's screen as another complaint.
 *
 * Anybody can publish one. Whether it is shown as the owner's word is the
 * reader's decision, taken from [OwnershipVerifier]'s findings and not from
 * anything in this event.
 */
data class SpotFlagReply(
    /** The flag's event id. */
    val flagEventId: String,
    /** The spot the flag was about, so a reader can file the reply without the flag. */
    val spotAddress: String,
    /** The words, which are the event content. */
    val note: String,
) {

    fun toTags(): List<List<String>> = buildList {
        add(listOf("e", flagEventId, "", REPLY_MARKER))
        add(listOf("a", spotAddress))
        add(listOf("L", SpotFlag.NAMESPACE))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = SpotFlag.KIND, createdAt = createdAt, tags = toTags(), content = note)

    fun spotId(): String? = SkativeSpot.parseAddress(spotAddress)?.third

    companion object {
        /** NIP-10's marker, so a generic client threads it under the flag. */
        const val REPLY_MARKER: String = "reply"

        private val EVENT_ID = Regex("^[0-9a-f]{64}$")

        fun parse(event: NostrEvent): SpotFlagReply? =
            if (event.kind != SpotFlag.KIND) null else parseTags(event.tags, event.content)

        /** Never throws. Null for anything that is not a reply with something to say. */
        fun parseTags(tags: List<List<String>>, content: String): SpotFlagReply? = try {
            val flagId = tags.firstOrNull { it.size >= 2 && it[0] == "e" }?.get(1)?.lowercase()
            val note = content.trim()
            when {
                flagId == null || !EVENT_ID.matches(flagId) -> null
                note.isEmpty() -> null
                else -> SpotFlagReply(
                    flagEventId = flagId,
                    spotAddress = tags.firstOrNull { it.size >= 2 && it[0] == "a" }?.get(1).orEmpty(),
                    note = note,
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
