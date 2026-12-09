package dev.forgesworn.skative.protocol

/**
 * A clip offer: kind 30583, gift-wrapped from the filmer to one rider
 * (decisions v0.2 §15).
 *
 * When a filmer tags a train, their own segments become ordinary claims and a
 * friend's segment becomes one of these. The segment is trimmed, encrypted
 * with a fresh content key, uploaded to Blossom with a sticker frame, and the
 * offer is the message that says "this is yours if you want it": what the
 * trick was, where the blob is, and the key to open it.
 *
 * Three things are worth saying about the shape.
 *
 * **The content is the Friends-tier key material, unchanged.** §15 says "same
 * format as the Friends-tier claim rumor", so this reuses
 * [ClipCrypto.ClipKey] rather than defining a second way to hand over a
 * content key -- one format to get right, and the rider's decrypt path is the
 * one they already have. The caption rides inside it for the same reason it
 * does there: on an unpublished clip the caption is private too.
 *
 * **The offer is not a claim.** It is the filmer's account of what they
 * filmed, and only the rider can turn it into a claim about themselves -- so
 * this is its own kind rather than a 30580 addressed to someone else. Nothing
 * here is a statement the rider has made.
 *
 * **The offer predicts the claim's hash.** [contentHash] is built from
 * [toClaim], so it is [SkativeClaim.contentHash] over the same six canonical
 * fields, byte for byte. That is what lets the filmer's auto-issued
 * witnessed-in-person vouch (§15, [FilmerVouch]) name the right hash the
 * moment the acceptance arrives, and what lets the filmer notice when the
 * rider re-tagged the trick before accepting.
 *
 * [parse] never throws: offers arrive from relays, one wrap at a time, and one
 * bad one must not stop the inbox. The caller must still check [filmerPubkey]
 * against the sender [Nip59.unwrap] reports -- the tag says who the offer
 * claims to be from, and only the seal says who it is actually from.
 */
data class ClipOffer(
    /** The `d` tag: the offer's id, chosen by the filmer. */
    val id: String,
    /** Catalogue sport id: `skate`, `scooter`, `bmx`. */
    val sport: String,
    /** Catalogue trick id. */
    val trick: String,
    /** Catalogue context id, if any. */
    val context: String? = null,
    /** Catalogue modifier ids. Order is not significant; the content hash sorts them. */
    val modifiers: List<String> = emptyList(),
    /** Human-readable rendering, for clients without the catalogue. */
    val label: String? = null,
    /** The date the trick was performed, `YYYY-MM-DD`. Never the time. */
    val performed: String? = null,
    /** `url`: Blossom locations for the encrypted clip, repeatable. */
    val urls: List<String> = emptyList(),
    /** `image`: the sticker frame. */
    val image: String? = null,
    /**
     * `imagex`: sha256 of the **encrypted** sticker blob at [image].
     *
     * §15 gave the clip an `x` and the sticker nothing, which left the rider's
     * device fetching a picture named by a stranger with no way to tell it got
     * the picture the filmer sent rather than whatever that host serves today.
     * Optional, because an older filmer's offer has no such tag and a missing
     * picture is not worth losing the offer over -- but where it is present it
     * is checked, and where it is absent the sticker is fetched under the same
     * size cap and never trusted for anything but a thumbnail.
     */
    val imageHash: String? = null,
    /**
     * `spot`: the exact spot id.
     *
     * An offer goes gift-wrapped to one named friend, the same audience a
     * Friends claim has, so it may carry one -- see [SkativeClaim.spot].
     */
    val spot: String? = null,
    /** `train`: the train this segment was cut from. */
    val train: String,
    /**
     * `segment`: the rider's own part, as `start|end` in milliseconds.
     *
     * Measured from the start of the source video on an offer from before
     * §42, whose blob *is* the segment. On an offer that carries [chapters]
     * the blob is the whole train, and this is measured from the start of
     * that clip: the range within it that is the rider's.
     */
    val segment: TrainSegments.Span,
    /**
     * `chapter`, one per segment of the train (§42): who is on screen when,
     * in the delivered clip's own time. Empty on an offer from before §42,
     * which is also how the receiver tells a whole-train offer from a
     * segment-only one.
     */
    val chapters: List<TrainChapter> = emptyList(),
    /** `filmer`: who shot it, and who the acceptance goes back to. */
    val filmerPubkey: String,
    /**
     * `outcome`: how the segment went -- `landed`, `bail` or `fail` (§20a).
     *
     * The filmer tagged the segment on the timeline, and a segment they marked
     * as a bail is a bail. Without this the offer said nothing, the rider's
     * accept had nothing to read, and every clip a filmer sent turned into a
     * landed claim in the rider's Bag -- the app quietly disagreeing with the
     * person who was holding the camera.
     *
     * Landed for an offer from a build that predates the tag, which is what a
     * claim has always meant by saying nothing.
     */
    val outcome: ClaimOutcome = ClaimOutcome.LANDED,
    /** The key material, which is the event content. */
    val clipKey: ClipCrypto.ClipKey,
) {
    /** `x`: sha256 of the **encrypted** blob, which is what Blossom addresses it by. */
    val blobHash: String get() = clipKey.blobHash

    /** Whether the blob is the whole train with [segment] inside it (§42), not the segment alone. */
    val isWholeTrain: Boolean get() = chapters.isNotEmpty()

    /** The caption the filmer wrote, carried inside the key material. */
    val caption: String get() = clipKey.caption

    /** The addressable coordinate `30583:<filmer>:<d>`. */
    fun address(pubkey: String = filmerPubkey): String = "$KIND:${pubkey.normaliseHex()}:$id"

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
        spot?.let { add(listOf("spot", it)) }
        require(SHA256_HEX.matches(blobHash)) { "x must be a sha256 in hex, got '$blobHash'" }
        add(listOf("x", blobHash.normaliseHex()))
        urls.forEach { add(listOf("url", it)) }
        image?.let { add(listOf("image", it)) }
        imageHash?.let {
            require(SHA256_HEX.matches(it)) { "imagex must be a sha256 in hex, got '$it'" }
            add(listOf("imagex", it.normaliseHex()))
        }
        add(listOf("train", train))
        add(listOf("segment", segment.tagValue()))
        chapters.forEach { add(it.toTag()) }
        require(SHA256_HEX.matches(filmerPubkey)) { "the filmer is a pubkey in hex, got '$filmerPubkey'" }
        add(listOf("filmer", filmerPubkey.normaliseHex()))
        // The outcome, always, even for a landed clip: an offer goes
        // gift-wrapped to one friend rather than into the open feed, so the
        // reason a public claim leaves `landed` unsaid -- a word in a feed that
        // means nothing outside Skative -- does not apply, and being explicit
        // is what lets the rider's build tell "landed" from "said nothing".
        add(listOf(ClaimOutcome.OUTCOME_TAG, outcome.tagValue))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the rider. Never signed as it stands: §15 is a NIP-59 delivery. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = clipKey.toJson().toString())

    /**
     * The claim accepting this offer creates.
     *
     * Private, because §4's rule is unchanged by a train: a clip reaches only
     * the rider's own device until they choose otherwise. The `filmedBy` and
     * `offer` records §15 asks the claim to carry are the app's to add -- they
     * are outside [SkativeClaim.contentHash] either way, so they cannot move
     * the hash this offer predicts.
     */
    fun toClaim(claimId: String, visibility: Visibility = Visibility.PRIVATE): SkativeClaim = SkativeClaim(
        id = claimId,
        sport = sport,
        trick = trick,
        context = context,
        modifiers = modifiers,
        label = label,
        performed = performed,
        clipHash = blobHash,
        urls = urls,
        image = image,
        spot = spot,
        visibility = visibility,
        caption = caption,
        // The outcome the filmer tagged, carried through to the claim. It is
        // outside SkativeClaim.contentHash -- only the trick, its context and
        // modifiers, the date and the clip's hash are in there -- so this
        // cannot move the hash the offer predicts, and the filmer's vouch
        // still names the right one.
        outcome = outcome,
    )

    /**
     * The [SkativeClaim.contentHash] the accepted claim will have.
     *
     * Delegated to [toClaim] rather than recomputed, so the two cannot drift:
     * a change to the claim's canonical form is a change to this by
     * construction. The claim id and visibility are outside the canonical
     * fields, which is why any id will do here.
     */
    fun contentHash(): String = toClaim(id).contentHash()

    companion object {
        /** Kind 30583, addressable, per decisions v0.2 §15. The number is [SkativeKinds.CLIP_OFFER]'s. */
        const val KIND: Int = SkativeKinds.CLIP_OFFER

        /** §15: "offers expire after 30 days if unanswered". */
        const val EXPIRY_SECONDS: Long = 30L * 24 * 60 * 60

        /** When an offer made at [createdAt] stops being answerable. */
        fun expiresAt(createdAt: Long): Long = createdAt + EXPIRY_SECONDS

        /**
         * Whether an offer made at [createdAt] has lapsed.
         *
         * The rumor's `created_at` is the true time -- NIP-59 backdates the
         * seal and the wrap, never the rumor -- so it is the one to measure
         * from, not the wrap's.
         */
        fun hasExpired(createdAt: Long, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
            nowSeconds >= expiresAt(createdAt)

        /** Returns null for anything that is not a well-formed offer. Never throws. */
        fun parse(event: NostrEvent): ClipOffer? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        /** The same, for the offer as it arrives: a NIP-59 rumor. */
        fun parse(rumor: UnsignedEvent): ClipOffer? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        private fun parseTags(tags: List<List<String>>, content: String): ClipOffer? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotEmpty() }

            fun all(name: String): List<String> =
                tags.filter { it.size >= 2 && it[0] == name }.map { it[1] }.filter { it.isNotEmpty() }

            val id = first("d")
            val sport = first("sport")
            val trick = first("trick")
            val train = first("train")
            val segment = TrainSegments.parseSpan(first("segment"))
            val filmer = first("filmer")?.takeIf { SHA256_HEX.matches(it) }
            val clipKey = ClipCrypto.ClipKey.parse(content)
            val blobHash = first("x")

            if (id == null || sport == null || trick == null || train == null ||
                segment == null || filmer == null || clipKey == null || blobHash == null
            ) {
                null
            } else if (!blobHash.hexEquals(clipKey.blobHash)) {
                // The tag and the key material name different blobs, so one of
                // them sends the rider to a file their key will not open.
                // Which one is wrong is unknowable, so the offer is not usable.
                null
            } else {
                ClipOffer(
                    id = id,
                    sport = sport,
                    trick = trick,
                    context = first("context"),
                    modifiers = all("m"),
                    label = first("label"),
                    // A malformed date is dropped rather than failing the
                    // offer: the clip is still the rider's, and an offer that
                    // vanishes is worse than one missing a date.
                    performed = first("performed")?.takeIf { DATE.matches(it) },
                    urls = all("url"),
                    image = first("image"),
                    // Dropped rather than fatal if it is not a hash: the offer
                    // is still the rider's, and a sticker with no hash is
                    // simply one that never gets shown.
                    imageHash = first("imagex")?.takeIf { SHA256_HEX.matches(it) }?.normaliseHex(),
                    spot = first("spot"),
                    train = train,
                    segment = segment,
                    // Malformed chapters are dropped one by one: the offer is
                    // the rider's with or without its banners.
                    chapters = TrainChapters.parse(tags),
                    filmerPubkey = filmer.normaliseHex(),
                    outcome = ClaimOutcome.fromTags(tags),
                    clipKey = clipKey,
                )
            }
        } catch (_: Exception) {
            null
        }

        private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
    }
}
