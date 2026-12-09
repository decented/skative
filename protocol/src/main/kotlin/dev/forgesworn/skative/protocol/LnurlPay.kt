package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * The first half of an LNURL-pay round trip: what the provider says it will
 * take.
 *
 * [allowsNostr] and [nostrPubkey] are the NIP-57 half. A provider that says
 * `allowsNostr` will embed a payer's signed kind 9734 in the receipt it later
 * signs -- which is the whole basis of the supporter badge, so a provider that
 * does not is a provider whose payments prove nothing about who made them.
 */
data class LnurlPayParams(
    val callback: String,
    val minSendableMsat: Long,
    val maxSendableMsat: Long,
    val metadata: String? = null,
    val allowsNostr: Boolean = false,
    /** The key the provider will sign receipts with, when it declares one. */
    val nostrPubkey: String? = null,
) {
    /** Whether [amountMsat] is inside what this provider will accept. */
    fun accepts(amountMsat: Long): Boolean = amountMsat in minSendableMsat..maxSendableMsat
}

/** Why an LNURL-pay step got nowhere. One reason per failure, for the screen to say. */
enum class LnurlReject {
    /** Not a Lightning address, and not something this build can turn into a URL. */
    NOT_AN_ADDRESS,

    /** The provider's JSON was missing, unreadable, or an explicit `status: ERROR`. */
    BAD_RESPONSE,

    /** The provider will not take an amount this size. */
    AMOUNT_OUT_OF_RANGE,

    /** No bolt11 came back. */
    NO_INVOICE,
}

/**
 * LNURL-pay, the parts that are pure (decisions v0.2 §13a).
 *
 * The project runs no server, so paying it means talking to whatever provider
 * hosts its Lightning address: resolve `name@domain` to
 * `https://domain/.well-known/lnurlp/name`, read what it will accept, call
 * back with an amount and the payer's signed zap request, and hand the
 * returned bolt11 to whatever wallet the payer has.
 *
 * Everything here is string and JSON work with no network in it, so the whole
 * round trip can be exercised in a unit test; the HTTP is the app's.
 *
 * Two rules worth stating:
 *
 * - **https only**. LNURL over http is an invoice anybody on the path can
 *   rewrite, and the thing at the end of it is a payment;
 * - the callback may already carry a query string, so parameters are appended
 *   with the right separator rather than a hopeful `?`.
 */
object LnurlPay {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * `name@domain` as it is written on a screen.
     *
     * Deliberately strict about the shape and deliberately silent about
     * whether the domain exists: this is a parser, and reachability is the
     * network's answer to give.
     */
    private val ADDRESS = Regex("^([A-Za-z0-9._%+-]{1,64})@([A-Za-z0-9.-]{1,253}\\.[A-Za-z]{2,})$")

    private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

    /** The well-known URL for a Lightning address, or null if it is not one. */
    fun payUrl(address: String): String? {
        val match = ADDRESS.matchEntire(address.trim()) ?: return null
        val (name, domain) = match.destructured
        return "https://${domain.lowercase()}/.well-known/lnurlp/$name"
    }

    /** Never throws. Returns null for anything that is not usable LNURL-pay JSON. */
    fun parseParams(body: String?): LnurlPayParams? = try {
        val root = body?.let { json.parseToJsonElement(it) as? JsonObject }
        val status = root?.get("status")?.jsonPrimitive?.contentOrNull
        val callback = root?.get("callback")?.jsonPrimitive?.contentOrNull
        val min = root?.get("minSendable")?.jsonPrimitive?.longOrNull
        val max = root?.get("maxSendable")?.jsonPrimitive?.longOrNull
        if (root == null || status.equals("ERROR", ignoreCase = true) ||
            callback.isNullOrBlank() || !callback.startsWith("https://") || min == null || max == null || max < min
        ) {
            null
        } else {
            LnurlPayParams(
                callback = callback,
                minSendableMsat = min,
                maxSendableMsat = max,
                metadata = root["metadata"]?.jsonPrimitive?.contentOrNull,
                // Providers spell this both ways in the wild; either is a yes.
                allowsNostr = root["allowsNostr"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true,
                nostrPubkey = root["nostrPubkey"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { HEX_64.matches(it) }?.normaliseHex(),
            )
        }
    } catch (_: Exception) {
        null
    }

    /**
     * The callback URL for [amountMsat], carrying the payer's signed zap
     * request when the provider said it would take one.
     *
     * The request is sent only to a provider that advertised `allowsNostr`.
     * Sending it to one that did not would put the payer's signed statement --
     * with their pubkey in it -- on a server that has no use for it, which is
     * a needless disclosure of who is paying.
     */
    fun callbackUrl(
        params: LnurlPayParams,
        amountMsat: Long,
        zapRequest: NostrEvent? = null,
        lnurl: String? = null,
    ): String {
        val separator = if (params.callback.contains('?')) "&" else "?"
        val query = buildList {
            add("amount=$amountMsat")
            if (params.allowsNostr && zapRequest != null) {
                add("nostr=" + encode(zapRequest.toCompactJson()))
            }
            lnurl?.takeIf { it.isNotBlank() }?.let { add("lnurl=" + encode(it)) }
        }
        return params.callback + separator + query.joinToString("&")
    }

    /**
     * The bolt11 out of a callback response, or null if there is not one.
     *
     * [expectedMsat] is the amount that was asked for. An invoice for anything
     * else is refused: the app builds the callback with `amount=<msat>` and
     * shows the rider that figure, so an invoice for a different one would
     * have the screen saying one thing and the wallet another. Omitted only
     * where no amount was requested.
     */
    fun parseInvoice(body: String?, expectedMsat: Long? = null): String? = try {
        val root = body?.let { json.parseToJsonElement(it) as? JsonObject }
        val status = root?.get("status")?.jsonPrimitive?.contentOrNull
        if (root == null || status.equals("ERROR", ignoreCase = true)) {
            null
        } else {
            root["pr"]?.jsonPrimitive?.contentOrNull?.takeIf { invoice ->
                val msat = Bolt11.millisats(invoice)
                msat != null && (expectedMsat == null || msat == expectedMsat)
            }
        }
    } catch (_: Exception) {
        null
    }

    /** The provider's own words when it refuses, so a screen can quote them. */
    fun parseError(body: String?): String? = try {
        val root = body?.let { json.parseToJsonElement(it) as? JsonObject }
        root?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    /**
     * Percent-encoding for a query value.
     *
     * `URLEncoder` is form encoding, not URL encoding: it turns a space into
     * `+`, which is wrong inside a query *value* that a provider will feed
     * straight into a JSON parser. So the unreserved set of RFC 3986 is kept
     * and everything else is escaped by byte.
     */
    private fun encode(value: String): String = buildString {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val char = byte.toInt().toChar()
            if (char.isLetterOrDigit() && char.code < 128 || char in "-_.~") {
                append(char)
            } else {
                append('%').append("%02X".format(byte.toInt() and 0xFF))
            }
        }
    }
}
