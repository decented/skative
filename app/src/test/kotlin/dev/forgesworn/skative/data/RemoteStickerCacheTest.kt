package dev.forgesworn.skative.data

import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.social.OffersRepository
import dev.forgesworn.skative.social.RemoteClaim
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import dev.forgesworn.skative.protocol.Visibility as WireVisibility

/** A friend's encrypted sticker, fetched and opened for the Friends feed (§35 item 2). */
class RemoteStickerCacheTest {

    private val dir: File = Files.createTempDirectory("stickers").toFile()
    private val key = ClipCrypto.randomKey()
    private val frame = ByteArray(700) { (it * 5).toByte() }

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val claim = RemoteClaim(
        address = "30580:${"a".repeat(64)}:claim-1",
        authorPubkey = "a".repeat(64),
        claimId = "claim-1",
        label = null,
        trickId = "kickflip",
        sport = "skate",
        performed = null,
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = "c".repeat(64),
        clipUrl = "https://blossom.example/clip",
        imageUrl = "https://blossom.example/sticker-1",
        contentHash = "b".repeat(64),
        contentKeyHex = key.toHex(),
        createdAt = 1,
    )

    /** Serves [body] for every download, remembering the limits it was asked to keep. */
    private open inner class FakeBlossom(private val body: () -> ByteArray) : BlossomClient() {
        var calls = 0
        var maxBytes: Long? = null
        var requireHttps: Boolean? = null

        override suspend fun download(
            url: String,
            destination: File,
            expectedSha256: String?,
            requireHttps: Boolean,
            maxBytes: Long?,
            onProgress: (Long, Long) -> Unit,
        ): File {
            calls++
            this.maxBytes = maxBytes
            this.requireHttps = requireHttps
            destination.parentFile?.mkdirs()
            destination.writeBytes(body())
            return destination
        }
    }

    @Test
    fun `a held key opens the sticker, within the offers' limits`() = runBlocking {
        val blossom = FakeBlossom { ClipCrypto.encrypt(frame, key) }
        val cache = RemoteStickerCache(dir, blossom)

        val file = assertNotNull(cache.fetch(claim))
        assertContentEquals(frame, file.readBytes())
        assertEquals(OffersRepository.MAX_STICKER_BYTES, blossom.maxBytes, "the sticker cap")
        assertEquals(true, blossom.requireHttps)
        assertEquals(file, cache.cached(claim))
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".blob") }, "no ciphertext left behind")
    }

    @Test
    fun `a blob that fails its GCM tag shows no sticker, and is not fetched again`() = runBlocking {
        val blossom = FakeBlossom {
            ClipCrypto.encrypt(frame, key).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        }
        val cache = RemoteStickerCache(dir, blossom)

        assertNull(cache.fetch(claim))
        assertNull(cache.cached(claim), "no half-decrypted frame at the sticker's name")
        assertNull(cache.fetch(claim))
        assertEquals(1, blossom.calls, "a broken sticker is tried once per process")
    }

    @Test
    fun `a fetch cancelled because the card scrolled away is tried again`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var hang = true
        val blossom = object : FakeBlossom({ ClipCrypto.encrypt(frame, key) }) {
            override suspend fun download(
                url: String,
                destination: File,
                expectedSha256: String?,
                requireHttps: Boolean,
                maxBytes: Long?,
                onProgress: (Long, Long) -> Unit,
            ): File {
                if (hang) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                return super.download(url, destination, expectedSha256, requireHttps, maxBytes, onProgress)
            }
        }
        val cache = RemoteStickerCache(dir, blossom)

        val first = async { cache.fetch(claim) }
        started.await()
        first.cancel()
        runCatching { first.await() }

        hang = false
        val file = assertNotNull(cache.fetch(claim), "the cancelled attempt did not count")
        assertContentEquals(frame, file.readBytes())
    }

    @Test
    fun `an edited claim's new sticker is not served from the old one's cache`() = runBlocking {
        val cache = RemoteStickerCache(dir, FakeBlossom { ClipCrypto.encrypt(frame, key) })
        val edited = claim.copy(imageUrl = "https://blossom.example/sticker-2")

        assertNotEquals(cache.keyFor(claim), cache.keyFor(edited))
        assertNotNull(cache.fetch(claim))
        assertNull(cache.cached(edited), "the old frame is not the edited claim's")
    }
}
