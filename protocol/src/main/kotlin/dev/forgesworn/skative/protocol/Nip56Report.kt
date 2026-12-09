package dev.forgesworn.skative.protocol

/**
 * How serious a reported thing is, which is what decides how a viewer's own
 * settings treat it (report abuse v1a, decision 5). A is the worst.
 */
enum class ReportTier {
    /** Never OK: illegal content, malware. */
    A,

    /** Harmful: sexual content, bullying, violence. */
    B,

    /** Unpleasant: offensive language, spam, pretending, anything else. */
    C,
}

/**
 * The report types: NIP-56's seven, in the NIP's own order and spelling, then
 * Skative's two (report abuse v1a, decision 5).
 *
 * [tagValue] is the type's own stable name -- what the app stores and what
 * [fromTag] reads. [nipValue] is what goes in the NIP-56 `report` slot of the
 * `e`/`a`/`p` tags, which is the same for the NIP's seven and `other` for a
 * Skative type. A Skative type is told apart by [label], the value of a NIP-32
 * `["l", <label>, "skative-type"]` tag beside it, so a reader that has never
 * heard of it still reads a report of type `other`. [tier] is how seriously
 * the filter takes it.
 */
enum class ReportType(
    val tagValue: String,
    val tier: ReportTier,
    val label: String? = null,
) {
    /** Depictions of nudity, porn and the like. */
    NUDITY("nudity", ReportTier.B),

    /** Virus, trojan, spyware, ransomware, and the rest. */
    MALWARE("malware", ReportTier.A),

    /** Profanity, hateful speech. */
    PROFANITY("profanity", ReportTier.C),

    /** Something that may be illegal in some jurisdiction. */
    ILLEGAL("illegal", ReportTier.A),

    SPAM("spam", ReportTier.C),

    /** Somebody pretending to be somebody else. Only meaningful about a profile. */
    IMPERSONATION("impersonation", ReportTier.C),

    /** Anything that fits none of the above. */
    OTHER("other", ReportTier.C),

    /** Picking on, threatening or humiliating someone. A Skative type: wire `other` plus a label. */
    HARASSMENT("harassment", ReportTier.B, label = "harassment"),

    /** Gore, injuries shown for shock, or self-harm. A Skative type: wire `other` plus a label. */
    VIOLENCE("violence", ReportTier.B, label = "violence"),
    ;

    /** What goes in the NIP-56 type slot: [tagValue], or `other` for a type that is carried by a [label]. */
    val nipValue: String get() = if (label == null) tagValue else OTHER.tagValue

    /** The NIP-32 label tags that carry this type, empty for a plain NIP-56 type. */
    fun labelTags(): List<List<String>> =
        label?.let { listOf(listOf("L", LABEL_NAMESPACE), listOf("l", it, LABEL_NAMESPACE)) }.orEmpty()

    companion object {
        /** The NIP-32 namespace of a Skative report type. */
        const val LABEL_NAMESPACE: String = "skative-type"

        /** The type [tagValue] names, as stored: any of the nine. */
        fun fromTag(value: String?): ReportType? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }

        /** The NIP-56 type in a `report` slot: only the NIP's seven, so `harassment` there is not a type. */
        fun fromNip(value: String?): ReportType? =
            entries.firstOrNull { it.label == null && it.tagValue.equals(value, ignoreCase = true) }

        /** The Skative type a label value names, if any. */
        fun fromLabel(value: String?): ReportType? =
            entries.firstOrNull { it.label != null && it.label.equals(value, ignoreCase = true) }

        /**
         * A type off the wire: a known `skative-type` label wins; failing that
         * the NIP type; failing that [OTHER].
         */
        fun fromWire(nipValue: String?, labelValue: String?): ReportType =
            fromLabel(labelValue) ?: fromNip(nipValue) ?: OTHER

        /** The value of a `["l", <label>, "skative-type"]` tag among [tags], if there is one. */
        fun labelIn(tags: List<List<String>>): String? =
            tags.firstOrNull { it.size >= 3 && it[0] == "l" && it[2] == LABEL_NAMESPACE }?.get(1)
    }
}

/**
 * A NIP-56 report: kind 1984, "this is objectionable".
 *
 * The other half of the rider's own moderation of the open feed (decisions
 * v0.2 §14, alongside [Nip51MuteList]). A report is a statement, not an
 * enforcement: nothing in Skative acts on one automatically, and NIP-56 is
 * explicit that relays should not either. What it buys is the ability to see
 * that people you trust have objected to an account before it reaches you.
 *
 * [pubkey] is required -- NIP-56 says a report MUST name the pubkey being
 * reported, even when the thing complained about is one event. [eventId] names
 * that event when there is one.
 */
data class Nip56Report(
    /** The `p` tag: whose account is being reported. */
    val pubkey: String,
    /** The `e` tag: the specific event, when the report is about one. */
    val eventId: String? = null,
    val type: ReportType,
    /** The optional explanation, which is the event content. */
    val note: String = "",
    /**
     * The `a` tag: the claim's `30580:<pubkey>:<d>` address, when the item has
     * one (report abuse v1a, decision 4). Beside [eventId], not instead of it.
     */
    val address: String? = null,
) {

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    /**
     * NIP-56 puts the report type as the third entry of the tag naming the
     * thing being reported. Skative puts it on both `e` and `p` when both are
     * present: the NIP's note example leaves `p` bare, but a moderation query
     * that asks a relay for `#p` alone then gets back a report it cannot read
     * the type of without fetching the whole event.
     *
     * A Skative type ([ReportType.label]) goes out as NIP type `other` with
     * the NIP-32 `L`/`l` labels beside: an older Skative or any other client
     * reads a report of `other`, which is still a report.
     */
    fun toTags(): List<List<String>> = buildList {
        eventId?.let { add(listOf("e", it.normaliseHex(), type.nipValue)) }
        address?.let {
            val canonical = requireNotNull(SkativeClaim.normaliseAddress(it)) { "a must be kind:pubkey:d, got '$it'" }
            add(listOf("a", canonical, type.nipValue))
        }
        add(listOf("p", pubkey.normaliseHex(), type.nipValue))
        addAll(type.labelTags())
        add(listOf("client", SkativeClaim.CLIENT))
    }

    companion object {
        /** NIP-56's report kind. Not a Skative kind, so not in [SkativeKinds]. */
        const val KIND: Int = 1984

        /**
         * Returns null for anything that is not a report about somebody.
         * Never throws.
         *
         * A missing or unrecognised type reads as [ReportType.OTHER] rather
         * than failing: a report in a newer client's vocabulary still means
         * somebody objected, and losing it loses that signal entirely.
         */
        fun parse(event: NostrEvent): Nip56Report? = try {
            if (event.kind != KIND) {
                null
            } else {
                val p = event.tags.firstOrNull { it.size >= 2 && it[0] == "p" && it[1].isNotEmpty() }
                val e = event.tags.firstOrNull { it.size >= 2 && it[0] == "e" && it[1].isNotEmpty() }
                // A malformed address is dropped rather than failing the report: it still names the author.
                val a = event.tags.firstOrNull { it.size >= 2 && it[0] == "a" && SkativeClaim.normaliseAddress(it[1]) != null }
                if (p == null) {
                    null
                } else {
                    Nip56Report(
                        pubkey = p[1].normaliseHex(),
                        eventId = e?.get(1)?.normaliseHex(),
                        // The tag naming the reported thing carries the type,
                        // so an `e` tag's type beats the `a` tag's, which beats the `p` tag's.
                        // A known `skative-type` label beats all of them.
                        type = ReportType.fromWire(
                            nipValue = listOf(e, a, p).firstNotNullOfOrNull { tag ->
                                tag?.getOrNull(2)?.takeIf { ReportType.fromNip(it) != null }
                            },
                            labelValue = ReportType.labelIn(event.tags),
                        ),
                        note = event.content,
                        address = a?.get(1)?.let { SkativeClaim.normaliseAddress(it) },
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
