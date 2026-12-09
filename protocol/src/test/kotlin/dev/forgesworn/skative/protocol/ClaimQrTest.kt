package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The in-person witness payload (decisions v0.2 section 2, resolution 3): the
 * claimant shows it, the witness scans it, and a vouch is built from it with
 * nothing uploaded anywhere.
 */
class ClaimQrTest {

    private val claimant = KeyGen.randomSigner()

    private val claim = SkativeClaim(
        id = "3f0b7d2e-claim",
        sport = "skate",
        trick = "kickflip",
        context = "ledge",
        modifiers = listOf("switch"),
        label = "Switch Kickflip on a Ledge",
        performed = "2026-09-05",
        clipHash = "b".repeat(64),
        visibility = Visibility.PRIVATE,
    )

    private fun payload() = ClaimQrPayload.of(claim, claimant.pubkeyHex, name = "Rider")

    @Test
    fun `the payload round trips through its text form`() {
        val encoded = payload().encode()

        assertTrue(encoded.startsWith("skative-claim:v1:"))
        assertEquals(payload(), ClaimQrPayload.parse(encoded))
    }

    @Test
    fun `the payload carries the address, hash, label, date and name`() {
        val parsed = ClaimQrPayload.parse(payload().encode())!!

        assertEquals("30580:${claimant.pubkeyHex}:3f0b7d2e-claim", parsed.claimAddress)
        assertEquals(claim.contentHash(), parsed.contentHash)
        assertEquals("Switch Kickflip on a Ledge", parsed.label)
        assertEquals("2026-09-05", parsed.performed)
        assertEquals("Rider", parsed.name)
        assertEquals(claimant.pubkeyHex, parsed.claimantPubkey)
        assertEquals("3f0b7d2e-claim", parsed.claimId)
    }

    @Test
    fun `a payload matches the claim it was made from and nothing else`() {
        val parsed = ClaimQrPayload.parse(payload().encode())!!

        assertTrue(parsed.matches(claim, claimant.pubkeyHex))
        // An edit moves the content hash, which is exactly what must stop a
        // stale witness payload being vouched against the new version.
        assertFalse(parsed.matches(claim.copy(trick = "heelflip"), claimant.pubkeyHex))
        assertFalse(parsed.matches(claim, KeyGen.randomSigner().pubkeyHex))
    }

    @Test
    fun `the parser is lenient and never throws`() {
        assertNull(ClaimQrPayload.parse(""))
        assertNull(ClaimQrPayload.parse("skative-claim:v1:not json"))
        assertNull(ClaimQrPayload.parse("""{"a":"30580:x:y"}"""))
        assertNull(ClaimQrPayload.parse("skative-claim:v2:{}"))
        // A friend code is not a claim code.
        assertNull(ClaimQrPayload.parse(FriendQrPayload.create(claimant.pubkeyHex).encode()))
    }

    @Test
    fun `an address that is not a kind 30580 coordinate is refused`() {
        val text = "skative-claim:v1:" +
            """{"a":"31000:${claimant.pubkeyHex}:x","hash":"${"c".repeat(64)}"}"""
        assertNull(ClaimQrPayload.parse(text))
    }

    @Test
    fun `a hash that is not a sha256 is refused`() {
        val text = "skative-claim:v1:" +
            """{"a":"30580:${claimant.pubkeyHex}:x","hash":"nope"}"""
        assertNull(ClaimQrPayload.parse(text))
    }

    @Test
    fun `looksLikeClaim tells the scan screen which payload it has`() {
        assertTrue(ClaimQrPayload.looksLike(payload().encode()))
        assertTrue(ClaimQrPayload.looksLike("  " + payload().encode() + "\n"))
        assertFalse(ClaimQrPayload.looksLike(FriendQrPayload.create(claimant.pubkeyHex).encode()))
    }

    @Test
    fun `an oversized payload is refused rather than parsed`() {
        val huge = "skative-claim:v1:" + "{\"a\":\"" + "x".repeat(20_000) + "\"}"
        assertNull(ClaimQrPayload.parse(huge))
    }

    @Test
    fun `a payload built round a nonsense address answers null rather than throwing`() {
        // parse() would never make one of these, but nothing stops the rest of
        // the app constructing a payload, and a getter that throws on the scan
        // screen is the worst place for an exception.
        val payload = ClaimQrPayload(claimAddress = "not-an-address", contentHash = "b".repeat(64))
        assertNull(payload.claimantPubkey)
        assertNull(payload.claimId)
    }
}
