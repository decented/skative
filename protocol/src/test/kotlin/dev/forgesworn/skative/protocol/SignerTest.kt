package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SignerTest {

    @Test
    fun `random keys are valid scalars and distinct`() {
        val a = KeyGen.random()
        val b = KeyGen.random()
        assertEquals(32, a.size)
        assertTrue(KeyGen.isValidScalar(a))
        assertTrue(KeyGen.isValidScalar(b))
        assertNotEquals(a.toHex(), b.toHex())
    }

    @Test
    fun `zero and curve-order keys are rejected`() {
        assertFalse(KeyGen.isValidScalar(ByteArray(32)))
        // n itself, the curve order: the first scalar that is out of range.
        val n = "fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141".hexToBytes()
        assertFalse(KeyGen.isValidScalar(n))
        assertFailsWith<IllegalArgumentException> { LocalSigner(ByteArray(32)) }
    }

    @Test
    fun `local signer signs a verifiable event`() = runTest {
        val signer = KeyGen.randomSigner()
        val unsigned = UnsignedEvent(kind = 1, createdAt = 1_700_000_000, tags = listOf(listOf("t", "skate")), content = "hello")
        val event = signer.sign(unsigned)

        assertEquals(signer.pubkeyHex, event.pubkey)
        assertEquals(unsigned.id(signer.pubkeyHex), event.id)
        assertEquals(1, event.kind)
        assertTrue(event.verify())
    }

    @Test
    fun `tampering with a signed event breaks verification`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = signer.sign(UnsignedEvent(kind = 1, createdAt = 1_700_000_000, content = "original"))
        assertFalse(event.copy(content = "tampered").verify())
        assertFalse(event.copy(createdAt = event.createdAt + 1).verify())
    }

    @Test
    fun `nip44 round trips between two local signers`() = runTest {
        val alice = KeyGen.randomSigner()
        val bob = KeyGen.randomSigner()

        val ciphertext = alice.nip44Encrypt(bob.pubkeyHex, "kickflip on the third try")
        assertEquals("kickflip on the third try", bob.nip44Decrypt(alice.pubkeyHex, ciphertext))
    }

    @Test
    fun `secret key hex round trips through the constructor`() {
        val signer = KeyGen.randomSigner()
        assertEquals(signer.pubkeyHex, LocalSigner(signer.secretKeyHex()).pubkeyHex)
    }

    @Test
    fun `unsigned event exposes template and rumor json`() {
        val signer = KeyGen.randomSigner()
        val unsigned = UnsignedEvent(kind = 30580, createdAt = 1_700_000_000, tags = listOf(listOf("d", "abc")), content = "")

        val template = unsigned.toTemplateJson()
        assertEquals(setOf("kind", "content", "tags", "created_at"), template.keys)
        assertEquals(unsigned, UnsignedEvent.fromJson(template))

        val (rumor, pubkey) = UnsignedEvent.rumorFromJson(unsigned.toRumorJson(signer.pubkeyHex))
        assertEquals(unsigned, rumor)
        assertEquals(signer.pubkeyHex, pubkey)
    }

    @Test
    fun `a rumor whose id does not match its contents is rejected`() {
        val signer = KeyGen.randomSigner()
        val json = UnsignedEvent(kind = 1, createdAt = 1_700_000_000, content = "one").toRumorJson(signer.pubkeyHex)
        val tampered = kotlinx.serialization.json.buildJsonObject {
            json.forEach { (k, v) -> put(k, v) }
            put("content", kotlinx.serialization.json.JsonPrimitive("two"))
        }
        assertFailsWith<IllegalArgumentException> { UnsignedEvent.rumorFromJson(tampered) }
    }

    @Test
    fun `shared secret is symmetric`() {
        val alice = KeyGen.randomSigner()
        val bob = KeyGen.randomSigner()
        assertEquals(alice.sharedSecretHex(bob.pubkeyHex), bob.sharedSecretHex(alice.pubkeyHex))
    }
}
