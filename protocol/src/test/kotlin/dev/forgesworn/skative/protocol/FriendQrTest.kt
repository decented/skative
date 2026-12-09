package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FriendQrTest {

    private val alice = KeyGen.randomSigner()
    private val bob = KeyGen.randomSigner()

    @Test
    fun `both sides derive the same secret`() {
        val fromAlice = FriendQr.sharedSecret(alice.secretKeyHex().hexToBytes(), bob.pubkeyHex)
        val fromBob = FriendQr.sharedSecret(bob.secretKeyHex().hexToBytes(), alice.pubkeyHex)

        assertEquals(fromAlice, fromBob)
        assertEquals(64, fromAlice.length)
        // And it is the same secret the signer exposes.
        assertEquals(fromAlice, alice.sharedSecretHex(bob.pubkeyHex))
    }

    @Test
    fun `a third party derives a different secret`() {
        val mallory = KeyGen.randomSigner()
        assertNotEquals(
            FriendQr.sharedSecret(alice.secretKeyHex().hexToBytes(), bob.pubkeyHex),
            FriendQr.sharedSecret(mallory.secretKeyHex().hexToBytes(), bob.pubkeyHex),
        )
    }

    @Test
    fun `the secret is not the NIP-44 conversation key`() {
        // Same ECDH point, different derivation: sha256 here, HKDF-extract with
        // NIP-44's salt there. Conflating them would cross the two protocols.
        assertNotEquals(
            FriendQr.sharedSecret(alice.secretKeyHex().hexToBytes(), bob.pubkeyHex),
            alice.conversationKey(bob.pubkeyHex).toHex(),
        )
    }

    @Test
    fun `a payload round trips through the Signet format`() {
        val payload = FriendQrPayload.create(alice.pubkeyHex, name = "Ripper")
        assertEquals(
            """{"pubkey":"${alice.pubkeyHex}","nonce":"${payload.nonce}","info":{"name":"Ripper"}}""",
            payload.encode(),
        )
        assertEquals(payload, FriendQrPayload.parse(payload.encode()))
        assertEquals(64, payload.nonce.length)
    }

    @Test
    fun `a payload without a name round trips`() {
        val payload = FriendQrPayload.create(alice.pubkeyHex)
        assertEquals("""{"pubkey":"${alice.pubkeyHex}","nonce":"${payload.nonce}"}""", payload.encode())
        assertEquals(payload, FriendQrPayload.parse(payload.encode()))
    }

    @Test
    fun `nonces differ between scans`() {
        val nonces = List(20) { FriendQrPayload.create(alice.pubkeyHex).nonce }
        assertEquals(20, nonces.toSet().size)
    }

    @Test
    fun `Signet's extra contact fields are tolerated and not surfaced`() {
        val parsed = FriendQrPayload.parse(
            """{"pubkey":"${alice.pubkeyHex}","nonce":"${"0".repeat(64)}",""" +
                """"info":{"name":"Ripper","mobile":"07700900000","childPubkeys":["${bob.pubkeyHex}"]}}""",
        )
        assertEquals(alice.pubkeyHex, parsed!!.pubkey)
        assertEquals("Ripper", parsed.name)
    }

    @Test
    fun `malformed payloads parse to null`() {
        val nonce = "0".repeat(64)
        listOf(
            "",
            "not json",
            "[]",
            """{"nonce":"$nonce"}""",
            """{"pubkey":"nothex","nonce":"$nonce"}""",
            """{"pubkey":"${alice.pubkeyHex}"}""",
            """{"pubkey":"${alice.pubkeyHex}","nonce":"short"}""",
            """{"pubkey":"${alice.pubkeyHex}","nonce":"${"z".repeat(64)}"}""",
            """{"pubkey":"${alice.pubkeyHex}","nonce":"${"0".repeat(200)}"}""",
        ).forEach { assertNull(FriendQrPayload.parse(it), "expected null for $it") }
    }

    @Test
    fun `an oversized payload is refused before it is parsed`() {
        val huge = """{"pubkey":"${alice.pubkeyHex}","nonce":"${"0".repeat(64)}","info":{"name":"${"x".repeat(9000)}"}}"""
        assertNull(FriendQrPayload.parse(huge))
    }

    @Test
    fun `a scanned payload agrees with the scanner on the secret`() {
        val shown = FriendQrPayload.create(bob.pubkeyHex, "Bob")
        val scanned = FriendQrPayload.parse(shown.encode())!!
        assertTrue(
            FriendQr.sharedSecret(alice.secretKeyHex().hexToBytes(), scanned) ==
                bob.sharedSecretHex(alice.pubkeyHex),
        )
    }
}
