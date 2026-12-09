package dev.forgesworn.skative.protocol

/**
 * "I ride for you -- would you say so?": kind 30586, gift-wrapped from a rider
 * to a claimed brand's verified owner (decisions v0.2 §17).
 *
 * This is the rider side of §17, and it is deliberately a *request* rather
 * than a claim. Nothing in it is evidence of anything: the proof, if it ever
 * comes, is the [SponsorAttestation] the owner may publish afterwards, or the
 * brand adding the rider to its `/.well-known/skative.json`. A request that is
 * ignored leaves no public trace at all, which is the point of sending it
 * gift-wrapped -- a rider asking a brand for flow should not be doing it on a
 * public relay for everybody they know to read.
 *
 * Where a brand has not been claimed there is nobody to send this to, and §17
 * says the app shows the JSON snippet for the rider to send the brand by hand
 * instead. That is a screen, not an event, so it is not in this file.
 *
 * [parse] never throws: requests arrive one wrap at a time and one bad one
 * must not stop an inbox. The caller must still check the sender [Nip59.unwrap]
 * reports rather than trusting anything in here about who is asking -- a rumor
 * is unsigned, and only the seal says who wrote it.
 */
data class SponsorRequest(
    /** The `d` tag: the request's id, chosen by the rider. */
    val id: String,
    /** The `brand` tag: the brand's spot id, `brand:<slug>` in the seed. */
    val brandId: String,
    /** The `p` tag: the brand's verified owner, who the wrap is addressed to. */
    val brandOwnerPubkey: String,
    /** Optional free text, which is the rumor's content. */
    val note: String = "",
) {

    /** The addressable coordinate `30586:<rider>:<d>`, if one is ever published. */
    fun address(riderPubkey: String): String = "$KIND:${riderPubkey.normaliseHex()}:$id"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", id))
        add(listOf("brand", brandId))
        require(HEX64.matches(brandOwnerPubkey)) { "the brand owner is a pubkey in hex, got '$brandOwnerPubkey'" }
        add(listOf("p", brandOwnerPubkey.normaliseHex()))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    /** The rumor to gift-wrap to the owner. Never published in the clear. */
    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        /**
         * Kind 30586, addressable, per decisions v0.2 §17.
         *
         * Re-exported from [SkativeKinds], like every other builder here, now
         * that the table and this file are owned by one hand again:
         * `SkativeKindsTest` is what checks the two have not drifted, and it
         * is checked against 30583 and 30584 -- the other two gift-wrapped
         * Skative kinds -- in `SponsorRequestTest`.
         */
        const val KIND: Int = SkativeKinds.SPONSOR_REQUEST

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        fun parse(event: NostrEvent): SponsorRequest? =
            if (event.kind != KIND) null else parseTags(event.tags, event.content)

        /** The same, for the request as it arrives: a NIP-59 rumor. */
        fun parse(rumor: UnsignedEvent): SponsorRequest? =
            if (rumor.kind != KIND) null else parseTags(rumor.tags, rumor.content)

        /** Never throws. Returns null for anything that is not a well-formed request. */
        fun parseTags(tags: List<List<String>>, content: String): SponsorRequest? = try {
            fun first(name: String): String? =
                tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

            val id = first("d")
            val brand = first("brand")
            val owner = first("p")?.takeIf { HEX64.matches(it) }?.normaliseHex()
            if (id == null || brand == null || owner == null) {
                null
            } else {
                SponsorRequest(id = id, brandId = brand, brandOwnerPubkey = owner, note = content)
            }
        } catch (_: Exception) {
            null
        }
    }
}
