package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

/**
 * The official NIP-44 v2 test vectors, verbatim from the `nostr` crate
 * (rust-nostr/nostr, src/nips/nip44/nip44.vectors.json) — the same fixture
 * every NIP-44 implementation cross-checks against.
 *
 * Both halves of it. The positive vectors say the construction is right; the
 * `invalid` half is the one that says a bad MAC, an out-of-range pad, a
 * truncated payload and a public key that is not on the curve are all
 * *refused* — which is the half that matters when the payload came off a
 * relay from somebody who is not a friend.
 */
class Nip44Test {

    private val v2 = run {
        val text = Nip44Test::class.java.getResourceAsStream("/nip44-vectors.json")!!
            .bufferedReader(Charsets.UTF_8)
            .readText()
        Json.parseToJsonElement(text).jsonObject["v2"]!!.jsonObject
    }

    private val vectors = v2["valid"]!!.jsonObject
    private val invalid = v2["invalid"]!!.jsonObject

    @Test
    fun `derives the correct conversation key from a secret and a public key`() {
        for (vector in vectors["get_conversation_key"]!!.jsonArray) {
            val obj = vector.jsonObject
            val sec1 = obj["sec1"]!!.jsonPrimitive.content.hexToBytes()
            val pub2 = obj["pub2"]!!.jsonPrimitive.content.hexToBytes()
            val expected = obj["conversation_key"]!!.jsonPrimitive.content
            assertEquals(expected, Nip44.conversationKey(sec1, pub2).toHex(), "note: ${obj["note"]}")
        }
    }

    @Test
    fun `encrypts and decrypts against the fixed-nonce vectors`() {
        for (vector in vectors["encrypt_decrypt"]!!.jsonArray) {
            val obj = vector.jsonObject
            val sec1 = obj["sec1"]!!.jsonPrimitive.content.hexToBytes()
            val sec2 = obj["sec2"]!!.jsonPrimitive.content.hexToBytes()
            val nonce = obj["nonce"]!!.jsonPrimitive.content.hexToBytes()
            val plaintext = obj["plaintext"]!!.jsonPrimitive.content
            val expectedCiphertext = obj["ciphertext"]!!.jsonPrimitive.content
            val expectedConversationKey = obj["conversation_key"]!!.jsonPrimitive.content

            val pub2 = Schnorr.publicKey(sec2)
            val conversationKey = Nip44.conversationKey(sec1, pub2)
            assertEquals(expectedConversationKey, conversationKey.toHex())

            val ciphertext = Nip44.encrypt(plaintext, conversationKey, nonce)
            assertEquals(expectedCiphertext, ciphertext)
            assertEquals(plaintext, Nip44.decrypt(ciphertext, conversationKey))
        }
    }

    @Test
    fun `matches the published padded-length table`() {
        for (vector in vectors["calc_padded_len"]!!.jsonArray) {
            val pair = vector.jsonArray
            val unpadded = pair[0].jsonPrimitive.int
            val expectedPadded = pair[1].jsonPrimitive.int
            assertEquals(expectedPadded, Nip44.paddedLength(unpadded), "input length $unpadded")
        }
    }

    /**
     * A message long enough to be worth checking the padding does not wrap.
     *
     * This entry of the fixture is not one of the official ones and does not
     * hold together: its `ciphertext_checksum` is empty, so there is no
     * ciphertext to compare against, and the value under `conversation_key`
     * is not a conversation key at all -- it is the **shared point's x
     * coordinate**, the input HKDF-extract turns into the conversation key.
     * (Worked by hand: `sec1 · lift_x(pub2)` has x `7a1ccf5c…`, and
     * `HMAC-SHA256("nip44-v2", that)` is `8b6392db…`. The genuine
     * `get_conversation_key` vectors above agree with this implementation, so
     * it is the fixture entry that is mislabelled, not the derivation.) So it
     * is asserted for what it actually is.
     *
     * What is worth pinning down is the length: a plaintext right up against
     * NIP-44's 65535-byte ceiling round-trips byte-exactly, and this entry's
     * own `letter` × `repeat` -- 65535 two-byte characters, so 131070 bytes --
     * is refused rather than trimmed. Sending half a message is worse than
     * sending none.
     */
    @Test
    fun `a message the length of the whole allowance round trips`() {
        for (vector in vectors["encrypt_decrypt_long_msg"]!!.jsonArray) {
            val obj = vector.jsonObject
            val sec1 = obj["sec1"]!!.jsonPrimitive.content.hexToBytes()
            val pub2 = obj["pub2"]!!.jsonPrimitive.content.hexToBytes()
            val nonce = obj["nonce"]!!.jsonPrimitive.content.hexToBytes()
            val letter = obj["letter"]!!.jsonPrimitive.content
            val repeat = obj["repeat"]!!.jsonPrimitive.int

            assertEquals(
                obj["conversation_key"]!!.jsonPrimitive.content,
                Schnorr.sharedPointX(sec1, pub2).toHex(),
                "the fixture's \"conversation_key\" here is the shared point x",
            )
            val conversationKey = Nip44.conversationKey(sec1, pub2)

            val bytesPerLetter = letter.toByteArray(Charsets.UTF_8).size
            val asManyAsFit = letter.repeat(65535 / bytesPerLetter)
            val ciphertext = Nip44.encrypt(asManyAsFit, conversationKey, nonce)
            assertEquals(asManyAsFit, Nip44.decrypt(ciphertext, conversationKey))

            if (repeat * bytesPerLetter > 65535) {
                assertFails("$repeat x $letter is past NIP-44's ceiling and must not be silently trimmed") {
                    Nip44.encrypt(letter.repeat(repeat), conversationKey, nonce)
                }
            }
        }
    }

    // ---- the invalid half ---------------------------------------------------

    /**
     * A secret key outside the curve's order, and a public key that is not on
     * the curve at all -- three of the fixture's eight are points on the
     * *twist*, of order 3, 13 and 3319, which is how a peer smuggles out a few
     * bits of your secret key if the multiplication goes ahead anyway.
     */
    @Test
    fun `refuses to derive a conversation key from a key that is not one`() {
        val cases = invalid["get_conversation_key"]!!.jsonArray
        assertTrue(cases.size >= 8, "the fixture's negative key vectors are all read")
        for (vector in cases) {
            val obj = vector.jsonObject
            val sec1 = obj["sec1"]!!.jsonPrimitive.content.hexToBytes()
            val pub2 = obj["pub2"]!!.jsonPrimitive.content.hexToBytes()
            assertFails("${obj["note"]}") { Nip44.conversationKey(sec1, pub2) }
        }
    }

    /** A bad MAC and a bad pad are refused, not decrypted into something. */
    @Test
    fun `refuses a payload whose MAC or padding does not hold up`() {
        val cases = invalid["decrypt"]!!.jsonArray
        assertTrue(cases.size >= 5, "the fixture's negative decrypt vectors are all read")
        for (vector in cases) {
            val obj = vector.jsonObject
            val conversationKey = obj["conversation_key"]!!.jsonPrimitive.content.hexToBytes()
            val ciphertext = obj["ciphertext"]!!.jsonPrimitive.content
            assertFails("${obj["note"]}") { Nip44.decrypt(ciphertext, conversationKey) }
        }
    }

    /**
     * The two length rules, from both ends.
     *
     * An empty message is not a message and 65536 bytes is past the ceiling,
     * so neither is encryptable; and a payload shorter than a version byte, a
     * nonce, one padded block and a MAC cannot be a NIP-44 payload whatever
     * it decodes to.
     */
    @Test
    fun `refuses a plaintext or a payload of an impossible length`() {
        val conversationKey = ByteArray(32) { 0x11 }

        for (length in invalid["encrypt_msg_lengths"]!!.jsonArray.map { it.jsonPrimitive.int }) {
            assertFails("a plaintext of $length bytes") {
                Nip44.encrypt("a".repeat(length), conversationKey)
            }
            assertFails("padding $length bytes") { Nip44.pad(ByteArray(length)) }
        }

        for (length in invalid["decrypt_msg_lengths"]!!.jsonArray.map { it.jsonPrimitive.int }) {
            val payload = java.util.Base64.getEncoder().encodeToString(ByteArray(length))
            assertFails("a payload of $length bytes") { Nip44.decrypt(payload, conversationKey) }
        }
    }
}
