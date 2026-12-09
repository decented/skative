package dev.forgesworn.skative.protocol

/**
 * One variant in a bag snapshot (decisions v0.2 §19a): a trick, its context
 * and its modifiers, and whether the rider has it in the bag or has only
 * landed it.
 *
 * On the wire it is one tag, `["v", trick, context, "bag"|"landed", m1, m2, …]`:
 * the tier before the modifiers, and the modifiers as one element each,
 * sorted, rather than joined -- the one-value-per-modifier style a claim's
 * and a suggestion's `m` tags use, held to the same bounds
 * ([TrickSuggestion.sane], [TrickSuggestion.MAX_MODIFIERS]). The context may
 * be empty, as a claim's may be absent.
 */
data class BagVariant(
    val trick: String,
    val context: String,
    val inTheBag: Boolean,
    val modifiers: List<String> = emptyList(),
) {
    /** The variant without its tier, for telling two entries apart. */
    internal val identity: Triple<String, String, List<String>> get() = Triple(trick, context, modifiers.distinct().sorted())
}

/**
 * The `v` tags a bag snapshot travels as, on a [SkateGame] challenge and on a
 * [GameBag].
 *
 * Bounded twice. At most [MAX_ENTRIES] entries, and at most [MAX_BYTES] of
 * tags: the snapshot goes through NIP-44 twice (seal and wrap), each layer
 * padded and base64'd, plus a NIP-46 `sign_event` round trip carrying the
 * whole seal, and NIP-44 stops at 64 KiB of plaintext. 16 KB of tags keeps
 * every layer comfortably inside that and inside a relay's event limit.
 *
 * The sender must keep exactly what [fit] returns and nothing else: the
 * receiving phone reads only what arrived, and the two phones' pools have to
 * be built from the same list.
 */
object BagSnapshotTags {
    const val TAG: String = "v"
    const val BAG: String = "bag"
    const val LANDED: String = "landed"

    /** The most entries one snapshot carries (§19a plan). */
    const val MAX_ENTRIES: Int = 400

    /** The most bytes of `v` tags one snapshot carries, as JSON. */
    const val MAX_BYTES: Int = 16_000

    fun tagFor(variant: BagVariant): List<String> =
        listOf(TAG, variant.trick, variant.context, if (variant.inTheBag) BAG else LANDED) +
            variant.modifiers.distinct().sorted()

    /**
     * The longest leading run of [variants] that is well-formed, unique, and
     * within both bounds -- in the order given, so a sender's "bagged first,
     * then the most recently landed" decides what is kept.
     */
    fun fit(variants: List<BagVariant>): List<BagVariant> {
        val seen = mutableSetOf<Triple<String, String, List<String>>>()
        var bytes = 0
        val kept = mutableListOf<BagVariant>()
        for (variant in variants) {
            if (kept.size >= MAX_ENTRIES) break
            if (!wellFormed(variant.trick, variant.context, variant.modifiers)) continue
            val canonical = variant.copy(modifiers = variant.modifiers.distinct().sorted())
            if (!seen.add(canonical.identity)) continue
            val size = jsonSize(tagFor(canonical))
            if (bytes + size > MAX_BYTES) break
            bytes += size
            kept += canonical
        }
        return kept
    }

    fun toTags(variants: List<BagVariant>): List<List<String>> = fit(variants).map(::tagFor)

    /**
     * The snapshot in [tags]. Never throws: a malformed `v` tag is skipped, a
     * repeat of a variant already read is skipped, and anything past
     * [MAX_ENTRIES] is ignored.
     */
    fun parse(tags: List<List<String>>): List<BagVariant> {
        val seen = mutableSetOf<Triple<String, String, List<String>>>()
        val out = mutableListOf<BagVariant>()
        for (tag in tags) {
            if (out.size >= MAX_ENTRIES) break
            if (tag.size < 4 || tag[0] != TAG) continue
            val trick = tag[1]
            val context = tag[2]
            val inTheBag = when (tag[3]) {
                BAG -> true
                LANDED -> false
                else -> continue
            }
            val modifiers = tag.drop(4)
            if (!wellFormed(trick, context, modifiers)) continue
            val variant = BagVariant(trick, context, inTheBag, modifiers.distinct().sorted())
            if (!seen.add(variant.identity)) continue
            out += variant
        }
        return out
    }

    private fun wellFormed(trick: String, context: String, modifiers: List<String>): Boolean =
        trick.isNotEmpty() && TrickSuggestion.sane(trick) && TrickSuggestion.sane(context) &&
            modifiers.size <= TrickSuggestion.MAX_MODIFIERS && modifiers.all { it.isNotEmpty() && TrickSuggestion.sane(it) }

    /** The tag's size as JSON: each element quoted, separated by commas, in brackets. */
    private fun jsonSize(tag: List<String>): Int =
        2 + tag.sumOf { escapedSize(it) + 3 }

    /**
     * A string's size inside a JSON string, at its worst: a quote or a
     * backslash is escaped to two bytes, and a control character -- or
     * anything past ASCII, which a serializer may write as `\uXXXX` -- to six.
     */
    private fun escapedSize(value: String): Int = value.sumOf { c ->
        when {
            c == '"' || c == '\\' -> 2
            c < ' ' || c.code > 0x7e -> 6
            else -> 1
        }.toInt()
    }
}

/**
 * "Accept and share": kind 30592, the opponent's bag snapshot for one game
 * played as a random trick from both bags (decisions v0.2 §19a).
 *
 * Gift-wrapped to the challenger alone and published nowhere else: it tells
 * one friend which tricks the rider has, for one game, and is a snapshot
 * rather than a subscription. The challenger's own snapshot needs no kind of
 * its own -- it rides on the challenge.
 *
 * Addressable only in the sense of the kind number: `d` is the game id, and
 * the wrap is one copy to one recipient. [parse] never throws; the caller
 * must still check the seal's author is the game's opponent.
 */
data class GameBag(
    /** The `d` tag: the game this snapshot is for. */
    val gameId: String,
    /** `p`: the challenger, and the one recipient of the wrap. */
    val challengerPubkey: String,
    val variants: List<BagVariant>,
) {

    fun toTags(): List<List<String>> = buildList {
        require(gameId.isNotBlank()) { "a bag belongs to a game" }
        require(PUBKEY_HEX.matches(challengerPubkey)) { "p must be a 32-byte pubkey in hex, got '$challengerPubkey'" }
        add(listOf("d", gameId))
        add(listOf("p", challengerPubkey.normaliseHex()))
        addAll(BagSnapshotTags.toTags(variants))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the challenger. Never signed as it stands, and never published. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** Kind 30592. The number is [SkativeKinds.GAME_BAG]'s. */
        const val KIND: Int = SkativeKinds.GAME_BAG

        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        fun parse(event: NostrEvent): GameBag? =
            if (event.kind != KIND) null else parseTags(event.tags)

        fun parse(rumor: UnsignedEvent): GameBag? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags)

        private fun parseTags(tags: List<List<String>>): GameBag? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            val gameId = first("d")?.takeIf { TrickSuggestion.sane(it) }
            val challenger = first("p")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex()
            if (gameId == null || challenger == null) null else GameBag(gameId, challenger, BagSnapshotTags.parse(tags))
        } catch (_: Exception) {
            null
        }
    }
}
