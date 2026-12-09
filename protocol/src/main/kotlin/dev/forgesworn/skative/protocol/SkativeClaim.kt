package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** How widely a claim is shared. Decisions v0.2 sections 2 and 4. */
enum class Visibility(val tagValue: String) {
    /** Never leaves the device. */
    PRIVATE("private"),

    /** Gift-wrapped per friend; the clip blob is encrypted before upload. */
    FRIENDS("friends"),

    /** World-readable, on public relays and public Blossom. */
    PUBLIC("public"),
    ;

    companion object {
        fun fromTag(value: String?): Visibility? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }
    }
}

/**
 * How a clip went: landed, bailed, or failed (decisions v0.2 §20a).
 *
 * The wire's own vocabulary rather than :core's `Outcome`, because :protocol
 * deliberately depends on nothing: what a tag says is a matter for the
 * protocol, and the app maps its own enum onto this the way it already maps
 * its `Visibility`.
 *
 * [hashtag] is the `t` value the claim and its NIP-71 video both carry, so
 * one relay filter finds both halves (§14). A landed clip carries no `t` for
 * its outcome at all -- it is the default, and tagging every clip `landed`
 * would put a word in the open feed that means nothing to anyone outside
 * Skative.
 */
enum class ClaimOutcome(val tagValue: String, val hashtag: String?) {
    LANDED("landed", null),
    BAIL("bail", Nip71Video.BAIL_HASHTAG),
    FAIL("fail", Nip71Video.FAIL_HASHTAG),
    /** Committed to and rode away, but not the full trick (§30). */
    SKETCHY("sketchy", Nip71Video.SKETCHY_HASHTAG),
    ;

    companion object {
        fun fromTag(value: String?): ClaimOutcome? =
            entries.firstOrNull { it.tagValue.equals(value, ignoreCase = true) }

        /**
         * The outcome a set of tags says, oldest form last.
         *
         * The explicit `outcome` tag wins. Failing that, a `t` = `fail`,
         * `t` = `bail` or `t` = `sketchy` is read, which is what a build from
         * before §20a/§30 wrote and what another client copying §14 would
         * write. None of those means landed, which is what a claim has always
         * meant by saying nothing.
         */
        fun fromTags(tags: List<List<String>>): ClaimOutcome {
            fun tagged(name: String, value: String) =
                tags.any { it.size >= 2 && it[0] == name && it[1].equals(value, ignoreCase = true) }
            val explicit = tags.firstOrNull { it.size >= 2 && it[0] == OUTCOME_TAG }?.get(1)
            fromTag(explicit)?.let { return it }
            return when {
                tagged("t", FAIL.hashtag!!) -> FAIL
                tagged("t", BAIL.hashtag!!) -> BAIL
                tagged("t", SKETCHY.hashtag!!) -> SKETCHY
                else -> LANDED
            }
        }

        /** The tag name the outcome is written under. */
        const val OUTCOME_TAG: String = "outcome"
    }
}

/**
 * A Skative claim: kind 30580, addressable, one per landed trick.
 *
 * The tag set is decisions v0.2 section 6's table, verbatim. Two properties of
 * it matter beyond the field list:
 *
 * - the claim carries the human-readable [label] **alongside** the catalogue
 *   ids, so a client without Skative's catalogue can still render it
 *   (decisions section 3);
 * - [geohash] is capped at precision 5, about 5 km, per section 4. The builder
 *   truncates rather than rejecting: a caller that hands over a precise
 *   location has made a mistake whose safe correction is less precision, and
 *   failing the publish would tempt a caller into stripping the tag instead.
 *
 * [parse] never throws. Claims arrive from relays.
 */
data class SkativeClaim(
    /** The `d` tag: the claim's UUID, stable across edits. */
    val id: String,
    /** Catalogue sport id: `skate`, `scooter`, `bmx`. */
    val sport: String,
    /** Catalogue trick id. */
    val trick: String,
    /** Catalogue context id (`flat`, `ledge`, `rail`...), if any. */
    val context: String? = null,
    /** Catalogue modifier ids. Order is not significant; the content hash sorts them. */
    val modifiers: List<String> = emptyList(),
    /** Human-readable rendering, for clients without the catalogue. */
    val label: String? = null,
    /** The date the trick was performed, `YYYY-MM-DD`. Never the time: section 4. */
    val performed: String? = null,
    /** `x`: sha256 of the clip blob, lower-case hex. */
    val clipHash: String? = null,
    /** `url`: Blossom locations for the clip, repeatable. */
    val urls: List<String> = emptyList(),
    /** `image`: thumbnail URL. */
    val image: String? = null,
    /** `g`: geohash, truncated to precision 5. */
    val geohash: String? = null,
    /**
     * `spot`: the exact spot id (`osm:way:123` or a UUID), when the claim is
     * allowed to carry one.
     *
     * A Friends claim is delivered gift-wrapped to trusted friends only, so it
     * MAY carry this; a Public claim publishes a geohash at [MAX_GEOHASH_PRECISION]
     * by default and only adds this when the rider has explicitly opted in per
     * claim -- both are policy decisions made by the caller (`ClaimMapping`),
     * not by this builder. Deliberately outside [contentHash]: turning this on
     * or off is not a different claim about what happened.
     */
    val spot: String? = null,
    /** `spotname`: the spot's human-readable name, alongside [spot]. */
    val spotName: String? = null,
    /**
     * `filmer`: the hex pubkey of whoever held the camera (§3, §6).
     *
     * A tier decision like [spot], and for a related reason: this names
     * *somebody else's* key. A Friends claim is gift-wrapped to trusted
     * friends only, so it may always carry it; a Public claim carries it only
     * once the filmer has said so themselves, because being named in the open
     * is theirs to agree to. Both rules are the caller's ([ClaimMapping]), not
     * this builder's.
     *
     * Deliberately outside [contentHash]: crediting a filmer, or their
     * confirming it a week later, is not a different claim about what
     * happened, and must not orphan the vouches already on it.
     */
    val filmer: String? = null,
    /** `session`: the session id this clip belongs to. */
    val session: String? = null,
    val visibility: Visibility = Visibility.PRIVATE,
    /**
     * How the clip went: landed, bail or fail (decisions v0.2 §14, §20a).
     *
     * Emitted twice: as an `outcome` tag, which is the source of truth, and --
     * for a bail or a fail -- as the `t` tag the NIP-71 video beside it
     * carries and [FeedFilters.bails] asks a relay for, so one filter finds
     * both halves of a published slam and a build from before §20a still
     * recognises a bail.
     *
     * Deliberately outside [contentHash]. A vouch is a statement about a trick
     * at a place on a date and which clip is the evidence; re-tagging a landed
     * clip as a bail is a claim about *what happened in it*, and one a witness
     * would want to see reflected -- but the app already warns about
     * re-tagging and the hash already covers the trick itself, so folding this
     * in would invalidate every vouch on every claim published before this
     * field existed, retroactively, for a tag they never saw.
     */
    val outcome: ClaimOutcome = ClaimOutcome.LANDED,
    /**
     * The brands the rider tagged: whose board, whose wheels (decisions v0.2
     * §17).
     *
     * Emitted as repeatable `brand` tags with `brandname` beside them, by
     * [BrandTags], which owns the shape. Deliberately outside [contentHash],
     * for the reason [outcome] is: a vouch is a statement about a trick at a
     * place on a date and which clip is the evidence, and adding "that is a
     * Lovenskate deck" afterwards must not invalidate a witness's word about
     * the kickflip.
     *
     * **Tagging a brand is not riding for one.** This is the rider's own word
     * and needs nobody's corroboration; [SponsorshipResolver] does not read it
     * and never will.
     */
    val brandIds: List<String> = emptyList(),
    /** The names for [brandIds], for a client with no directory. */
    val brandNames: Map<String, String> = emptyMap(),
    /** The optional caption, which is the event content. */
    val caption: String = "",
    /**
     * `source`: sha256 of the blob this claim's clip was cut from, lower-case
     * hex (decisions v0.2 §42).
     *
     * Set on a claim a rider accepted from a whole-train offer and then shared
     * onwards: the clip ([clipHash]) is a fresh cut of the rider's own segment,
     * because the whole train goes no further than the filmer sent it, and the
     * filmer's vouch was bound to the claim as it was accepted -- with the
     * train blob as its clip. [acceptsVouchHash] lets that vouch keep
     * counting. It is never a URL and never a key: the train itself is not
     * reachable from here.
     */
    val source: String? = null,
    /**
     * `["content-warning", "u18"]`: the sharer's own "not for under-18s"
     * (report abuse v1a, decision 9). Absent on the wire means false, and
     * false writes nothing, so a claim without it is byte-for-byte what it
     * always was. Outside [contentHash]: it is a label on the clip, not a
     * different claim about what happened.
     */
    val contentWarningU18: Boolean = false,
) {
    /**
     * Whether the clip is a bail, for the callers that only ever asked that.
     *
     * Derived, never stored: [outcome] is the source of truth, and a second
     * field that could disagree with it is how a fail ends up filed as a
     * landed trick.
     */
    val isBail: Boolean get() = outcome == ClaimOutcome.BAIL

    /** The addressable coordinate `30580:<pubkey>:<d>`. */
    fun address(pubkey: String): String = "$KIND:${pubkey.normaliseHex()}:$id"

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = caption)

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", id))
        add(listOf("sport", sport))
        add(listOf("trick", trick))
        context?.let { add(listOf("context", it)) }
        modifiers.forEach { add(listOf("m", it)) }
        label?.let { add(listOf("label", it)) }
        performed?.let {
            require(DATE.matches(it)) { "performed must be YYYY-MM-DD, got '$it'" }
            add(listOf("performed", it))
        }
        clipHash?.let {
            require(SHA256_HEX.matches(it)) { "x must be a sha256 in hex, got '$it'" }
            add(listOf("x", it.normaliseHex()))
        }
        urls.forEach { add(listOf("url", it)) }
        image?.let { add(listOf("image", it)) }
        source?.let {
            require(SHA256_HEX.matches(it)) { "source must be a sha256 in hex, got '$it'" }
            add(listOf("source", it.normaliseHex()))
        }
        geohash?.let { add(listOf("g", it.take(MAX_GEOHASH_PRECISION).lowercase())) }
        spot?.let { add(listOf("spot", it)) }
        spotName?.let { add(listOf("spotname", it)) }
        filmer?.let {
            require(PUBKEY_HEX.matches(it)) { "filmer must be a 32-byte pubkey in hex, got '$it'" }
            add(listOf("filmer", it.normaliseHex()))
        }
        session?.let { add(listOf("session", it)) }
        add(listOf("visibility", visibility.tagValue))
        add(listOf(ClaimOutcome.OUTCOME_TAG, outcome.tagValue))
        outcome.hashtag?.let { add(listOf("t", it)) }
        addAll(BrandTags.tagsFor(brandIds, brandNames))
        if (contentWarningU18) add(listOf(CONTENT_WARNING_TAG, CONTENT_WARNING_U18))
        add(listOf("client", CLIENT))
    }

    /**
     * The hash a vouch binds itself to.
     *
     * Covers exactly what a vouch is a statement about: the trick as claimed,
     * where and when it was done, and which clip is the evidence. Editing any
     * of those changes the hash, which is what invalidates prior vouches
     * (decisions v0.2 section 3, "Vouch binding"). Deliberately excludes the
     * caption, the label, the URLs, the thumbnail, the session and the
     * visibility: re-uploading the same clip to another Blossom server, fixing
     * a typo in a caption, or making a Friends claim Public does not change
     * what a witness said they saw.
     *
     * Modifiers are sorted so that re-ordering them is not an edit. The
     * canonical form is a JSON object with these six keys in this order, absent
     * values as `null`, which is stable enough for another implementation to
     * reproduce byte for byte.
     */
    fun contentHash(): String = Digests.sha256(canonicalContent().toByteArray(Charsets.UTF_8)).toHex()

    /**
     * The hash of this claim as it stood with its [source] as the clip: what
     * a filmer's vouch on an accepted whole-train offer was bound to (§42).
     * Null when the claim declares no source.
     */
    fun sourceContentHash(): String? = source?.let { copy(clipHash = it, source = null).contentHash() }

    /**
     * Whether a vouch bound to [hash] stands for this version of the claim:
     * the claim's own [contentHash], or -- only when the claim declares a
     * [source] -- the hash of the claim with that source as its clip.
     *
     * This checks the hash half only. A caller must still require the vouch
     * to be bound to *this claim's* address, which is what keeps a source
     * hash from lending one claim's vouch to any other.
     */
    fun acceptsVouchHash(hash: String): Boolean =
        hash.hexEquals(contentHash()) || sourceContentHash()?.let { hash.hexEquals(it) } == true

    /** The exact bytes [contentHash] digests, exposed so interop can be checked. */
    fun canonicalContent(): String = buildJsonObject {
        put("sport", sport)
        put("trick", trick)
        put("context", context?.let { JsonPrimitive(it) } ?: JsonNull)
        put("modifiers", buildJsonArray { modifiers.sorted().forEach { add(it) } })
        put("performed", performed?.let { JsonPrimitive(it) } ?: JsonNull)
        put("x", clipHash?.let { JsonPrimitive(it.normaliseHex()) } ?: JsonNull)
    }.toString()

    companion object {
        const val KIND: Int = SkativeKinds.CLAIM

        /** The `client` tag every Skative-published event carries. */
        const val CLIENT: String = "skative"

        /** The `t` value a bail carries, shared with the NIP-71 video beside it (§14). */
        const val BAIL_HASHTAG: String = Nip71Video.BAIL_HASHTAG

        /** The same for a fail (§20a). */
        const val FAIL_HASHTAG: String = Nip71Video.FAIL_HASHTAG

        /** The same for a sketchy (§30). */
        const val SKETCHY_HASHTAG: String = Nip71Video.SKETCHY_HASHTAG

        /** NIP-36's tag name. Skative reads and writes one value of it, [CONTENT_WARNING_U18]. */
        const val CONTENT_WARNING_TAG: String = "content-warning"

        /** The `content-warning` value for "not for under-18s". Other values (another client's reasons) mean nothing here. */
        const val CONTENT_WARNING_U18: String = "u18"

        /** Whether [tags] carry `["content-warning", "u18"]`. */
        internal fun hasU18Warning(tags: List<List<String>>): Boolean =
            tags.any { it.size >= 2 && it[0] == CONTENT_WARNING_TAG && it[1].equals(CONTENT_WARNING_U18, ignoreCase = true) }

        /** NIP-LOCATION tier the privacy rules cap public claims at: about 5 km. */
        const val MAX_GEOHASH_PRECISION: Int = 5

        private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

        /** A 32-byte key in hex: the same shape, a different thing. */
        private val PUBKEY_HEX = Regex("^[0-9a-fA-F]{64}$")

        /** A withdrawal deliberately lacks sport/trick, so older receivers reject it harmlessly. */
        fun withdrawal(d: String, createdAt: Long): UnsignedEvent = UnsignedEvent(
            kind = KIND, createdAt = createdAt,
            tags = listOf(listOf("d", d), listOf("deleted", "1")), content = "",
        )

        fun parseWithdrawal(rumor: UnsignedEvent): String? =
            if (rumor.kind == KIND && rumor.tags.any { it == listOf("deleted", "1") }) {
                rumor.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
                    ?.takeIf { Regex("^[A-Za-z0-9_-]{1,64}$").matches(it) }
            } else null

        /** Returns null for anything that is not a well-formed claim. Never throws. */
        fun parse(event: NostrEvent): SkativeClaim? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        /** The same, for a claim delivered as a NIP-59 rumor. */
        fun parse(rumor: UnsignedEvent): SkativeClaim? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): SkativeClaim? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            fun all(name: String): List<String> =
                tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }.filter { it.isNotEmpty() }

            val id = first("d")
            val sport = first("sport")
            val trick = first("trick")
            if (id == null || sport == null || trick == null) {
                null
            } else {
                SkativeClaim(
                    id = id,
                    sport = sport,
                    trick = trick,
                    context = first("context"),
                    modifiers = all("m"),
                    label = first("label"),
                    // A malformed date is dropped rather than failing the whole
                    // claim: the trick still happened, and a claim that vanishes
                    // is worse than one missing a date.
                    performed = first("performed")?.takeIf { DATE.matches(it) },
                    clipHash = first("x")?.takeIf { SHA256_HEX.matches(it) }?.normaliseHex(),
                    urls = all("url"),
                    image = first("image"),
                    // Dropped, not fatal, when malformed: a bad source only
                    // costs the vouches it would have carried over.
                    source = first("source")?.takeIf { SHA256_HEX.matches(it) }?.normaliseHex(),
                    geohash = first("g")?.take(MAX_GEOHASH_PRECISION)?.lowercase(),
                    spot = first("spot"),
                    spotName = first("spotname"),
                    // Anything that is not a 32-byte key in hex is dropped
                    // rather than failing the whole claim, the way a malformed
                    // date is: the trick still happened, and a credit nobody
                    // can resolve is worth less than the clip it sits on.
                    filmer = first("filmer")?.takeIf { PUBKEY_HEX.matches(it) }?.normaliseHex(),
                    session = first("session"),
                    // An unknown or absent visibility reads as private. Anything
                    // else would make a parser bug into a disclosure.
                    visibility = Visibility.fromTag(first("visibility")) ?: Visibility.PRIVATE,
                    outcome = ClaimOutcome.fromTags(tags),
                    brandIds = BrandTags.parse(tags).brandIds,
                    brandNames = BrandTags.parse(tags).names,
                    caption = content,
                    contentWarningU18 = hasU18Warning(tags),
                )
            }
        } catch (_: Exception) {
            null
        }

        /**
         * The address in canonical form (pubkey lower-case), or null when it
         * is not `kind:pubkey:d`. What an item is keyed by, so two spellings
         * of one address are the same item.
         */
        fun normaliseAddress(address: String): String? =
            parseAddress(address)?.let { (kind, pubkey, d) -> "$kind:$pubkey:$d" }

        /** Parses the `30580:<pubkey>:<d>` coordinate a vouch points at. */
        fun parseAddress(address: String): Triple<Int, String, String>? {
            val parts = address.split(':')
            if (parts.size < 3) return null
            val kind = parts[0].toIntOrNull() ?: return null
            val pubkey = parts[1]
            if (!Regex("^[0-9a-fA-F]{64}$").matches(pubkey)) return null
            return Triple(kind, pubkey.normaliseHex(), parts.drop(2).joinToString(":"))
        }
    }
}
