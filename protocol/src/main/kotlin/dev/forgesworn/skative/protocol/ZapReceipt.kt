package dev.forgesworn.skative.protocol

import java.math.BigInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/**
 * The parts of a bolt11 invoice NIP-57 actually binds to.
 *
 * Two of them, and no more. The **amount** lives in the human-readable part --
 * `lnbc210n1...` is 210 nano-BTC -- ahead of the bech32 separator. The
 * **description commitment** lives in the tagged fields of the data part: `h`,
 * the sha256 of the description the invoice was minted for, or `d`, that
 * description in the clear.
 *
 * The second one is why this reads the data part at all. NIP-57's provider
 * mints the invoice with `description_hash` = sha256 of the payer's zap
 * request JSON, so the invoice *commits* to that exact request. Without
 * checking it, the receipt's `description` tag -- the one thing that names who
 * paid -- floats free of the payment it is supposed to prove, and a provider
 * (or anybody who can get one to sign) could pair one payment with another
 * payer's request.
 *
 * Still not a full bolt11 library: the signature and the checksum are not
 * verified here, because neither is the security property. The provider's
 * signature on the *receipt* is what is trusted, and this only reads what that
 * receipt's own invoice committed to.
 */
object Bolt11 {

    /** The bech32 alphabet, which is also how a tagged field's type is spelled. */
    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"

    /** `h`: sha256 of the description. */
    private const val TAG_DESCRIPTION_HASH = 23

    /** `d`: the description itself. */
    private const val TAG_DESCRIPTION = 13

    /** 7 five-bit words of timestamp before the first tagged field. */
    private const val TIMESTAMP_WORDS = 7

    /** A 65-byte recoverable signature, as five-bit words: 520 / 5. */
    private const val SIGNATURE_WORDS = 104

    /** BIP-173's six-word checksum, which this does not verify. */
    private const val CHECKSUM_WORDS = 6

    /** What an invoice committed to about its own description. */
    data class Tags(
        /** The `h` field: sha256 of the description, 32 bytes, or null. */
        val descriptionHash: ByteArray? = null,
        /** The `d` field: the description in the clear, or null. */
        val description: String? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Tags &&
                description == other.description &&
                descriptionHash?.toList() == other.descriptionHash?.toList()

        override fun hashCode(): Int =
            31 * (descriptionHash?.toList()?.hashCode() ?: 0) + (description?.hashCode() ?: 0)
    }

    /**
     * The description commitment out of an invoice's tagged fields.
     *
     * Returns null for anything that will not decode; a malformed invoice is
     * not a contradiction, and the caller treats it as "committed to nothing".
     */
    fun tags(invoice: String?): Tags? = try {
        val words = dataWords(invoice)
        if (words == null) {
            null
        } else {
            var hash: ByteArray? = null
            var text: String? = null
            var i = TIMESTAMP_WORDS
            // A tagged field is type(1) + length(2) + data; the trailing
            // signature is what says there are no more of them.
            while (i + 3 <= words.size && words.size - i > SIGNATURE_WORDS) {
                val type = words[i]
                val length = words[i + 1] * 32 + words[i + 2]
                i += 3
                if (i + length > words.size) break
                val field = words.copyOfRange(i, i + length)
                i += length
                when (type) {
                    TAG_DESCRIPTION_HASH -> if (hash == null && length == 52) hash = fromWords(field)
                    TAG_DESCRIPTION -> if (text == null) text = String(fromWords(field), Charsets.UTF_8)
                }
            }
            if (hash == null && text == null) Tags() else Tags(hash, text)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Whether an invoice's commitment agrees with [description].
     *
     * An invoice that committed to neither is not a contradiction: older
     * providers mint amount-only invoices, and refusing every one of them
     * would break real payments to prove a point.
     */
    fun bindsDescription(descriptionHash: ByteArray?, description: String?, actual: String?): Boolean = when {
        descriptionHash != null ->
            actual != null && Digests.sha256(actual.toByteArray(Charsets.UTF_8)).contentEquals(descriptionHash)
        description != null -> description == actual
        else -> true
    }

    /** The data part as five-bit words, checksum dropped. Null if it will not decode. */
    private fun dataWords(invoice: String?): IntArray? {
        if (invoice.isNullOrEmpty()) return null
        val lower = invoice.lowercase()
        val separator = lower.lastIndexOf('1')
        if (separator < 0) return null
        val data = lower.substring(separator + 1)
        if (data.length <= CHECKSUM_WORDS + TIMESTAMP_WORDS) return null
        val words = IntArray(data.length - CHECKSUM_WORDS)
        for (i in words.indices) {
            val value = CHARSET.indexOf(data[i])
            if (value < 0) return null
            words[i] = value
        }
        return words
    }

    /** Five-bit words to bytes, dropping the trailing partial group as bolt11 does. */
    private fun fromWords(words: IntArray): ByteArray {
        val out = ArrayList<Byte>(words.size * 5 / 8)
        var acc = 0
        var bits = 0
        for (word in words) {
            acc = (acc shl 5) or word
            bits += 5
            while (bits >= 8) {
                bits -= 8
                out.add(((acc shr bits) and 0xff).toByte())
            }
        }
        return out.toByteArray()
    }

    /**
     * Whether an invoice is on Bitcoin mainnet: `lnbc`, and not regtest's
     * `lnbcrt`. [millisats] reads the test networks too; only mainnet money
     * settles anything.
     */
    fun isMainnet(invoice: String?): Boolean {
        val lower = invoice?.lowercase() ?: return false
        return lower.startsWith("lnbc") && !lower.startsWith("lnbcrt")
    }

    /** 1 BTC = 1e8 sat = 1e11 msat. */
    private val MSAT_PER_BTC = BigInteger.valueOf(100_000_000_000L)

    private val MULTIPLIERS: Map<String, BigInteger> = mapOf(
        "" to MSAT_PER_BTC,
        "m" to MSAT_PER_BTC / BigInteger.valueOf(1_000),
        "u" to MSAT_PER_BTC / BigInteger.valueOf(1_000_000),
        "n" to MSAT_PER_BTC / BigInteger.valueOf(1_000_000_000),
    )

    /**
     * Prefixes: mainnet `lnbc`, testnet `lntb`, signet `lntbs`, regtest
     * `lnbcrt`. The longer alternatives come first so `lnbcrt` is not read as
     * `lnbc` followed by an amount of `rt`.
     */
    private val HRP = Regex("^ln(?:bcrt|bc|tbs|tb|sb)(\\d*)([munp]?)$")

    private val MAX = BigInteger.valueOf(Long.MAX_VALUE)

    /**
     * Millisats, or null for an amountless or unreadable invoice.
     *
     * The bech32 data part cannot contain `1` -- it is not in the charset --
     * so the last `1` is the separator and the amount is free to contain
     * digits. Pico-BTC is a tenth of a millisat, so a pico amount that is not
     * a multiple of ten is not a whole number of millisats and is refused
     * rather than rounded, as NIP-57 requires.
     */
    fun millisats(invoice: String?): Long? {
        if (invoice.isNullOrEmpty()) return null
        val separator = invoice.lastIndexOf('1')
        if (separator < 0) return null
        val match = HRP.matchEntire(invoice.lowercase().substring(0, separator)) ?: return null
        val digits = match.groupValues[1]
        if (digits.isEmpty()) return null
        val amount = BigInteger(digits)
        val msat = if (match.groupValues[2] == "p") {
            if (amount.mod(BigInteger.TEN) != BigInteger.ZERO) return null
            amount / BigInteger.TEN
        } else {
            amount * (MULTIPLIERS[match.groupValues[2]] ?: return null)
        }
        return if (msat <= MAX) msat.toLong() else null
    }
}

/**
 * A NIP-57 zap request: kind 9734, signed by the payer and handed to the
 * recipient's LNURL server rather than published to a relay.
 *
 * Skative builds one when a rider or a business taps "Support Skative"
 * (decisions v0.2 §13a) and reads one back out of every receipt it verifies,
 * because the request is the half of the proof that names the payer.
 */
data class ZapRequest(
    /**
     * Who is paying. This is the event's signer, not a tag: the builder does
     * not publish it and [parse] fills it in from the signed event, so a
     * parsed request never loses the one identity that matters.
     */
    val payerPubkey: String,
    /** The `p` tag: who is being zapped. */
    val recipientPubkey: String,
    /** The `amount` tag, in **millisats**. Recommended by NIP-57, not required. */
    val amountMsat: Long? = null,
    /** The `relays` tag: where the provider should publish the receipt. */
    val relays: List<String> = emptyList(),
    /** The `e` tag: a specific event being zapped. */
    val eventId: String? = null,
    /** The `a` tag: an addressable coordinate being zapped, a spot for example. */
    val address: String? = null,
    /** The `lnurl` tag, when the caller has one. */
    val lnurl: String? = null,
    /** The message that travels with the payment, which is the event content. */
    val message: String = "",
) {

    /**
     * The relays go in **one** tag, `["relays", url, url, ...]`, not one tag
     * each and not a nested array -- NIP-57 is explicit about this and wallets
     * have shipped both readings.
     */
    fun toTags(): List<List<String>> = buildList {
        add(listOf("p", recipientPubkey.normaliseHex()))
        eventId?.takeIf { it.isNotBlank() }?.let { add(listOf("e", it.normaliseHex())) }
        address?.takeIf { it.isNotBlank() }?.let { add(listOf("a", it)) }
        val urls = relays.filter { it.isNotBlank() }
        if (urls.isNotEmpty()) add(listOf("relays") + urls)
        amountMsat?.takeIf { it > 0 }?.let { add(listOf("amount", it.toString())) }
        lnurl?.takeIf { it.isNotBlank() }?.let { add(listOf("lnurl", it)) }
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = message)

    companion object {
        /** NIP-57 zap request, from [SkativeKinds]. */
        const val KIND: Int = SkativeKinds.ZAP_REQUEST

        private val HEX_64 = Regex("^[0-9a-fA-F]{64}$")

        /**
         * Never throws. Returns null unless the event is a kind 9734 naming a
         * recipient and at least one relay -- the two things NIP-57 requires of
         * every request. Says nothing about the signature: see [validate].
         */
        fun parse(event: NostrEvent): ZapRequest? = try {
            if (event.kind != KIND) {
                null
            } else {
                val recipient = event.tagValue("p")?.takeIf { HEX_64.matches(it) }
                val relays = event.tags.firstOrNull { it.getOrNull(0) == "relays" }
                    ?.drop(1)?.filter { it.isNotBlank() }.orEmpty()
                if (recipient == null || relays.isEmpty()) {
                    null
                } else {
                    ZapRequest(
                        payerPubkey = event.pubkey.normaliseHex(),
                        recipientPubkey = recipient.normaliseHex(),
                        amountMsat = event.tagValue("amount")?.toLongOrNull()?.takeIf { it > 0 },
                        relays = relays,
                        eventId = event.tagValue("e")?.takeIf { HEX_64.matches(it) }?.normaliseHex(),
                        address = event.tagValue("a"),
                        lnurl = event.tagValue("lnurl"),
                        message = event.content,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }

        /** [parse] plus the payer's signature: NIP-57 Appendix C, structurally. */
        fun validate(event: NostrEvent): Boolean = parse(event) != null && Events.verify(event)
    }
}

/** Why a zap receipt settled nothing. One reason per check, for diagnostics. */
enum class ZapReject {
    /** Not kind 9735. */
    NOT_A_RECEIPT,

    /** The receipt's own id or signature does not check out. */
    BAD_RECEIPT_SIG,

    /** Signed by a provider key the caller does not trust to witness payment. */
    UNTRUSTED_PROVIDER,

    /** Outside the caller's freshness window, in either direction. */
    STALE,

    /** No `description` tag, or what is in it is not a kind 9734 event. */
    NO_ZAP_REQUEST,

    /** The embedded request's signature does not check out. */
    BAD_REQUEST_SIG,

    /** Request and receipt disagree on `p`, or it is not who was expected. */
    RECIPIENT_MISMATCH,

    /** The `P` tag names somebody other than whoever signed the request. */
    PAYER_MISMATCH,

    /** The request zapped an event the receipt does not echo. */
    EVENT_MISMATCH,

    /** No readable bolt11 amount: nothing was witnessed being paid. */
    NO_AMOUNT,

    /** The invoice and the payer's signed request disagree on the amount. */
    AMOUNT_MISMATCH,

    /**
     * The invoice was minted for a different description than the receipt
     * carries: NIP-57's `description_hash` does not cover this request.
     */
    DESCRIPTION_MISMATCH,

    /** Under one satoshi, which is not a contribution anybody meant to make. */
    SUB_SAT,

    /** A testnet, signet or regtest invoice: play money, which supports nothing. */
    NOT_MAINNET,
}

/** What [ZapReceipt.verify] concluded. */
sealed interface ZapVerdict {

    /** The receipt settled [amountMsat] from [payerPubkey], provably. */
    data class Valid(
        val payerPubkey: String,
        val amountMsat: Long,
        /** The id of the embedded kind 9734, which the badge's `receipt` may cite. */
        val requestEventId: String,
        /** The id of the kind 9735 itself. */
        val receiptId: String,
        val createdAt: Long,
    ) : ZapVerdict {
        /** Whole sats, which is what a badge and a total are counted in. */
        val amountSats: Long get() = amountMsat / 1000
    }

    data class Invalid(val reason: ZapReject) : ZapVerdict
}

/**
 * A NIP-57 zap receipt: kind 9735, signed by the recipient's Lightning
 * provider once its invoice was paid, with the payer's signed kind 9734
 * request embedded in its `description` tag.
 *
 * This is the supporter badge's proof (decisions v0.2 §13a), ported from
 * `toll-kit/src/zap-receipt.ts`. One self-contained event names the payer (who
 * signed the request), the recipient (`p`), the settled amount (the bolt11
 * invoice) and the provider that witnessed the payment (who signed the
 * receipt), so anybody can check a business's badge without trusting Skative.
 *
 * The trust anchor is honest and explicit: **a receipt is only as good as the
 * provider key that signed it**, because only that provider knows the invoice
 * was paid. [verify] takes the set the caller trusts; passing null trusts any
 * signer, which is a real position for a client that only wants to display a
 * total but is not a security claim.
 *
 * The amount is bound twice -- to the payer's signed request and to the
 * invoice -- and a disagreement is fatal, so neither side can inflate it. What
 * is *settled* is always the invoice figure, never the payer's self-signed
 * `amount`: the request is a statement of intent that the payer controls.
 */
data class ZapReceipt(
    /** The `p` tag: who was zapped. */
    val recipientPubkey: String? = null,
    /** The `P` tag: who paid, echoed from the request's signer. Optional. */
    val payerPubkey: String? = null,
    /** The `e` tag, echoed from the request. */
    val eventId: String? = null,
    /** The `a` tag, echoed from the request. */
    val address: String? = null,
    /** The invoice that was paid. */
    val bolt11: String? = null,
    /** The payer's signed kind 9734, as JSON. */
    val description: String? = null,
    /** The payment preimage, when the provider includes one. */
    val preimage: String? = null,
) {

    /** What the invoice says was paid, in millisats. */
    val amountMsat: Long? get() = Bolt11.millisats(bolt11)

    /** The kind 9734 out of the `description` tag, or null if it will not read. */
    fun zapRequestEvent(): NostrEvent? = description?.let { parseEventJson(it) }

    fun toTags(): List<List<String>> = buildList {
        recipientPubkey?.takeIf { it.isNotBlank() }?.let { add(listOf("p", it.normaliseHex())) }
        payerPubkey?.takeIf { it.isNotBlank() }?.let { add(listOf("P", it.normaliseHex())) }
        eventId?.takeIf { it.isNotBlank() }?.let { add(listOf("e", it.normaliseHex())) }
        address?.takeIf { it.isNotBlank() }?.let { add(listOf("a", it)) }
        bolt11?.takeIf { it.isNotBlank() }?.let { add(listOf("bolt11", it)) }
        description?.let { add(listOf("description", it)) }
        preimage?.takeIf { it.isNotBlank() }?.let { add(listOf("preimage", it)) }
    }

    fun toUnsigned(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent =
        UnsignedEvent(kind = KIND, createdAt = createdAt, tags = toTags(), content = "")

    companion object {
        /** NIP-57 zap receipt, from [SkativeKinds]. */
        const val KIND: Int = SkativeKinds.ZAP_RECEIPT

        /** Never throws. Structural only: [verify] is what decides anything. */
        fun parse(event: NostrEvent): ZapReceipt? = try {
            if (event.kind != KIND) {
                null
            } else {
                ZapReceipt(
                    recipientPubkey = event.tagValue("p"),
                    payerPubkey = event.tagValue("P"),
                    eventId = event.tagValue("e"),
                    address = event.tagValue("a"),
                    bolt11 = event.tagValue("bolt11"),
                    description = event.tagValue("description"),
                    preimage = event.tagValue("preimage"),
                )
            }
        } catch (_: Exception) {
            null
        }

        /**
         * Whether [receipt] proves a payment to [expectedRecipientPubkey].
         *
         * Order matters: the cheap structural checks first, then the two
         * signatures, then the bindings and the amount. Each failure pins one
         * [ZapReject] so a support screen can say what went wrong.
         *
         * @param trustedProviderPubkeys the LNURL provider keys the caller is
         *   willing to believe. **Null trusts any signer** -- fine for a total
         *   on a public leaderboard, not fine for anything that grants
         *   something.
         * @param maxAgeSeconds freshness window in either direction. Omit to
         *   skip the check: a supporter badge is cumulative and an old receipt
         *   is still a payment, so Skative's own badge computation does not set
         *   one.
         */
        fun verify(
            receipt: NostrEvent,
            expectedRecipientPubkey: String,
            trustedProviderPubkeys: Set<String>? = null,
            now: Long = System.currentTimeMillis() / 1000,
            maxAgeSeconds: Long? = null,
        ): ZapVerdict {
            if (receipt.kind != KIND) return invalid(ZapReject.NOT_A_RECEIPT)
            if (!Events.verify(receipt)) return invalid(ZapReject.BAD_RECEIPT_SIG)
            if (trustedProviderPubkeys != null &&
                trustedProviderPubkeys.none { it.hexEquals(receipt.pubkey) }
            ) {
                return invalid(ZapReject.UNTRUSTED_PROVIDER)
            }
            if (maxAgeSeconds != null && Math.abs(now - receipt.createdAt) > maxAgeSeconds) {
                return invalid(ZapReject.STALE)
            }

            val request = receipt.tagValue("description")?.let { parseEventJson(it) }
            if (request == null || request.kind != ZapRequest.KIND) return invalid(ZapReject.NO_ZAP_REQUEST)
            if (!Events.verify(request)) return invalid(ZapReject.BAD_REQUEST_SIG)

            // Both sides must name the same recipient, and it must be the one
            // asked about: otherwise somebody else's public receipt is a badge.
            val requestRecipient = request.tagValue("p")
            val receiptRecipient = receipt.tagValue("p")
            if (requestRecipient == null || receiptRecipient == null ||
                !requestRecipient.hexEquals(receiptRecipient) ||
                !requestRecipient.hexEquals(expectedRecipientPubkey)
            ) {
                return invalid(ZapReject.RECIPIENT_MISMATCH)
            }

            // The `P` tag is optional; when present NIP-57 binds it to whoever
            // signed the request, so a contradiction is a rewritten receipt.
            val declaredPayer = receipt.tagValue("P")
            if (declaredPayer != null && !declaredPayer.hexEquals(request.pubkey)) {
                return invalid(ZapReject.PAYER_MISMATCH)
            }

            val requestEvent = request.tagValue("e")
            if (requestEvent != null && !requestEvent.hexEquals(receipt.tagValue("e").orEmpty())) {
                return invalid(ZapReject.EVENT_MISMATCH)
            }

            // Settle only what the provider witnessed. The request's `amount`
            // is the payer's own claim: it may cross-check the invoice, it may
            // never stand in for it.
            val invoiceMsat = Bolt11.millisats(receipt.tagValue("bolt11"))
            if (invoiceMsat == null || invoiceMsat <= 0) return invalid(ZapReject.NO_AMOUNT)
            if (!Bolt11.isMainnet(receipt.tagValue("bolt11"))) return invalid(ZapReject.NOT_MAINNET)
            val requestMsat = request.tagValue("amount")?.takeIf { DIGITS.matches(it) }?.toLongOrNull()
            if (requestMsat != null && requestMsat != invoiceMsat) return invalid(ZapReject.AMOUNT_MISMATCH)
            if (invoiceMsat / 1000 == 0L) return invalid(ZapReject.SUB_SAT)

            // NIP-57's binding: the provider minted the invoice with
            // description_hash = sha256 of the payer's request JSON, so the
            // invoice commits to *this* request. Without it the `description`
            // tag -- the only thing naming who paid -- floats free of the
            // payment it proves, and one payment could be paired with another
            // payer's request. An invoice that committed to neither an `h` nor
            // a `d` is a gap rather than a forgery: older providers mint
            // amount-only invoices, and refusing all of them would break real
            // payments to prove a point. An invoice whose tagged fields will
            // not decode at all is not one that committed to nothing: it is
            // one nobody can check, and it is refused.
            val invoiceTags = Bolt11.tags(receipt.tagValue("bolt11"))
                ?: return invalid(ZapReject.DESCRIPTION_MISMATCH)
            if (!Bolt11.bindsDescription(
                    invoiceTags.descriptionHash,
                    invoiceTags.description,
                    receipt.tagValue("description"),
                )
            ) {
                return invalid(ZapReject.DESCRIPTION_MISMATCH)
            }

            return ZapVerdict.Valid(
                payerPubkey = request.pubkey.normaliseHex(),
                amountMsat = invoiceMsat,
                requestEventId = request.id.normaliseHex(),
                receiptId = receipt.id.normaliseHex(),
                createdAt = receipt.createdAt,
            )
        }

        /**
         * What a set of verified receipts adds up to, in whole sats.
         *
         * Deduplicated by receipt id, because the same receipt comes back from
         * every relay it was published to and a cumulative total that counted
         * each copy would be fiction. The millisats are summed before the
         * division so two half-sat payments are not both rounded away.
         */
        fun totalSats(receipts: List<ZapVerdict.Valid>): Long = totalMsat(receipts) / 1000

        /** The same total, in millisats. */
        fun totalMsat(receipts: List<ZapVerdict.Valid>): Long =
            receipts.distinctBy { it.receiptId.lowercase() }.sumOf { it.amountMsat }

        private val DIGITS = Regex("^\\d+$")

        private fun invalid(reason: ZapReject): ZapVerdict = ZapVerdict.Invalid(reason)
    }
}

/** Total parse of an event out of untrusted JSON. Never throws. */
private fun parseEventJson(json: String): NostrEvent? = try {
    NostrEvent.fromJson(Json.parseToJsonElement(json).jsonObject)
} catch (_: Exception) {
    null
}
