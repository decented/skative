package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import java.io.ByteArrayInputStream
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlossomAuthTest {

    private val hash = "a".repeat(64)
    private val other = "b".repeat(64)

    @Test
    fun `an upload token carries t, x and expiration`() {
        val token = BlossomAuth.build(
            verb = BlossomVerb.UPLOAD,
            blobHashes = listOf(hash),
            reason = "Upload a clip",
            createdAt = 1_757_030_400,
        )
        assertEquals(24242, token.kind)
        assertEquals("Upload a clip", token.content)
        assertEquals(
            listOf(
                listOf("t", "upload"),
                listOf("x", hash),
                listOf("expiration", (1_757_030_400 + 240).toString()),
            ),
            token.tags,
        )
    }

    @Test
    fun `get and delete tokens name their own verb`() {
        assertEquals("get", BlossomAuth.build(BlossomVerb.GET, listOf(hash), "Fetch").tagValue("t"))
        assertEquals("delete", BlossomAuth.build(BlossomVerb.DELETE, listOf(hash), "Remove").tagValue("t"))
        assertEquals("list", BlossomAuth.build(BlossomVerb.LIST, listOf(hash), "List").tagValue("t"))
    }

    @Test
    fun `a token may cover several blobs and name its servers`() {
        val token = BlossomAuth.build(
            verb = BlossomVerb.UPLOAD,
            blobHashes = listOf(hash, other),
            reason = "Mirror",
            createdAt = 1_000,
            servers = listOf("https://blossom.primal.net"),
        )
        assertEquals(listOf(hash, other), token.tagValues("x"))
        assertEquals(listOf("https://blossom.primal.net"), token.tagValues("server"))
    }

    @Test
    fun `the lifetime is clamped and hex is normalised`() {
        val long = BlossomAuth.build(BlossomVerb.UPLOAD, listOf(hash.uppercase()), "x", createdAt = 0, lifetimeSeconds = 86_400)
        assertEquals(BlossomAuth.MAX_LIFETIME_SECONDS.toString(), long.tagValue("expiration"))
        assertEquals(hash, long.tagValue("x"))
    }

    @Test
    fun `a token needs at least one well-formed blob hash`() {
        assertFailsWith<IllegalArgumentException> { BlossomAuth.build(BlossomVerb.UPLOAD, emptyList(), "x") }
        assertFailsWith<IllegalArgumentException> { BlossomAuth.build(BlossomVerb.UPLOAD, listOf("beef"), "x") }
    }

    @Test
    fun `the header is standard base64 of the signed event and parses back`() = runTest {
        val signer = KeyGen.randomSigner()
        val event = BlossomAuth.sign(signer, BlossomVerb.UPLOAD, listOf(hash), "Upload a clip", createdAt = 1_757_030_400)

        assertTrue(event.verify())
        val header = BlossomAuth.headerValue(event)
        assertTrue(header.startsWith("Nostr "))

        val decoded = String(Base64.getDecoder().decode(header.removePrefix("Nostr ")), Charsets.UTF_8)
        assertEquals(event.toCompactJson(), decoded)
        assertEquals(event, BlossomAuth.parseHeader(header))
        assertTrue(BlossomAuth.parseHeader(header)!!.verify())
    }

    @Test
    fun `a malformed header parses to null`() {
        listOf("", "Bearer abc", "Nostr", "Nostr !!!!", "Nostr ${Base64.getEncoder().encodeToString("{}".toByteArray())}")
            .forEach { assertNull(BlossomAuth.parseHeader(it), "expected null for '$it'") }
    }

    @Test
    fun `the stream hash matches the byte hash and the known empty-input vector`() {
        val bytes = "kickflip".toByteArray()
        assertEquals(BlossomAuth.sha256(bytes), BlossomAuth.sha256(ByteArrayInputStream(bytes)))

        // NIST's sha256 of the empty string.
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            BlossomAuth.sha256(ByteArrayInputStream(ByteArray(0))),
        )
        // And of "abc".
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            BlossomAuth.sha256("abc".toByteArray()),
        )
    }

    @Test
    fun `a stream longer than the buffer hashes correctly`() {
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        assertEquals(
            BlossomAuth.sha256(bytes),
            BlossomAuth.sha256(ByteArrayInputStream(bytes), bufferSize = 1024),
        )
    }

    @Test
    fun `blob urls are canonical`() {
        assertEquals("https://blossom.primal.net/$hash.mp4", BlossomAuth.blobUrl("https://blossom.primal.net", hash, "mp4"))
        assertEquals("https://blossom.primal.net/$hash.mp4", BlossomAuth.blobUrl("https://blossom.primal.net/", hash, ".mp4"))
        assertEquals("https://blossom.primal.net/$hash", BlossomAuth.blobUrl("https://blossom.primal.net", hash))
        assertEquals("https://blossom.primal.net/$hash", BlossomAuth.blobUrl("https://blossom.primal.net", hash.uppercase(), ""))
        assertFailsWith<IllegalArgumentException> { BlossomAuth.blobUrl("https://x", "beef", "mp4") }
    }

    @Test
    fun `a hash can be read back out of a url`() {
        assertEquals(hash, BlossomAuth.hashFromUrl("https://blossom.primal.net/$hash.mp4"))
        assertEquals(hash, BlossomAuth.hashFromUrl("https://blossom.primal.net/$hash"))
        assertEquals(hash, BlossomAuth.hashFromUrl("https://blossom.primal.net/${hash.uppercase()}.mp4?v=1"))
        assertNull(BlossomAuth.hashFromUrl("https://blossom.primal.net/clip.mp4"))
        assertNull(BlossomAuth.hashFromUrl(""))
    }
}
