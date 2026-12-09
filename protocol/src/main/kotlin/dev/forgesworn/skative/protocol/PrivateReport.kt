package dev.forgesworn.skative.protocol

/**
 * A private abuse report: kind 30594 (report abuse v1a, §35 session 13).
 *
 * The report for an item that is not public, or from a reporter who may not
 * publish: gift-wrapped (NIP-59) to the item's author alone and published
 * nowhere in the clear. Who sent it decides how it counts, so it is accepted
 * from anyone; the receiver drops it unless [authorPubkey] is themselves.
 *
 * [id] is the reporter's own local UUID, the `d` tag, stable across edits and
 * the withdraw: the newest rumor per (sender, id) wins. A withdrawal is the
 * same report with [withdrawn] set, not a NIP-09.
 *
 * The item is named by [address] (a claim's `30580:pk:d`) when it has one and
 * by [eventId] otherwise: exactly one of the two.
 */
data class PrivateReport(
    val id: String,
    /** The `p` tag: the item's author, who the report is for. */
    val authorPubkey: String,
    val address: String? = null,
    val eventId: String? = null,
    val type: ReportType,
    /** The `status` tag: `withdrawn` takes the report back. */
    val withdrawn: Boolean = false,
    /** The reporter's note, at most [MAX_NOTE] characters; longer is cut. */
    val note: String = "",
) {

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank() && id.length <= MAX_ID) { "a report has an id" }
        require(PUBKEY_HEX.matches(authorPubkey)) { "p must be a 32-byte pubkey in hex, got '$authorPubkey'" }
        require((address == null) != (eventId == null)) { "a report names the item by an address or an event id, not both or neither" }
        add(listOf("d", id))
        add(listOf("p", authorPubkey.normaliseHex()))
        address?.let {
            add(listOf("a", requireNotNull(SkativeClaim.normaliseAddress(it)) { "a must be kind:pubkey:d, got '$it'" }))
        }
        eventId?.let {
            require(PUBKEY_HEX.matches(it)) { "e must be an event id in hex, got '$it'" }
            add(listOf("e", it.normaliseHex()))
        }
        add(listOf("report", type.nipValue))
        addAll(type.labelTags())
        add(listOf("status", if (withdrawn) WITHDRAWN else ACTIVE))
    }

    /** The rumor to gift-wrap to the author. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = cutNote(note))

    companion object {
        /** Kind 30594. The number is [SkativeKinds.PRIVATE_REPORT]'s. */
        const val KIND: Int = SkativeKinds.PRIVATE_REPORT

        const val ACTIVE: String = "active"
        const val WITHDRAWN: String = "withdrawn"

        /** The longest note, in characters (code points, so an emoji is one). */
        const val MAX_NOTE: Int = 280

        /** The longest report id accepted off the wire. */
        const val MAX_ID: Int = 128

        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        internal fun cutNote(note: String): String =
            if (note.codePointCount(0, note.length) <= MAX_NOTE) note
            else note.substring(0, note.offsetByCodePoints(0, MAX_NOTE))

        /** Returns null for anything that is not a well-formed private report. Never throws. */
        fun parse(rumor: UnsignedEvent): PrivateReport? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        fun parse(event: NostrEvent): PrivateReport? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        private fun parseTags(tags: List<List<String>>, content: String): PrivateReport? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")?.takeIf { it.length <= MAX_ID }
            val author = first("p")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            val address = first("a")?.let { SkativeClaim.normaliseAddress(it) }
            val eventId = first("e")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            if (id == null || author == null || (address == null && eventId == null)) {
                null
            } else {
                PrivateReport(
                    id = id,
                    authorPubkey = author,
                    // The address is the item key wherever there is one; an `e` beside it is ignored.
                    address = address,
                    eventId = if (address == null) eventId else null,
                    type = ReportType.fromWire(first("report"), ReportType.labelIn(tags)),
                    // Only an exact `withdrawn` takes a report back: an unknown status is not a retraction.
                    withdrawn = first("status")?.equals(WITHDRAWN, ignoreCase = true) == true,
                    note = cutNote(content),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * "Ask for a second look": kind 30595 (report abuse v1a).
 *
 * The reported rider asking a reporter to look again, gift-wrapped to the
 * reporter alone. It names the item by [address] or [eventId] (exactly one)
 * and carries [id], the reporter's report id when the sender knows it, else
 * the item key. The receiver drops it unless it matches a report in their own
 * `my_reports`.
 */
data class SecondLook(
    /** The `d` tag: the report id if known, else the item key. */
    val id: String,
    val address: String? = null,
    val eventId: String? = null,
    /** An optional short message, at most [MAX_MESSAGE] characters; longer is cut. */
    val message: String = "",
) {

    fun toTags(): List<List<String>> = buildList {
        require(id.isNotBlank() && id.length <= MAX_ID) { "a second look has an id" }
        require((address == null) != (eventId == null)) { "a second look names the item by an address or an event id, not both or neither" }
        add(listOf("d", id))
        address?.let {
            add(listOf("a", requireNotNull(SkativeClaim.normaliseAddress(it)) { "a must be kind:pubkey:d, got '$it'" }))
        }
        eventId?.let {
            require(PUBKEY_HEX.matches(it)) { "e must be an event id in hex, got '$it'" }
            add(listOf("e", it.normaliseHex()))
        }
    }

    /** The rumor to gift-wrap to the reporter. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = cutMessage(message))

    companion object {
        /** Kind 30595. The number is [SkativeKinds.SECOND_LOOK]'s. */
        const val KIND: Int = SkativeKinds.SECOND_LOOK

        /** The longest message, in characters (code points). */
        const val MAX_MESSAGE: Int = 280

        /** The longest id accepted off the wire: an item key (an address) is longer than a UUID. */
        const val MAX_ID: Int = 256

        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        internal fun cutMessage(message: String): String =
            if (message.codePointCount(0, message.length) <= MAX_MESSAGE) message
            else message.substring(0, message.offsetByCodePoints(0, MAX_MESSAGE))

        /** Returns null for anything that is not a well-formed second look. Never throws. */
        fun parse(rumor: UnsignedEvent): SecondLook? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        fun parse(event: NostrEvent): SecondLook? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        private fun parseTags(tags: List<List<String>>, content: String): SecondLook? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val id = first("d")?.takeIf { it.length <= MAX_ID }
            val address = first("a")?.let { SkativeClaim.normaliseAddress(it) }
            val eventId = first("e")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            if (id == null || (address == null && eventId == null)) {
                null
            } else {
                SecondLook(
                    id = id,
                    address = address,
                    eventId = if (address == null) eventId else null,
                    message = cutMessage(content),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
