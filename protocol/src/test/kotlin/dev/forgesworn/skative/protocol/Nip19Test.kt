package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Vectors verbatim from NIP-19
 * (https://github.com/nostr-protocol/nips/blob/master/19.md).
 */
class Nip19Test {

    // NIP-19's own worked example. Verified independently against a from-scratch
    // Python bech32 reference decoder rather than trusted by eye.
    private val npub = "npub10elfcs4fr0l0r8af98jlmgdh9c8tcxjvz9qkw038js35mp4dma8qzvjptg"
    private val npubHex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"

    private val nsec = "nsec1vl029mgpspedva04g90vltkh6fvh240zqtv9k0t9af8935ke9laqsnlfe5"
    private val nsecHex = "67dea2ed018072d675f5415ecfaed7d2597555e202d85b3d65ea4e58d2d92ffa"

    @Test
    fun `decodes the NIP-19 npub vector`() {
        assertEquals(npubHex, Nip19.decodeNpub(npub))
    }

    @Test
    fun `encodes the NIP-19 npub vector`() {
        assertEquals(npub, Nip19.encodeNpub(npubHex))
    }

    @Test
    fun `decodes the NIP-19 nsec vector`() {
        assertEquals(nsecHex, Nip19.decodeNsec(nsec))
    }

    @Test
    fun `encodes the NIP-19 nsec vector`() {
        assertEquals(nsec, Nip19.encodeNsec(nsecHex))
    }

    @Test
    fun `note round trips an event id`() {
        // A real relay-published event id (see NostrEventTest's vector).
        val eventId = "c8acc12a232ea6caedfaaf0c52148635de6ffd312c3f432c6eca11720c102e54"
        val encoded = Nip19.encodeNote(eventId)
        assertEquals(eventId, Nip19.decodeNote(encoded))
    }
}

/**
 * `nevent`, the one TLV form Skative produces (decisions v0.2 §14's "open in
 * another Nostr client").
 *
 * The vector below is checked against the NIP's own rules by round-tripping
 * through the TLV rather than against a third party's string: what matters to
 * a stranger's client is that the id comes back out and the hints are
 * well-formed, and a hand-copied bech32 blob proves neither.
 */
class Nip19NeventTest {

    private val id = "1".repeat(64)
    private val author = "2".repeat(64)

    @Test
    fun `an nevent round-trips its event id`() {
        val encoded = Nip19.encodeNevent(id)
        assertTrue(encoded.startsWith("nevent1"))
        assertEquals(id, Nip19.decodeNeventId(encoded))
    }

    @Test
    fun `the hints do not disturb the id`() {
        val encoded = Nip19.encodeNevent(
            eventIdHex = id,
            relays = listOf("wss://relay.trotters.cc", "wss://nos.lol"),
            authorPubkeyHex = author,
            kind = 22,
        )
        assertEquals(id, Nip19.decodeNeventId(encoded))
    }

    @Test
    fun `relay hints are capped so the URI stays pasteable`() {
        val many = (1..10).map { "wss://relay$it.example" }
        val capped = Nip19.encodeNevent(id, relays = many)
        val three = Nip19.encodeNevent(id, relays = many.take(Nip19.MAX_RELAY_HINTS))
        assertEquals(three, capped)
    }

    @Test
    fun `a repeated relay is one hint`() {
        val once = Nip19.encodeNevent(id, relays = listOf("wss://nos.lol"))
        val twice = Nip19.encodeNevent(id, relays = listOf("wss://nos.lol", "wss://nos.lol"))
        assertEquals(once, twice)
    }

    @Test
    fun `an author that is not a pubkey is dropped rather than encoded wrong`() {
        val withRubbish = Nip19.encodeNevent(id, authorPubkeyHex = "not a pubkey")
        assertEquals(Nip19.encodeNevent(id), withRubbish)
    }

    @Test
    fun `an npub is not an nevent`() {
        assertFailsWith<IllegalArgumentException> { Nip19.decodeNeventId(Nip19.encodeNpub(author)) }
    }

    @Test
    fun `an id that is not 32 bytes is refused`() {
        assertFailsWith<IllegalArgumentException> { Nip19.encodeNevent("abcd") }
    }
}

/**
 * `naddr`, the hand-off form for a replaceable event (NIP-19, decisions-v0.2
 * §14): Skative's claims are kind 30580 and its spots 30581, and editing one
 * publishes a new event under the same coordinate, so the address is the only
 * thing about them that survives an edit.
 */
class Nip19NaddrTest {

    /**
     * NIP-19's own worked example for `naddr`: kind 30023, one relay hint,
     * `d` = "banana".
     *
     * The expected string is not lifted from the NIP -- it publishes no naddr
     * vector -- but computed from NIP-19's TLV layout with the reference
     * BIP-173 bech32 implementation, independently of the code under test.
     * That is what makes it evidence rather than a restatement.
     */
    @Test
    fun `an naddr matches a bech32 encoding computed outside this code`() {
        val encoded = Nip19.encodeNaddr(
            kind = 30023,
            authorPubkeyHex = "32e1827635450ebb3c5a7d12c1f8e7b2b514439ac10a67eef3d9fd9c5c68e245",
            dTag = "banana",
            relays = listOf("wss://relay.nostr.example"),
        )
        assertEquals(
            "naddr1qqrxyctwv9hxzqgewaehxw309aex2mrp0yhxummnw3ezuetcv9khqmr9qgsr9cvzwc652r4m8" +
                "3d86ykplrnm9dg5gwdvzzn8ameanlvut35wy3grqsqqqa28ltj0ky",
            encoded,
        )
    }

    @Test
    fun `a Skative claim address survives the round trip`() {
        val pubkey = "a".repeat(64)
        val dTag = "3f0b7d2e-1e6f-4a44-9d0f-4b2f0e2c9a11"
        val encoded = Nip19.encodeNaddr(
            kind = 30580,
            authorPubkeyHex = pubkey,
            dTag = dTag,
            relays = listOf("wss://relay.trotters.cc", "wss://nos.lol"),
        )
        assertEquals(
            "naddr1qqjrxe3svgmkgvn995ck2dnx956xzdp595ukgvrx956xyvnxxpjnyceevycnzqghwaehxw" +
                "309aex2mrp0yh8gun0w36x2unn9e3kxqgdwaehxw309ahx7uewd3hkcq3q424242424242424242" +
                "424242424242424242424242424242424qxpqqqpmhg3zheea",
            encoded,
        )

        val decoded = Nip19.decodeNaddr(encoded)
        assertEquals(30580, decoded.kind)
        assertEquals(pubkey, decoded.authorPubkeyHex)
        assertEquals(dTag, decoded.dTag)
        assertEquals(listOf("wss://relay.trotters.cc", "wss://nos.lol"), decoded.relays)
        assertEquals("30580:$pubkey:$dTag", decoded.address)
    }

    @Test
    fun `a kind with no d tag and no hints is still addressable`() {
        val encoded = Nip19.encodeNaddr(kind = 30581, authorPubkeyHex = "b".repeat(64), dTag = "")
        assertEquals(
            "naddr1qqqqyg9mhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhwamhvpsgqqqwa6s7muk92",
            encoded,
        )
        val decoded = Nip19.decodeNaddr(encoded)
        assertEquals("", decoded.dTag)
        assertEquals(emptyList(), decoded.relays)
        assertEquals(30581, decoded.kind)
    }

    @Test
    fun `a relay hint that is not ASCII survives the round trip`() {
        // Encoded as US-ASCII, every non-ASCII character became a "?" without
        // a word said, so an internationalised host came out as a hint
        // pointing at a relay that does not exist.
        val hint = "wss://relæ.trotters.cc"
        val decoded = Nip19.decodeNaddr(
            Nip19.encodeNaddr(kind = 30580, authorPubkeyHex = "c".repeat(64), dTag = "d", relays = listOf(hint)),
        )
        assertEquals(listOf(hint), decoded.relays)
    }

    @Test
    fun `naddr hints are capped like nevent hints`() {
        val encoded = Nip19.encodeNaddr(
            kind = 30580,
            authorPubkeyHex = "c".repeat(64),
            dTag = "d",
            relays = listOf("wss://a.example", "wss://b.example", "wss://c.example", "wss://d.example"),
        )
        assertEquals(Nip19.MAX_RELAY_HINTS, Nip19.decodeNaddr(encoded).relays.size)
    }

    @Test
    fun `an nevent is not an naddr and says so`() {
        val nevent = Nip19.encodeNevent("d".repeat(64))
        assertFailsWith<Exception> { Nip19.decodeNaddr(nevent) }
    }
}
