package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The sponsorship half of `https://<domain>/.well-known/skative.json`
 * (decisions v0.2 §17), the same file §12's ownership flow already reads:
 *
 * ```json
 * {
 *   "pubkeys": ["<hex>"],
 *   "spots": ["osm:way:123456"],
 *   "brands": ["brand:zero-skateboards"],
 *   "sponsored": [{ "pubkey": "<hex>", "level": "am", "brand": "brand:zero-skateboards" }]
 * }
 * ```
 *
 * One file, two readers. `WellKnownSkative` takes the `pubkeys` and `spots`
 * arrays and answers "is this the key that owns this listing"; this takes
 * `brands` and `sponsored` and answers "does this brand say this rider rides
 * for them". They are kept apart because they are believed for different
 * reasons and at different times -- ownership is checked once, against a
 * domain the spot already carried, while §17 has clients re-fetching the
 * sponsored list daily -- and because neither question should be able to break
 * when the other's shape changes.
 *
 * Everything here is lenient in one direction only. A missing array, a
 * truncated file, an HTML error page from a host that serves 404s with a 200:
 * all parse to an empty document, because "no file" is the answer a brand
 * needs to hear and an exception is not. But an entry whose `pubkey` is not
 * sixty-four hex characters is **dropped**, not repaired -- a near-miss key is
 * a rider who is not on the team, and there is no charitable reading of one
 * that does not risk putting a brand's name against a stranger.
 */
data class WellKnownSponsored(
    /** The `brands` array: which brand listings this domain speaks for. */
    val brands: List<String> = emptyList(),
    /** The `sponsored` array, minus anything unreadable. */
    val sponsored: List<Rider> = emptyList(),
    /**
     * The `stockists` array: spot ids of shops the brand says stock it (§17).
     *
     * The brand's own word, which is why it is kept apart from the `carries`
     * a shop publishes about itself. Control of the domain is the proof, so
     * these are the *verified* stockists on a brand's page and the shops'
     * own claims are shown beside them rather than mixed in.
     */
    val stockists: List<String> = emptyList(),
) {

    /** One entry of the `sponsored` array. */
    data class Rider(
        /** Lower-case hex, always sixty-four characters: entries that are not are dropped. */
        val pubkey: String,
        /** One of [SponsorAttestation.LEVELS], or null. */
        val level: String? = null,
        /** The brand this entry is about, when the document says. Null means all of [brands]. */
        val brandId: String? = null,
    )

    /**
     * Whether the document speaks for [brandId].
     *
     * An empty `brands` array covers whatever brand the caller fetched it for:
     * a brand with one label at one domain should not have to enumerate
     * itself, and hosting the file at all is already the assertion. A document
     * that *does* list brands is taken at its word and covers only those.
     */
    fun covers(brandId: String): Boolean =
        brands.isEmpty() || brands.any { it.equals(brandId.trim(), ignoreCase = true) }

    /**
     * What this document says about [pubkey] riding for [brandId], or null.
     *
     * An entry naming no brand applies to every brand the document covers; an
     * entry naming one applies only to that one, because a company with two
     * labels that troubled to distinguish them meant to.
     */
    fun entryFor(pubkey: String, brandId: String): Rider? {
        if (!covers(brandId)) return null
        val wanted = pubkey.trim()
        return sponsored.firstOrNull { entry ->
            entry.pubkey.equals(wanted, ignoreCase = true) &&
                (entry.brandId == null || entry.brandId.equals(brandId.trim(), ignoreCase = true))
        }
    }

    /** Whether the document names [pubkey] as riding for [brandId]. */
    fun sponsors(pubkey: String, brandId: String): Boolean = entryFor(pubkey, brandId) != null

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val HEX64 = Regex("^[0-9a-fA-F]{64}$")

        /** Never throws. Anything that is not the document above is an empty one. */
        fun parse(text: String?): WellKnownSponsored = try {
            val root = json.parseToJsonElement(text.orEmpty()) as? JsonObject ?: JsonObject(emptyMap())
            WellKnownSponsored(
                brands = strings(root["brands"]),
                sponsored = riders(root["sponsored"]),
                stockists = strings(root["stockists"]),
            )
        } catch (_: Exception) {
            WellKnownSponsored()
        }

        private fun strings(element: JsonElement?): List<String> =
            (element as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

        private fun riders(element: JsonElement?): List<Rider> =
            (element as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                ?.mapNotNull { entry ->
                    val pubkey = field(entry, "pubkey")?.takeIf { HEX64.matches(it) }?.normaliseHex()
                    if (pubkey == null) {
                        null
                    } else {
                        Rider(
                            pubkey = pubkey,
                            // An unrecognised level is dropped and the rider
                            // kept: the sponsorship is the fact, the chip is
                            // decoration, and an invented level on somebody's
                            // profile is a brand writing Skative's UI for it.
                            level = field(entry, "level")?.lowercase()
                                ?.takeIf { it in SponsorAttestation.LEVELS },
                            brandId = field(entry, "brand"),
                        )
                    }
                }
                .orEmpty()

        private fun field(entry: JsonObject, name: String): String? =
            (entry[name] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
}
