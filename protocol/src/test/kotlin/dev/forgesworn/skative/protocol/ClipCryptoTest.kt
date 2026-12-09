package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipCryptoTest {

    private val key = ClipCrypto.randomKey()

    private fun clip(size: Int): ByteArray = ByteArray(size) { ((it * 31) % 251).toByte() }

    @Test
    fun `a clip round trips`() {
        val plaintext = clip(3_000)
        val blob = ClipCrypto.encrypt(plaintext, key)
        assertContentEquals(plaintext, ClipCrypto.decrypt(blob, key))
    }

    @Test
    fun `round trips across the chunk boundaries`() {
        val chunk = 1024
        // Empty, part chunk, exactly one, one plus a byte, exactly two, and a
        // few chunks with a remainder.
        listOf(0, 1, chunk - 1, chunk, chunk + 1, chunk * 2, chunk * 3 + 7).forEach { size ->
            val plaintext = clip(size)
            val blob = ClipCrypto.encrypt(plaintext, key, chunkSize = chunk)
            assertContentEquals(plaintext, ClipCrypto.decrypt(blob, key), "size $size")
        }
    }

    @Test
    fun `the blob is the header plus a tag per chunk`() {
        val chunk = 1024
        val blob = ClipCrypto.encrypt(clip(chunk * 2 + 10), key, chunkSize = chunk)
        // Three chunks: two full, one of 10 bytes, each with a 16-byte tag.
        assertEquals(ClipCrypto.HEADER_BYTES + (chunk * 2 + 10) + 3 * ClipCrypto.TAG_BYTES, blob.size)
    }

    @Test
    fun `a header claiming an implausible chunk size is refused before anything is allocated`() {
        // The header is the first thing read off a stranger's blob, and its
        // chunk size decides how big a buffer the decryptor reserves. Capped
        // at MAX_CHUNK_SIZE so a hostile header cannot make the phone allocate
        // its way to an OutOfMemoryError.
        val blob = ClipCrypto.encrypt(clip(100), key, chunkSize = 4096)
        val tampered = blob.copyOf()
        // chunkSize lives at offset 5, big-endian: claim 1 GiB.
        tampered[5] = 0x40
        tampered[6] = 0
        tampered[7] = 0
        tampered[8] = 0

        assertFailsWith<ClipCryptoException> { ClipCrypto.parseHeader(tampered) }
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(tampered, key) }
    }

    @Test
    fun `the chunk size cap is four mebibytes`() {
        assertEquals(4 * 1024 * 1024, ClipCrypto.MAX_CHUNK_SIZE)
        assertFailsWith<IllegalArgumentException> {
            ClipCrypto.encrypt(clip(10), key, chunkSize = ClipCrypto.MAX_CHUNK_SIZE + 1)
        }
    }

    @Test
    fun `the header records the parameters`() {
        val baseNonce = ByteArray(8) { it.toByte() }
        val blob = ClipCrypto.encrypt(clip(100), key, baseNonce = baseNonce, chunkSize = 4096)
        val header = ClipCrypto.parseHeader(blob)
        assertEquals(ClipCrypto.VERSION, header.version)
        assertEquals(4096, header.chunkSize)
        assertContentEquals(baseNonce, header.baseNonce)
        assertEquals("SKCL", String(blob.copyOfRange(0, 4)))
    }

    @Test
    fun `nothing of the plaintext survives into the blob`() {
        val plaintext = "kickflip down the twelve".repeat(50).toByteArray()
        val blob = ClipCrypto.encrypt(plaintext, key)
        assertTrue(!String(blob, Charsets.ISO_8859_1).contains("kickflip"))
    }

    @Test
    fun `two encryptions of the same clip differ`() {
        val plaintext = clip(5_000)
        assertTrue(!ClipCrypto.encrypt(plaintext, key).contentEquals(ClipCrypto.encrypt(plaintext, key)))
    }

    @Test
    fun `the wrong key does not decrypt`() {
        val blob = ClipCrypto.encrypt(clip(2_000), key)
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(blob, ClipCrypto.randomKey()) }
    }

    @Test
    fun `a flipped bit anywhere is caught`() {
        val chunk = 512
        val blob = ClipCrypto.encrypt(clip(chunk * 2 + 5), key, chunkSize = chunk)
        // Ciphertext, tag, and header in turn.
        listOf(ClipCrypto.HEADER_BYTES + 3, blob.size - 2, 5, 10).forEach { position ->
            val tampered = blob.copyOf()
            tampered[position] = (tampered[position].toInt() xor 0x01).toByte()
            assertFailsWith<ClipCryptoException>("tampering at $position went unnoticed") {
                ClipCrypto.decrypt(tampered, key)
            }
        }
    }

    @Test
    fun `a truncated blob is caught rather than silently short`() {
        val chunk = 512
        val blob = ClipCrypto.encrypt(clip(chunk * 3), key, chunkSize = chunk)
        // Drop the final chunk entirely: the chunk before it was sealed as
        // "not last", so it cannot be presented as the end of the file.
        val truncated = blob.copyOf(blob.size - (chunk + ClipCrypto.TAG_BYTES))
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(truncated, key) }
        // And a blob cut mid-chunk.
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(blob.copyOf(blob.size - 3), key) }
    }

    @Test
    fun `chunks cannot be reordered`() {
        val chunk = 512
        val sealed = chunk + ClipCrypto.TAG_BYTES
        val blob = ClipCrypto.encrypt(clip(chunk * 3), key, chunkSize = chunk)
        val swapped = blob.copyOf()
        val first = blob.copyOfRange(ClipCrypto.HEADER_BYTES, ClipCrypto.HEADER_BYTES + sealed)
        val second = blob.copyOfRange(ClipCrypto.HEADER_BYTES + sealed, ClipCrypto.HEADER_BYTES + 2 * sealed)
        second.copyInto(swapped, ClipCrypto.HEADER_BYTES)
        first.copyInto(swapped, ClipCrypto.HEADER_BYTES + sealed)
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(swapped, key) }
    }

    @Test
    fun `a blob that is not one of ours is rejected`() {
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(ByteArray(4), key) }
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt("NOPE".toByteArray() + ByteArray(60), key) }
        val blob = ClipCrypto.encrypt(clip(100), key)
        val wrongVersion = blob.copyOf().also { it[4] = 9 }
        assertFailsWith<ClipCryptoException> { ClipCrypto.decrypt(wrongVersion, key) }
    }

    @Test
    fun `a key of the wrong size is refused`() {
        assertFailsWith<IllegalArgumentException> { ClipCrypto.encrypt(clip(10), ByteArray(16)) }
        assertFailsWith<IllegalArgumentException> { ClipCrypto.decrypt(ClipCrypto.encrypt(clip(10), key), ByteArray(16)) }
    }

    @Test
    fun `streaming and in-memory forms agree`() {
        val plaintext = clip(200_000)
        val streamed = ByteArrayOutputStream()
        val nonce = Entropy.bytes(8)
        ClipCrypto.encrypt(ByteArrayInputStream(plaintext), streamed, key, baseNonce = nonce, chunkSize = 4096)
        assertContentEquals(
            ClipCrypto.encrypt(plaintext, key, baseNonce = nonce, chunkSize = 4096),
            streamed.toByteArray(),
        )

        val out = ByteArrayOutputStream()
        ClipCrypto.decrypt(ByteArrayInputStream(streamed.toByteArray()), out, key)
        assertContentEquals(plaintext, out.toByteArray())
    }

    @Test
    fun `a real-sized clip round trips at the default chunk size`() {
        val plaintext = clip(ClipCrypto.CHUNK_SIZE * 2 + 4_321)
        assertContentEquals(plaintext, ClipCrypto.decrypt(ClipCrypto.encrypt(plaintext, key), key))
    }

    // ---- Key delivery --------------------------------------------------

    private val claim = SkativeClaim(
        id = "claim-1",
        sport = "skate",
        trick = "kickflip",
        performed = "2026-09-05",
        clipHash = "a".repeat(64),
        visibility = Visibility.FRIENDS,
        caption = "finally",
    )

    @Test
    fun `the key rumor carries the claim and the key material`() {
        val blobHash = "c".repeat(64)
        val rumor = ClipCrypto.wrapKeyForFriend(claim, key, blobHash, createdAt = 1_757_030_400)

        assertEquals(SkativeClaim.KIND, rumor.kind)
        assertEquals("friends", rumor.tagValue("visibility"))
        // The caption is not in the tags; it moved into the encrypted content.
        assertTrue(!rumor.tags.flatten().contains("finally"))

        val (parsedClaim, clipKey) = ClipCrypto.parseFriendRumor(rumor)!!
        assertEquals(claim, parsedClaim)
        assertEquals(blobHash, clipKey.blobHash)
        assertEquals(key.toHex(), clipKey.keyHex)
        assertEquals("aes-256-gcm", clipKey.algorithm)
        assertEquals(ClipCrypto.CHUNK_SIZE, clipKey.chunkSize)
        assertContentEquals(key, clipKey.key())
    }

    @Test
    fun `a friend opens the wrap and decrypts the clip`() = runTest {
        val rider = KeyGen.randomSigner()
        val friend = KeyGen.randomSigner()

        val plaintext = clip(50_000)
        val blob = ClipCrypto.encrypt(plaintext, key)
        val blobHash = BlossomAuth.sha256(blob)

        val rumor = ClipCrypto.wrapKeyForFriend(claim.copy(clipHash = blobHash), key, blobHash)
        val wrap = Nip59.wrap(rumor, rider, friend.pubkeyHex)

        val (opened, sender) = Nip59.unwrap(wrap, friend)
        assertEquals(rider.pubkeyHex, sender)

        val (friendsClaim, clipKey) = ClipCrypto.parseFriendRumor(opened)!!
        assertEquals("finally", friendsClaim.caption)
        assertEquals(blobHash, clipKey.blobHash)
        assertContentEquals(plaintext, ClipCrypto.decrypt(blob, clipKey.key()))
    }

    @Test
    fun `a malformed key payload parses to null`() {
        listOf(
            "",
            "not json",
            "{}",
            """{"x":"${"c".repeat(64)}"}""",
            """{"key":"${"c".repeat(64)}"}""",
            """{"x":"short","key":"${"c".repeat(64)}"}""",
            """{"x":"${"c".repeat(64)}","key":"short"}""",
        ).forEach { assertNull(ClipCrypto.ClipKey.parse(it), "expected null for $it") }
    }

    @Test
    fun `a rumor missing either half is not a friends rumor`() {
        assertNull(ClipCrypto.parseFriendRumor(claim.toUnsigned(createdAt = 1)))
        assertNull(
            ClipCrypto.parseFriendRumor(
                UnsignedEvent(kind = 1, createdAt = 1, content = ClipCrypto.ClipKey("c".repeat(64), key.toHex()).toJson().toString()),
            ),
        )
    }

    @Test
    fun `the key rumor refuses a bad key or blob hash`() {
        assertFailsWith<IllegalArgumentException> { ClipCrypto.wrapKeyForFriend(claim, ByteArray(16), "c".repeat(64)) }
        assertFailsWith<IllegalArgumentException> { ClipCrypto.wrapKeyForFriend(claim, key, "beef") }
    }
}
