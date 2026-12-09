package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SchnorrTest {

    /**
     * BIP-340 test vector 0, verbatim from
     * https://github.com/bitcoin/bips/blob/master/bip-0340/test-vectors.csv.
     */
    @Test
    fun `matches BIP-340 test vector 0`() {
        val secretKey = "0000000000000000000000000000000000000000000000000000000000000003".hexToBytes()
        val expectedPubkey = "F9308A019258C31049344F85F89D5229B531C845836F99B08601F113BCE036F9".lowercase()
        val message = "0000000000000000000000000000000000000000000000000000000000000000".hexToBytes()
        val auxRand = "0000000000000000000000000000000000000000000000000000000000000000".hexToBytes()
        val expectedSignature = (
            "E907831F80848D1069A5371B402410364BDF1C5F8307B0084C55F1CE2DCA82" +
                "1525F66A4A85EA8B71E482A74F382D2CE5EBEEE8FDB2172F477DF4900D310536C0"
            ).lowercase()

        assertEquals(expectedPubkey, Schnorr.publicKeyHex(secretKey))

        val signature = Schnorr.sign(message, secretKey, auxRand)
        assertEquals(expectedSignature, signature.toHex())
        assertTrue(Schnorr.verify(signature, message, expectedPubkey.hexToBytes()))
    }

    @Test
    fun `sign and verify round trips with random keys`() {
        val secretKey = Entropy.bytes(32)
        val publicKey = Schnorr.publicKey(secretKey)
        val message = Digests.sha256("landed the kickflip".toByteArray())

        val signature = Schnorr.sign(message, secretKey)
        assertTrue(Schnorr.verify(signature, message, publicKey))
    }

    @Test
    fun `verify fails for a different message`() {
        val secretKey = Entropy.bytes(32)
        val publicKey = Schnorr.publicKey(secretKey)
        val message = Digests.sha256("landed the kickflip".toByteArray())
        val otherMessage = Digests.sha256("bailed the kickflip".toByteArray())

        val signature = Schnorr.sign(message, secretKey)
        assertFalse(Schnorr.verify(signature, otherMessage, publicKey))
    }

    @Test
    fun `verify fails for a different public key`() {
        val secretKey = Entropy.bytes(32)
        val otherPublicKey = Schnorr.publicKey(Entropy.bytes(32))
        val message = Digests.sha256("landed the kickflip".toByteArray())

        val signature = Schnorr.sign(message, secretKey)
        assertFalse(Schnorr.verify(signature, message, otherPublicKey))
    }

    @Test
    fun `verify never throws on malformed input`() {
        assertFalse(Schnorr.verify(ByteArray(3), ByteArray(32), ByteArray(32)))
        assertFalse(Schnorr.verify(ByteArray(64), ByteArray(1), ByteArray(32)))
    }

    @Test
    fun `sharedPointX is symmetric between two keypairs`() {
        val secretA = Entropy.bytes(32)
        val secretB = Entropy.bytes(32)
        val publicA = Schnorr.publicKey(secretA)
        val publicB = Schnorr.publicKey(secretB)

        val sharedFromA = Schnorr.sharedPointX(secretA, publicB)
        val sharedFromB = Schnorr.sharedPointX(secretB, publicA)
        assertTrue(sharedFromA.contentEquals(sharedFromB))
    }
}
