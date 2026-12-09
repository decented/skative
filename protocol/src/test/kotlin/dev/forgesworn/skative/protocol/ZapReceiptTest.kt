package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Kotlin port of `toll-kit/src/zap-receipt.ts`, checked against that
 * module's own bolt11 vectors and against a receipt built here from real keys:
 * a payer, a Lightning provider, and the Skative project key being zapped.
 */
class ZapReceiptTest {

    private val payer = LocalSigner("3".repeat(63) + "1")
    private val provider = LocalSigner("4".repeat(63) + "1")
    private val project = LocalSigner("5".repeat(63) + "1")
    private val stranger = LocalSigner("6".repeat(63) + "1")

    private val now = 1_800_000_000L

    /**
     * 210 nBTC: 21_000 msat, 21 sats. A data part that decodes -- timestamp,
     * no tagged fields, signature, checksum -- so it committed to nothing.
     */
    private val invoice = "lnbc210n1" + "q".repeat(117)

    private val request = ZapRequest(
        payerPubkey = payer.pubkeyHex,
        recipientPubkey = project.pubkeyHex,
        amountMsat = 21_000,
        relays = listOf("wss://relay.example", "wss://relay.two.example"),
        message = "For the ramps.",
    )

    private fun signedRequest(r: ZapRequest = request): NostrEvent =
        payer.signBlocking(r.toUnsigned(now - 60))

    private fun receiptFor(
        requestEvent: NostrEvent = signedRequest(),
        bolt11: String = invoice,
        createdAt: Long = now - 30,
        signer: LocalSigner = provider,
    ): NostrEvent {
        val receipt = ZapReceipt(
            recipientPubkey = ZapRequest.parse(requestEvent)?.recipientPubkey,
            payerPubkey = requestEvent.pubkey,
            eventId = ZapRequest.parse(requestEvent)?.eventId,
            bolt11 = bolt11,
            description = requestEvent.toCompactJson(),
            preimage = "f".repeat(64),
        )
        return signer.signBlocking(receipt.toUnsigned(createdAt))
    }

    private fun verify(
        receipt: NostrEvent,
        recipient: String = project.pubkeyHex,
        trusted: Set<String>? = setOf(provider.pubkeyHex),
        at: Long = now,
        maxAge: Long? = null,
    ): ZapVerdict = ZapReceipt.verify(receipt, recipient, trusted, at, maxAge)

    private fun reasonOf(verdict: ZapVerdict): ZapReject =
        (verdict as? ZapVerdict.Invalid)?.reason ?: error("expected an invalid verdict, got $verdict")

    // --- bolt11 -------------------------------------------------------------

    @Test
    fun `each multiplier decodes into millisats`() {
        assertEquals(1_000_000L, Bolt11.millisats("lnbc10u1pxxx"))
        assertEquals(100_000_000L, Bolt11.millisats("lnbc1m1pxxx"))
        assertEquals(10_000L, Bolt11.millisats("lnbc100n1pxxx"))
        assertEquals(250_000_000L, Bolt11.millisats("lnbc2500u1pxxx"))
    }

    @Test
    fun `pico-BTC below a whole millisat is refused`() {
        assertEquals(1L, Bolt11.millisats("lnbc10p1pxxx"))
        assertNull(Bolt11.millisats("lnbc1p1pxxx"))
    }

    @Test
    fun `a whole-BTC invoice and an amount with its own digits both decode`() {
        assertEquals(100_000_000_000L, Bolt11.millisats("lnbc11pxxx"))
        assertEquals(2_000_000L, Bolt11.millisats("lnbc20u1pxxx"))
    }

    @Test
    fun `test networks decode and an amountless invoice does not`() {
        assertEquals(1_000_000L, Bolt11.millisats("lntb10u1pxxx"))
        assertEquals(1_000_000L, Bolt11.millisats("lnbcrt10u1pxxx"))
        assertNull(Bolt11.millisats("lnbc1xxx"))
    }

    @Test
    fun `junk decodes to nothing`() {
        assertNull(Bolt11.millisats(null))
        assertNull(Bolt11.millisats(""))
        assertNull(Bolt11.millisats("not-an-invoice"))
        assertNull(Bolt11.millisats("lnbc10x1pxxx"))
    }

    @Test
    fun `an amount too large for a Long is refused rather than wrapped`() {
        assertNull(Bolt11.millisats("lnbc${"9".repeat(30)}1pxxx"))
    }

    // --- the zap request ----------------------------------------------------

    @Test
    fun `a zap request is kind 9734 with a flat relays tag`() {
        assertEquals(9734, ZapRequest.KIND)
        assertEquals(
            listOf(
                listOf("p", project.pubkeyHex),
                listOf("relays", "wss://relay.example", "wss://relay.two.example"),
                listOf("amount", "21000"),
            ),
            request.toTags(),
        )
        assertEquals("For the ramps.", request.toUnsigned(now).content)
    }

    @Test
    fun `a zap request naming an event and a spot carries e and a`() {
        val zapped = request.copy(eventId = "a".repeat(64), address = "30581:${"b".repeat(64)}:osm:way:1")
        assertEquals(listOf("e", "a".repeat(64)), zapped.toTags().first { it[0] == "e" })
        assertEquals(
            listOf("a", "30581:${"b".repeat(64)}:osm:way:1"),
            zapped.toTags().first { it[0] == "a" },
        )
    }

    @Test
    fun `a zap request round-trips through a signed event`() {
        assertEquals(request, ZapRequest.parse(signedRequest()))
    }

    @Test
    fun `a request with no recipient, no relays or the wrong kind is not a zap request`() {
        assertNull(ZapRequest.parse(payer.signBlocking(UnsignedEvent(kind = 1, tags = request.toTags()))))
        val noRecipient = request.toTags().filterNot { it[0] == "p" }
        assertNull(ZapRequest.parse(payer.signBlocking(UnsignedEvent(kind = 9734, tags = noRecipient))))
        val noRelays = request.toTags().filterNot { it[0] == "relays" }
        assertNull(ZapRequest.parse(payer.signBlocking(UnsignedEvent(kind = 9734, tags = noRelays))))
    }

    @Test
    fun `an amount that is not whole millisats is not read`() {
        val tags = request.toTags().map { if (it[0] == "amount") listOf("amount", "21.5") else it }
        val parsed = assertNotNull(ZapRequest.parse(payer.signBlocking(UnsignedEvent(kind = 9734, tags = tags))))
        assertNull(parsed.amountMsat)
    }

    @Test
    fun `validate wants a signature that checks out`() {
        val signed = signedRequest()
        assertTrue(ZapRequest.validate(signed))
        assertTrue(!ZapRequest.validate(signed.copy(createdAt = signed.createdAt + 1)))
    }

    // --- the zap receipt ----------------------------------------------------

    @Test
    fun `a zap receipt is kind 9735 and carries the request in its description`() {
        assertEquals(9735, ZapReceipt.KIND)
        val signed = receiptFor()
        val parsed = assertNotNull(ZapReceipt.parse(signed))
        assertEquals(project.pubkeyHex, parsed.recipientPubkey)
        assertEquals(payer.pubkeyHex, parsed.payerPubkey)
        assertEquals(invoice, parsed.bolt11)
        assertEquals(21_000L, parsed.amountMsat)
        assertEquals(9734, assertNotNull(parsed.zapRequestEvent()).kind)
    }

    @Test
    fun `a good receipt settles the invoice amount`() {
        val signed = receiptFor()
        val verdict = verify(signed)
        assertEquals(
            ZapVerdict.Valid(
                payerPubkey = payer.pubkeyHex,
                amountMsat = 21_000,
                requestEventId = signedRequest().id,
                receiptId = signed.id,
                createdAt = now - 30,
            ),
            verdict,
        )
        assertEquals(21L, (verdict as ZapVerdict.Valid).amountSats)
    }

    @Test
    fun `a null trusted set trusts any provider, a set that omits it does not`() {
        val signed = receiptFor()
        assertTrue(verify(signed, trusted = null) is ZapVerdict.Valid)
        assertEquals(ZapReject.UNTRUSTED_PROVIDER, reasonOf(verify(signed, trusted = setOf(stranger.pubkeyHex))))
    }

    @Test
    fun `an event of another kind is not a receipt`() {
        val notAReceipt = provider.signBlocking(UnsignedEvent(kind = 1, tags = emptyList()))
        assertEquals(ZapReject.NOT_A_RECEIPT, reasonOf(verify(notAReceipt)))
    }

    @Test
    fun `a receipt whose signature does not check out is refused first`() {
        val tampered = receiptFor().let { it.copy(createdAt = it.createdAt + 1) }
        assertEquals(ZapReject.BAD_RECEIPT_SIG, reasonOf(verify(tampered)))
    }

    @Test
    fun `a receipt outside the freshness window is stale in either direction`() {
        assertTrue(verify(receiptFor(createdAt = now - 100), maxAge = 3600) is ZapVerdict.Valid)
        assertEquals(ZapReject.STALE, reasonOf(verify(receiptFor(createdAt = now - 7200), maxAge = 3600)))
        assertEquals(ZapReject.STALE, reasonOf(verify(receiptFor(createdAt = now + 7200), maxAge = 3600)))
        assertTrue(verify(receiptFor(createdAt = now - 7200)) is ZapVerdict.Valid)
    }

    @Test
    fun `a receipt with no readable zap request settles nothing`() {
        val bare = provider.signBlocking(
            UnsignedEvent(kind = 9735, tags = listOf(listOf("p", project.pubkeyHex), listOf("bolt11", invoice))),
        )
        assertEquals(ZapReject.NO_ZAP_REQUEST, reasonOf(verify(bare)))

        val notJson = receiptWithDescription("{not json at all")
        assertEquals(ZapReject.NO_ZAP_REQUEST, reasonOf(verify(notJson)))

        val wrongKind = receiptWithDescription(payer.signBlocking(UnsignedEvent(kind = 1)).toCompactJson())
        assertEquals(ZapReject.NO_ZAP_REQUEST, reasonOf(verify(wrongKind)))
    }

    @Test
    fun `a forged zap request inside a well-signed receipt is caught`() {
        val forged = signedRequest().let { it.copy(content = "I paid much more") }
        assertEquals(ZapReject.BAD_REQUEST_SIG, reasonOf(verify(receiptFor(forged))))
    }

    @Test
    fun `the receipt and the request must name the same recipient`() {
        val signed = receiptFor()
        val moved = retag(signed) { if (it[0] == "p") listOf("p", stranger.pubkeyHex) else it }
        assertEquals(ZapReject.RECIPIENT_MISMATCH, reasonOf(verify(moved)))
    }

    @Test
    fun `a receipt for somebody else is not a zap to the project`() {
        assertEquals(
            ZapReject.RECIPIENT_MISMATCH,
            reasonOf(verify(receiptFor(), recipient = stranger.pubkeyHex)),
        )
    }

    @Test
    fun `a P tag that contradicts who signed the request is refused`() {
        val signed = receiptFor()
        val lying = retag(signed) { if (it[0] == "P") listOf("P", stranger.pubkeyHex) else it }
        assertEquals(ZapReject.PAYER_MISMATCH, reasonOf(verify(lying)))
    }

    @Test
    fun `a receipt with no P tag is still verifiable, the request names the payer`() {
        val signed = receiptFor()
        val stripped = provider.signBlocking(
            UnsignedEvent(9735, signed.createdAt, signed.tags.filterNot { it[0] == "P" }, signed.content),
        )
        val verdict = verify(stripped)
        assertEquals(payer.pubkeyHex, (verdict as ZapVerdict.Valid).payerPubkey)
    }

    @Test
    fun `an invoice that contradicts the signed request is refused`() {
        assertEquals(ZapReject.AMOUNT_MISMATCH, reasonOf(verify(receiptFor(bolt11 = "lnbc420n1pxxx"))))
    }

    @Test
    fun `an invoice minted for a different description is refused`() {
        // BOLT 11's own 2500 uBTC vector, whose `d` field says "1 cup coffee".
        // Whatever the receipt's `description` tag holds, it is not that -- so
        // this invoice was not minted for this payer's request, and pairing
        // the two would let one payment prove somebody else's zap.
        val coffee =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxats" +
                "yp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq7" +
                "7w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
        val matching = request.copy(amountMsat = 250_000_000)
        val receipt = receiptFor(payer.signBlocking(matching.toUnsigned(now - 60)), bolt11 = coffee)
        assertEquals(ZapReject.DESCRIPTION_MISMATCH, reasonOf(verify(receipt)))
    }

    @Test
    fun `an invoice that committed to nothing is still settled`() {
        // Which is the status quo for older providers, and the reason the
        // check is a contradiction test rather than a requirement.
        assertTrue(verify(receiptFor()) is ZapVerdict.Valid)
    }

    @Test
    fun `an invoice whose fields will not decode is refused, not taken as committing to nothing`() {
        assertEquals(
            ZapReject.DESCRIPTION_MISMATCH,
            reasonOf(verify(receiptFor(bolt11 = "lnbc210n1" + "b".repeat(30)))),
        )
    }

    @Test
    fun `a test network invoice settles nothing`() {
        assertEquals(ZapReject.NOT_MAINNET, reasonOf(verify(receiptFor(bolt11 = "lntb210n1" + "q".repeat(117)))))
        assertEquals(ZapReject.NOT_MAINNET, reasonOf(verify(receiptFor(bolt11 = "lnbcrt210n1" + "q".repeat(117)))))
    }

    @Test
    fun `an amountless invoice settles nothing, whatever the request claims`() {
        assertEquals(ZapReject.NO_AMOUNT, reasonOf(verify(receiptFor(bolt11 = "lnbc1pxxx"))))
        assertEquals(ZapReject.NO_AMOUNT, reasonOf(verify(receiptFor(bolt11 = "not-an-invoice"))))
    }

    @Test
    fun `a sub-satoshi zap is not a supporter`() {
        val small = request.copy(amountMsat = 500)
        assertEquals(
            ZapReject.SUB_SAT,
            reasonOf(verify(receiptFor(payer.signBlocking(small.toUnsigned(now - 60)), bolt11 = "lnbc5n1pxxx"))),
        )
    }

    @Test
    fun `a request with no amount is settled by the invoice alone`() {
        val amountless = request.copy(amountMsat = null)
        val verdict = verify(receiptFor(payer.signBlocking(amountless.toUnsigned(now - 60))))
        assertEquals(21_000L, (verdict as ZapVerdict.Valid).amountMsat)
    }

    @Test
    fun `a request that zaps an event the receipt does not echo is refused`() {
        val zapped = request.copy(eventId = "a".repeat(64))
        val signedZap = payer.signBlocking(zapped.toUnsigned(now - 60))
        val receipt = ZapReceipt(
            recipientPubkey = project.pubkeyHex,
            payerPubkey = payer.pubkeyHex,
            eventId = null,
            bolt11 = invoice,
            description = signedZap.toCompactJson(),
        )
        val signed = provider.signBlocking(receipt.toUnsigned(now - 30))
        assertEquals(ZapReject.EVENT_MISMATCH, reasonOf(verify(signed)))
    }

    // --- the cumulative badge ------------------------------------------------

    @Test
    fun `totalSats adds up what was settled`() {
        val one = verify(receiptFor()) as ZapVerdict.Valid
        val two = verify(
            receiptFor(payer.signBlocking(request.copy(amountMsat = 100_000).toUnsigned(now - 90)), "lnbc1u1" + "q".repeat(117)),
        ) as ZapVerdict.Valid
        assertEquals(121L, ZapReceipt.totalSats(listOf(one, two)))
    }

    @Test
    fun `the same receipt off two relays is counted once`() {
        val one = verify(receiptFor()) as ZapVerdict.Valid
        assertEquals(21L, ZapReceipt.totalSats(listOf(one, one.copy())))
    }

    @Test
    fun `nothing settled is nothing supported`() {
        assertEquals(0L, ZapReceipt.totalSats(emptyList()))
    }

    private fun receiptWithDescription(description: String): NostrEvent {
        val tags = listOf(
            listOf("p", project.pubkeyHex),
            listOf("bolt11", invoice),
            listOf("description", description),
        )
        return provider.signBlocking(UnsignedEvent(kind = 9735, createdAt = now - 30, tags = tags))
    }

    /** Re-signs a receipt after rewriting its tags, so only the tag under test changes. */
    private fun retag(event: NostrEvent, edit: (List<String>) -> List<String>): NostrEvent =
        provider.signBlocking(UnsignedEvent(event.kind, event.createdAt, event.tags.map(edit), event.content))
}

/**
 * The invoice's own account of what it was for (review round 2).
 *
 * NIP-57 binds the receipt to the payer's request through the bolt11's
 * `description_hash`: the provider commits to the exact zap-request JSON when
 * it mints the invoice, so the `description` tag on the receipt cannot be
 * swapped for a different payer's request afterwards. Nothing was checking it,
 * which left the receipt's own `description` -- the tag that names who paid --
 * unbound to the payment it was proving.
 *
 * The vectors are BOLT 11's own, cross-checked against an independent decoder.
 */
class Bolt11TaggedFieldsTest {

    /** BOLT 11: 0.02 BTC, description hash, no description. */
    private val withHash =
        "lnbc20m1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqhp58yjmdan79s6qq" +
            "dhdzgynm4zwqd5d7xmw5fk98klysy043l2ahrqscc6gd6ql3jrc5yzme8v4ntcewwz5cnw92tz0pc8qcuu" +
            "fvq7khhr8wpald05e92xw006sq94mg8v2ndf4sefvf9sygkshp5zfem29trqq2yxxz7"

    /** BOLT 11: 2500 uBTC, plain description "1 cup coffee". */
    private val withDescription =
        "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3" +
            "k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4e" +
            "vs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"

    @Test
    fun `the description hash comes out of the tagged fields`() {
        val tags = Bolt11.tags(withHash)
        assertEquals(
            "3925b6f67e2c340036ed12093dd44e0368df1b6ea26c53dbe4811f58fd5db8c1",
            tags?.descriptionHash?.toHex(),
        )
        assertNull(tags?.description)
    }

    @Test
    fun `a plain description comes out as text`() {
        val tags = Bolt11.tags(withDescription)
        assertEquals("1 cup coffee", tags?.description)
        assertNull(tags?.descriptionHash)
    }

    @Test
    fun `the amount still reads, so the two agree about the same invoice`() {
        assertEquals(2_000_000_000L, Bolt11.millisats(withHash))
        assertEquals(250_000_000L, Bolt11.millisats(withDescription))
    }

    @Test
    fun `rubbish yields no fields rather than an exception`() {
        assertNull(Bolt11.tags(""))
        assertNull(Bolt11.tags("not an invoice"))
        assertNull(Bolt11.tags("lnbc20m1"))
        assertNull(Bolt11.tags("lnbc20m1pvjluez!!!!"))
    }

    @Test
    fun `an invoice binds a description hash to exactly one request json`() {
        val json = """{"kind":9734,"content":""}"""
        val hash = Digests.sha256(json.toByteArray())
        assertTrue(Bolt11.bindsDescription(hash, null, json))
        assertFalse(Bolt11.bindsDescription(hash, null, """{"kind":9734,"content":"x"}"""))
    }

    @Test
    fun `an invoice carrying the description itself is compared literally`() {
        assertTrue(Bolt11.bindsDescription(null, "hello", "hello"))
        assertFalse(Bolt11.bindsDescription(null, "hello", "goodbye"))
    }

    @Test
    fun `an invoice that commits to neither cannot contradict anything`() {
        // Older providers mint amount-only invoices. That is a gap, not a
        // forgery, and refusing every one of them would break real payments.
        assertTrue(Bolt11.bindsDescription(null, null, "anything at all"))
    }
}
