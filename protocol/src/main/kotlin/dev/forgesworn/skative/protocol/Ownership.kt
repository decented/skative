package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A park or a shop saying "this one is mine": kind 31000, NIP-VA, `type` =
 * `ownership` (decisions v0.2 §12).
 *
 * The claim on its own proves nothing -- anybody can publish one about
 * anybody's park. What makes it worth something is [OwnershipVerifier]: the
 * app fetches `https://<domain>/.well-known/skative.json` and expects to find
 * the claimant's pubkey in it, and the domain has to be one the spot was
 * already associated with before the claim existed.
 *
 * A `d` tag of `ownership:<spot id>` makes it addressable, so an owner has one
 * live claim per spot and re-publishing replaces it rather than accumulating.
 */
data class OwnershipClaim private constructor(
    val spotId: String,
    /**
     * The bare host, never a URL.
     *
     * The constructor is private and the companion's `invoke` normalises,
     * because everything downstream compares this against the host of a
     * website the spot already named -- and a type that can hold either a host
     * or a URL turns that comparison into one that silently always fails.
     */
    val domain: String,
    val method: String,
    /** Free text, which is the event content. */
    val note: String,
) {

    fun dTag(): String = "$TYPE:$spotId"

    fun address(pubkey: String): String = "${NipVa.KIND}:${pubkey.normaliseHex()}:${dTag()}"

    /** Exactly the URL §12 names. https only: a claim over http proves nothing. */
    fun wellKnownUrl(): String = "https://$domain/.well-known/skative.json"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("spot", spotId))
        add(listOf("method", method))
        add(listOf("domain", domain))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        const val TYPE: String = "ownership"
        const val METHOD_DOMAIN: String = "domain"

        operator fun invoke(
            spotId: String,
            domain: String,
            method: String = METHOD_DOMAIN,
            note: String = "",
        ): OwnershipClaim = OwnershipClaim(
            spotId = spotId.trim(),
            domain = normaliseDomain(domain),
            method = method,
            note = note,
        )

        fun parse(event: NostrEvent): OwnershipClaim? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event))

        fun parse(attestation: NipVa.Attestation?): OwnershipClaim? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != TYPE) return null
            val spot = attestation.tagValue("spot")?.takeIf { it.isNotBlank() } ?: return null
            val domain = attestation.tagValue("domain")?.let { normaliseDomain(it) }?.takeIf { it.isNotBlank() }
                ?: return null
            if (attestation.revoked) return null
            return OwnershipClaim(
                spotId = spot,
                domain = domain,
                method = attestation.tagValue("method") ?: METHOD_DOMAIN,
                note = attestation.content,
            )
        }

        /**
         * `https://WWW.Rampworx.co.uk/prices` as `rampworx.co.uk`.
         *
         * A host and not a URL, because everything downstream compares this to
         * the host of a website the spot already named, and a comparison
         * between a host and a URL is a comparison that quietly always fails --
         * or, worse, one that a path could be smuggled through.
         */
        fun normaliseDomain(value: String): String = value.trim()
            .lowercase()
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .substringBefore(':')
            .removePrefix("www.")
            .trim('.')
    }
}

/**
 * The fallback for a business with no website: a pinned Skative verifier
 * saying, out of band, that this pubkey is that shop (decisions v0.2 §12).
 *
 * `type` = `verifier`, `p` = the owner, `spot` = the spot. It is only worth
 * anything if the reader already trusts the signer, which is what
 * [SkativeVerifiers] is for.
 */
data class VerifierAttestation(
    val spotId: String,
    val ownerPubkey: String,
    val note: String = "",
) {

    fun dTag(): String = "$TYPE:$spotId"

    fun toTags(): List<List<String>> = buildList {
        add(listOf("d", dTag()))
        add(listOf("type", TYPE))
        add(listOf("p", ownerPubkey.normaliseHex()))
        add(listOf("spot", spotId))
        add(listOf("L", NipVa.LABEL_NAMESPACE))
        add(listOf("l", TYPE, NipVa.LABEL_NAMESPACE))
        add(listOf("client", SkativeClaim.CLIENT))
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = NipVa.KIND, createdAt = createdAt, tags = toTags(), content = note)

    companion object {
        const val TYPE: String = "verifier"

        fun parse(event: NostrEvent): VerifierAttestation? =
            if (event.kind != NipVa.KIND) null else parse(NipVa.parse(event))

        fun parse(attestation: NipVa.Attestation?): VerifierAttestation? {
            if (attestation == null) return null
            if (attestation.tagValue("type") != TYPE) return null
            if (attestation.revoked) return null
            val spot = attestation.tagValue("spot")?.takeIf { it.isNotBlank() } ?: return null
            val owner = attestation.subject?.takeIf { HEX64.matches(it) } ?: return null
            return VerifierAttestation(spotId = spot, ownerPubkey = owner.normaliseHex(), note = attestation.content)
        }

        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
    }
}

/**
 * The pubkeys whose `type` = `verifier` attestations this build trusts
 * (decisions v0.2 §12).
 *
 * Pinned in the source rather than fetched, because a list of trusted signers
 * that can be changed over the wire is not a list of trusted signers. Adding
 * or rotating one means shipping a release, and a reader can check the value
 * below against the one the tool prints -- which is the whole point.
 *
 * The ceremony happened on 2026-09-09 (§21e): `tools/verify/verify.mjs key`
 * generated the secret half into `~/.skative-verifier/verifier-key.hex`
 * (0700/0600, never in this repo, never printed) and printed the public half,
 * which is [MAINTAINER] below. Everything that key signs -- §12's ownership
 * fallback for a business with no domain, §21d's "Qualified" and "DBS" -- is
 * one person saying "I checked this, on this date, this way", and the note
 * travels in the event's content so anyone can read what was checked.
 *
 * [PLACEHOLDER] is kept as the thing a pinned key must never be: sixty-four
 * zeros can never verify a Schnorr signature, so a build that has not had its
 * ceremony has [isConfigured] false and the claim screen says so, rather than
 * showing a button that cannot work.
 */
object SkativeVerifiers {

    /**
     * Sixty-four zeros: not a usable key, kept so an unconfigured build is
     * recognisably unconfigured rather than accidentally trusting something.
     */
    const val PLACEHOLDER: String = "0000000000000000000000000000000000000000000000000000000000000000"

    /**
     * The project maintainer's verifier pubkey, from the 2026-09-09 ceremony
     * (§21e). npub1tlcahu4tnedk0ee4rzdtu87st8klhxd07grf26raupse6806ltds.
     *
     * A **fifth** pinned key, separate from the release key (§8), the project
     * key (§13a) and the calendar key (§18b), for the same reason those are
     * separate from each other: it signs claims about people and places, it is
     * used by hand from a laptop, and it must be rotatable on its own.
     */
    const val MAINTAINER: String = "5ff1dbf2ab9e5b67e735189abe1fd059edfb99aff20695687de0619d1dfafadb"

    /**
     * Where a business with no website asks to be verified by hand.
     *
     * The key exists (§21e) but no public address for it does yet, and an
     * invented one would send a shop owner's e-mail into the void. So the
     * screen says the honest thing instead of a plausible-looking address.
     */
    const val contact: String =
        "no public address is published yet — ask whoever gave you this build (decisions-v0.2 §21e)"

    /**
     * Every key this build trusts to issue a verifier attestation. A second
     * verifier (Skateboard GB, if they will) is another entry here, later.
     */
    val pinned: List<String> = listOf(MAINTAINER)

    /** Whether any real verifier key has been pinned into this build yet. */
    val isConfigured: Boolean get() = pinned.any { it != PLACEHOLDER && HEX64_LOWER.matches(it) }

    fun isPinned(pubkey: String): Boolean =
        isConfigured && pinned.any { it.equals(pubkey.trim(), ignoreCase = true) && it != PLACEHOLDER }

    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
}

/**
 * `https://<domain>/.well-known/skative.json`:
 * `{ "pubkeys": ["<hex>"], "spots": ["<spot id>", ...] }` (decisions v0.2 §12).
 *
 * Anything that is not that -- an HTML error page, a redirect's body, an empty
 * response -- parses to an empty document rather than throwing. The caller
 * then reports "no file found", which is the truth a shop owner needs to hear.
 */
data class WellKnownSkative(
    val pubkeys: List<String> = emptyList(),
    val spots: List<String> = emptyList(),
    /**
     * The `brands` array of §17, read here for one reason: a brand listing is
     * claimed through *this* flow, and the natural place for a brand's domain
     * to name the listing it speaks for is `brands` rather than `spots`.
     *
     * Parsed by [WellKnownSponsored] rather than again here, so one file has
     * one reader of that key.
     */
    val brands: List<String> = emptyList(),
) {

    fun claims(pubkey: String): Boolean = pubkeys.any { it.equals(pubkey.trim(), ignoreCase = true) }

    /**
     * Whether the document covers [spotId].
     *
     * An empty `spots` list covers everything the claimant names: a shop with
     * one address should not have to enumerate itself, and listing the pubkey
     * is already the assertion. A document that *does* list spots is taken at
     * its word and covers only those.
     */
    fun covers(spotId: String): Boolean =
        (spots.isEmpty() && brands.isEmpty()) ||
            spots.any { it == spotId } ||
            brands.any { it.equals(spotId.trim(), ignoreCase = true) }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        fun parse(text: String?): WellKnownSkative = try {
            val root = json.parseToJsonElement(text.orEmpty()) as? JsonObject ?: JsonObject(emptyMap())
            WellKnownSkative(
                pubkeys = strings(root["pubkeys"]).map { it.lowercase() },
                spots = strings(root["spots"]),
                brands = WellKnownSponsored.parse(text).brands,
            )
        } catch (_: Exception) {
            WellKnownSkative()
        }

        private fun strings(element: kotlinx.serialization.json.JsonElement?): List<String> =
            (element as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
    }
}

/** What a verification came back with. */
enum class OwnershipStatus {
    /** The document names this pubkey, and the domain is one the spot already had. */
    VERIFIED,

    /** The domain is not one this spot has ever been associated with. */
    MISMATCH,

    /** No file, or a file that does not name this claimant or this spot. */
    UNVERIFIED,
}

/** A status and the sentence to put in front of a rider. */
data class OwnershipResult(val status: OwnershipStatus, val reason: String)

/**
 * Checking an [OwnershipClaim] (decisions v0.2 §12).
 *
 * The load-bearing rule is the order of the two checks. The domain is compared
 * against a website the spot *already* carried -- from the shipped seed, or
 * from a record older than the claim -- **before** anything is fetched. Take
 * that away and the scheme is worthless: anyone could publish a spot record
 * naming a domain they control, then host a file at it saying they own the
 * park.
 *
 * The fetch is a lambda so the rule can be tested without a network and
 * without pointing a test at somebody's real domain.
 */
object OwnershipVerifier {

    suspend fun verify(
        claim: OwnershipClaim,
        claimantPubkey: String,
        /**
         * The website the spot carried before the claim: the seeded one, or
         * the one on a record older than the claim. Never the claimant's own
         * newer record.
         */
        knownWebsite: String?,
        fetch: suspend (String) -> String?,
    ): OwnershipResult {
        val expected = knownWebsite?.let { OwnershipClaim.normaliseDomain(it) }?.takeIf { it.isNotBlank() }
            ?: return OwnershipResult(
                OwnershipStatus.MISMATCH,
                "This spot has no website on record, so there is no domain to check a claim against. " +
                    "Ask a Skative verifier instead.",
            )
        if (expected != claim.domain) {
            return OwnershipResult(
                OwnershipStatus.MISMATCH,
                "This spot's website is $expected, and the claim names ${claim.domain}. " +
                    "The domain has to be the one the spot already had.",
            )
        }

        val document = fetch(claim.wellKnownUrl())
            ?: return OwnershipResult(
                OwnershipStatus.UNVERIFIED,
                "No file found at ${claim.wellKnownUrl()}. Upload it and try again.",
            )
        val parsed = WellKnownSkative.parse(document)
        if (!parsed.claims(claimantPubkey)) {
            return OwnershipResult(
                OwnershipStatus.UNVERIFIED,
                "That file does not list this key. Check the pubkey in it matches the one shown here.",
            )
        }
        if (!parsed.covers(claim.spotId)) {
            return OwnershipResult(
                OwnershipStatus.UNVERIFIED,
                "That file lists other spots, but not ${claim.spotId}. Add it to \"spots\" and try again.",
            )
        }
        return OwnershipResult(OwnershipStatus.VERIFIED, "Verified against ${claim.domain}.")
    }
}
