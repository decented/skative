package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The LNURL-pay round trip, without a network (decisions v0.2 §13a).
 *
 * Everything a payment depends on that is not HTTP: turning an address into a
 * URL, reading what a provider will take, building the callback, and reading
 * the invoice back out.
 */
class LnurlPayTest {

    private val payer = LocalSigner("3".repeat(63) + "1")
    private val project = LocalSigner("5".repeat(63) + "1")

    private val params = """
        {"callback":"https://pay.example/lnurlp/api/v1/lnurl/cb/9",
         "minSendable":1000,"maxSendable":100000000,
         "metadata":"[[\"text/plain\",\"Support Skative\"]]",
         "tag":"payRequest","allowsNostr":true,
         "nostrPubkey":"${"a".repeat(64)}"}
    """.trimIndent()

    @Test
    fun `a lightning address becomes the well-known URL, https only`() {
        assertEquals(
            "https://getalby.example/.well-known/lnurlp/skative",
            LnurlPay.payUrl("skative@getalby.example"),
        )
        assertEquals(
            "https://getalby.example/.well-known/lnurlp/skative",
            LnurlPay.payUrl(" skative@GetAlby.Example "),
            "the domain is case-insensitive and the whitespace is a typing artefact",
        )
    }

    @Test
    fun `the local part keeps its case, because a mailbox may care`() {
        assertEquals(
            "https://example.test/.well-known/lnurlp/Skative",
            LnurlPay.payUrl("Skative@example.test"),
        )
    }

    @Test
    fun `what is not an address is not turned into a URL`() {
        assertNull(LnurlPay.payUrl("skative"))
        assertNull(LnurlPay.payUrl("@example.test"))
        assertNull(LnurlPay.payUrl("skative@localhost"))
        assertNull(LnurlPay.payUrl("skative@example.test/../evil"))
        assertNull(LnurlPay.payUrl(""))
    }

    @Test
    fun `the provider's parameters read back, including the nostr half`() {
        val parsed = checkNotNull(LnurlPay.parseParams(params))
        assertEquals("https://pay.example/lnurlp/api/v1/lnurl/cb/9", parsed.callback)
        assertEquals(1_000, parsed.minSendableMsat)
        assertEquals(100_000_000, parsed.maxSendableMsat)
        assertTrue(parsed.allowsNostr)
        assertEquals("a".repeat(64), parsed.nostrPubkey)
        assertTrue(parsed.accepts(21_000))
        assertFalse(parsed.accepts(1))
        assertFalse(parsed.accepts(200_000_000))
    }

    @Test
    fun `an http callback is refused, because the thing at the end of it is a payment`() {
        assertNull(
            LnurlPay.parseParams("""{"callback":"http://pay.example/cb","minSendable":1,"maxSendable":2}"""),
        )
    }

    @Test
    fun `an explicit error, a missing callback and junk all parse to nothing`() {
        assertNull(LnurlPay.parseParams("""{"status":"ERROR","reason":"no such user"}"""))
        assertNull(LnurlPay.parseParams("""{"minSendable":1,"maxSendable":2}"""))
        assertNull(LnurlPay.parseParams("not json"))
        assertNull(LnurlPay.parseParams(null))
        assertNull(
            LnurlPay.parseParams("""{"callback":"https://a.example/cb","minSendable":100,"maxSendable":10}"""),
            "a maximum below the minimum is a provider we cannot reason about",
        )
    }

    @Test
    fun `the callback carries the amount and the payer's signed request`() {
        val parsed = checkNotNull(LnurlPay.parseParams(params))
        val request = payer.signBlocking(
            ZapRequest(
                payerPubkey = payer.pubkeyHex,
                recipientPubkey = project.pubkeyHex,
                amountMsat = 21_000,
                relays = listOf("wss://relay.example"),
            ).toUnsigned(1_800_000_000),
        )
        val url = LnurlPay.callbackUrl(parsed, 21_000, request)
        assertTrue(url.startsWith("https://pay.example/lnurlp/api/v1/lnurl/cb/9?amount=21000&nostr="))
        assertFalse(url.contains('+'), "a space must be %20 in a query value, never a plus")
        assertFalse(url.contains('{'), "the request JSON has to be escaped, not pasted in raw")
        // ...and it decodes back to exactly the event that was signed.
        val encoded = url.substringAfter("nostr=")
        assertEquals(request.toCompactJson(), java.net.URLDecoder.decode(encoded, "UTF-8"))
    }

    @Test
    fun `a provider that does not do nostr is not sent the payer's pubkey`() {
        val plain = checkNotNull(
            LnurlPay.parseParams(
                """{"callback":"https://pay.example/cb","minSendable":1000,"maxSendable":100000}""",
            ),
        )
        val request = payer.signBlocking(
            ZapRequest(payerPubkey = payer.pubkeyHex, recipientPubkey = project.pubkeyHex).toUnsigned(1),
        )
        val url = LnurlPay.callbackUrl(plain, 21_000, request)
        assertEquals("https://pay.example/cb?amount=21000", url)
    }

    @Test
    fun `a callback that already has a query string keeps it`() {
        val withQuery = checkNotNull(
            LnurlPay.parseParams(
                """{"callback":"https://pay.example/cb?id=7","minSendable":1,"maxSendable":100000}""",
            ),
        )
        assertEquals("https://pay.example/cb?id=7&amount=21000", LnurlPay.callbackUrl(withQuery, 21_000))
    }

    @Test
    fun `the invoice reads back out, and only when it is really an invoice`() {
        assertEquals("lnbc210n1pcheque0deadbeef", LnurlPay.parseInvoice("""{"pr":"lnbc210n1pcheque0deadbeef"}"""))
        assertNull(LnurlPay.parseInvoice("""{"pr":"not-an-invoice"}"""))
        assertNull(LnurlPay.parseInvoice("""{"status":"ERROR","reason":"amount too small"}"""))
        assertNull(LnurlPay.parseInvoice("{}"))
        assertNull(LnurlPay.parseInvoice(null))
    }

    @Test
    fun `a provider's refusal is quotable`() {
        assertEquals("amount too small", LnurlPay.parseError("""{"status":"ERROR","reason":"amount too small"}"""))
        assertNull(LnurlPay.parseError("{}"))
    }
}

/**
 * The invoice a provider hands back has to be for the amount that was asked
 * for (§13a, review round 2).
 *
 * The app builds the callback with `amount=<msat>`; nothing checked that the
 * bolt11 that came back said the same. A provider -- or anything that answered
 * in its place -- could hand back an invoice for any figure it liked, and the
 * rider's wallet would show them that figure with the Skative screen still
 * saying 1,000 sats above it.
 */
class LnurlInvoiceAmountTest {

    /** 210 nBTC: 21,000 msat. */
    private val invoice = "lnbc210n1pcheque0deadbeef"

    private fun body(pr: String) = """{"pr":"$pr","routes":[]}"""

    @Test
    fun `an invoice for the requested amount comes back`() {
        assertEquals(invoice, LnurlPay.parseInvoice(body(invoice), expectedMsat = 21_000))
    }

    @Test
    fun `an invoice for a different amount does not`() {
        assertNull(LnurlPay.parseInvoice(body(invoice), expectedMsat = 1_000_000))
        assertNull(LnurlPay.parseInvoice(body("lnbc1m1pcheque"), expectedMsat = 21_000))
    }

    @Test
    fun `an amountless invoice is not an invoice for that amount either`() {
        assertNull(LnurlPay.parseInvoice(body("lnbc1pxxx"), expectedMsat = 21_000))
    }

    @Test
    fun `with no expectation the old behaviour stands`() {
        assertEquals(invoice, LnurlPay.parseInvoice(body(invoice)))
    }
}
