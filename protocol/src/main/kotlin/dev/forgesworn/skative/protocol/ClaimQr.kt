package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The in-person witness payload: what the claimant shows and the witness scans
 * when a trick is vouched for with nothing uploaded anywhere.
 *
 * Decisions v0.2 section 2, resolution 3 puts the in-person witness vouch in
 * the MVP precisely because it does not depend on an upload: the witness signs
 * against the claim's **content hash**, which the claimant can compute from a
 * clip that never leaves their phone. So the payload carries the coordinate of
 * the claim, the hash the vouch binds itself to, and just enough human-readable
 * context that the witness can see what they are being asked to attest.
 *
 * It is **cleartext**, like the friend QR: it says one rider landed one trick
 * on one date. It is shown on a screen, in person, to someone who was standing
 * there. Nothing in it unlocks anything.
 *
 * The text form is `skative-claim:v1:<json>` so that a scanner can tell it
 * apart from a friend code (bare JSON) without parsing either.
 */
data class ClaimQrPayload(
    /** The `30580:<pubkey>:<d>` coordinate the vouch's `a` tag will name. */
    val claimAddress: String,
    /** [SkativeClaim.contentHash] at the moment the code was shown. */
    val contentHash: String,
    /** Human-readable rendering, so the witness sees what they are vouching for. */
    val label: String? = null,
    /** `YYYY-MM-DD`, the date claimed. Never a time (decisions v0.2 section 4). */
    val performed: String? = null,
    /** The claimant's display name, if they have set one. */
    val name: String? = null,
) {
    /**
     * The claimant: the pubkey inside [claimAddress], or null when the address
     * is not a claim coordinate at all.
     *
     * Nullable rather than `!!`. [parse] does validate the address, but a
     * payload can also be built directly, and a getter that throws on a screen
     * whose whole job is reading strings off a stranger's phone is the worst
     * possible place for an exception.
     */
    val claimantPubkey: String? get() = SkativeClaim.parseAddress(claimAddress)?.second

    /** The claim's `d` tag: its UUID, or null if [claimAddress] is not one. */
    val claimId: String? get() = SkativeClaim.parseAddress(claimAddress)?.third

    fun toJson(): JsonObject = buildJsonObject {
        put("a", claimAddress)
        put("hash", contentHash)
        label?.let { put("label", it) }
        performed?.let { put("performed", it) }
        name?.let { put("name", it) }
    }

    /** The exact string to put in the QR code, and to offer as copyable text. */
    fun encode(): String = PREFIX + toJson().toString()

    /**
     * Whether this payload is still a truthful description of [claim] as made
     * by [pubkey].
     *
     * Checked on the witness's device before the vouch is built and again on
     * the claimant's before it is counted: a payload photographed yesterday and
     * scanned today may name a claim that has since been edited, and a vouch
     * bound to the old hash must not be presented as covering the new one.
     */
    fun matches(claim: SkativeClaim, pubkey: String): Boolean =
        claimAddress == claim.address(pubkey) && contentHash.hexEquals(claim.contentHash())

    companion object {
        const val SCHEME: String = "skative-claim"
        const val VERSION: String = "v1"
        const val PREFIX: String = "$SCHEME:$VERSION:"

        private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")
        private const val MAX_TEXT_LENGTH = 256
        private const val MAX_PAYLOAD_LENGTH = 4096

        private val JSON = Json { ignoreUnknownKeys = true }

        /** The payload for one of the rider's own claims. */
        fun of(claim: SkativeClaim, pubkeyHex: String, name: String? = null): ClaimQrPayload = ClaimQrPayload(
            claimAddress = claim.address(pubkeyHex),
            contentHash = claim.contentHash(),
            label = claim.label?.take(MAX_TEXT_LENGTH),
            performed = claim.performed,
            name = name?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT_LENGTH),
        )

        /**
         * Whether [text] is shaped like a claim payload at all.
         *
         * The scan screen takes both codes: this is how it decides whether to
         * add a friend or open the vouch sheet, without having to parse a
         * friend code as a claim first and read anything into the failure.
         */
        fun looksLike(text: String): Boolean = text.trim().startsWith(PREFIX)

        /**
         * Parses a scanned payload. Returns null for anything malformed and
         * never throws: this string comes off a camera pointed at someone
         * else's screen.
         */
        fun parse(text: String): ClaimQrPayload? = try {
            val trimmed = text.trim()
            if (trimmed.length > MAX_PAYLOAD_LENGTH || !trimmed.startsWith(PREFIX)) {
                null
            } else {
                val json = JSON.parseToJsonElement(trimmed.removePrefix(PREFIX)) as? JsonObject
                val address = json?.get("a")?.jsonPrimitive?.content
                val hash = json?.get("hash")?.jsonPrimitive?.content
                val parsedAddress = address?.let { SkativeClaim.parseAddress(it) }
                if (parsedAddress == null || parsedAddress.first != SkativeClaim.KIND) {
                    null
                } else if (parsedAddress.third.isEmpty()) {
                    null
                } else if (hash == null || !SHA256_HEX.matches(hash)) {
                    null
                } else {
                    ClaimQrPayload(
                        // Rebuilt from the parsed parts so the pubkey is
                        // lower-cased: the address is a map key on both sides.
                        claimAddress = "${parsedAddress.first}:${parsedAddress.second}:${parsedAddress.third}",
                        contentHash = hash.normaliseHex(),
                        label = json["label"].text(),
                        performed = json["performed"].text(),
                        name = json["name"].text(),
                    )
                }
            }
        } catch (_: Exception) {
            null
        }

        private fun kotlinx.serialization.json.JsonElement?.text(): String? =
            this?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_TEXT_LENGTH)
    }
}
