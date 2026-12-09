package dev.forgesworn.skative.data

import dev.forgesworn.skative.media.FileHash
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the cache is allowed to call "already downloaded" (§20b).
 *
 * The bug: a download that was cancelled -- the rider swiped off the page, or
 * the ViewModel's scope was cleared -- left a half-written file at the name
 * the cache looks under, and the rule was "any file with bytes in it". So the
 * player was handed a truncated video, played it as a broken file, and no
 * amount of tapping fetch again could fix it, because the fetch returned the
 * broken file straight back.
 *
 * The rule now: a file is only cached if it is whole, and where the claim said
 * what the blob's digest should be, only if it is that blob.
 */
class RemoteClipCacheTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun blob(name: String = "clip.blob", content: String = "a kickflip, encrypted"): File =
        temp.newFile(name).apply { writeText(content) }

    @Test
    fun `a whole file with no digest to check is accepted`() {
        assertTrue(RemoteClipCache.accepts(blob()))
    }

    @Test
    fun `a file of no bytes is not a clip`() {
        assertFalse(RemoteClipCache.accepts(temp.newFile("empty.blob")))
    }

    @Test
    fun `a file that is not there is not a clip`() {
        assertFalse(RemoteClipCache.accepts(File(temp.root, "never-fetched.blob")))
    }

    @Test
    fun `a file with a part beside it is somebody's unfinished download`() {
        val file = blob()
        temp.newFile("clip.blob" + BlossomClient.PART_SUFFIX).writeText("half of it")

        assertFalse(
            RemoteClipCache.accepts(file),
            "a download in flight -- or one that died in flight -- is not a cache hit",
        )
    }

    @Test
    fun `a blob is checked against the digest the claim named`() {
        val file = blob()

        assertTrue(RemoteClipCache.accepts(file, FileHash.sha256(file)))
        assertFalse(
            RemoteClipCache.accepts(file, "ff".repeat(32)),
            "a blob that is not the one the claim named is not the claim's clip",
        )
    }

    // ---- fetchBlob: the one download a claim and a tutorial video share ---------

    /** A Blossom that serves [bytes] for any url, and says what it was asked for. */
    private class ServingBlossom(private val bytes: ByteArray) : BlossomClient() {
        val asked = mutableListOf<Triple<String, Boolean, Long?>>()

        override suspend fun download(
            url: String,
            destination: File,
            expectedSha256: String?,
            requireHttps: Boolean,
            maxBytes: Long?,
            onProgress: (Long, Long) -> Unit,
        ): File {
            asked += Triple(url, requireHttps, maxBytes)
            destination.writeBytes(bytes)
            onProgress(bytes.size.toLong(), bytes.size.toLong())
            return destination
        }
    }

    private fun sha(bytes: ByteArray): String = FileHash.sha256(bytes.inputStream())

    private fun encrypted(plain: ByteArray, key: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ClipCrypto.encrypt(plain.inputStream(), out, key)
        return out.toByteArray()
    }

    @Test
    fun `fetchBlob downloads, decrypts and keeps the plain file under the key it was given`() = runTest {
        val key = ClipCrypto.randomKey()
        val cipher = encrypted("a tutorial".toByteArray(), key)
        val blossom = ServingBlossom(cipher)
        val cache = RemoteClipCache(temp.newFolder("feed"), blossom)

        val path = cache.fetchBlob("abc", sha(cipher), "https://blossom.example/x", key.toHex(), 1_000L)

        assertEquals("a tutorial", File(path).readText())
        assertEquals(listOf<Triple<String, Boolean, Long?>>(Triple("https://blossom.example/x", true, 1_000L)), blossom.asked, "https only, and the caller's ceiling")
        assertEquals(File(path), cache.cached("abc", sha(cipher), encrypted = true))
        assertFalse(File(temp.root, "feed/abc.blob").exists(), "the ciphertext goes once the plain file is in place")
        // A second fetch is a cache hit: nothing is asked of the server again.
        cache.fetchBlob("abc", sha(cipher), "https://blossom.example/x", key.toHex(), 1_000L)
        assertEquals(1, blossom.asked.size)
    }

    @Test
    fun `ciphertext left behind is never handed out as playable, and is fetched again`() = runTest {
        val key = ClipCrypto.randomKey()
        val cipher = encrypted("a tutorial".toByteArray(), key)
        val feed = temp.newFolder("feed")
        // The process died after the download and before the decrypt tidied up.
        File(feed, "abc.blob").writeBytes(cipher)
        val blossom = ServingBlossom(cipher)
        val cache = RemoteClipCache(feed, blossom)

        assertNull(cache.cached("abc", sha(cipher), encrypted = true), "ciphertext is not a video")
        assertEquals(File(feed, "abc.blob"), cache.cached("abc", sha(cipher), encrypted = false), "a clear blob still is")
        val path = cache.fetchBlob("abc", sha(cipher), "https://blossom.example/x", key.toHex(), 1_000L)

        assertEquals("a tutorial", File(path).readText())
        assertEquals(1, blossom.asked.size, "fetched again rather than handed the ciphertext")
    }

    @Test
    fun `evict removes the plain file, the blob and any half-written part`() = runTest {
        val feed = temp.newFolder("feed")
        val names = listOf("k.mp4", "k.blob", "k.mp4" + BlossomClient.PART_SUFFIX, "other.mp4")
        names.forEach { File(feed, it).writeText("x") }

        RemoteClipCache(feed, BlossomClient()).evict("k")

        assertEquals(listOf("other.mp4"), feed.list().orEmpty().toList())
    }

    @Test
    fun `a claim's fetch is fetchBlob with the claim's own cache key, hash, url and key`() = runTest {
        val key = ClipCrypto.randomKey()
        val cipher = encrypted("a kickflip".toByteArray(), key)
        val hash = sha(cipher)
        val claim = RemoteClaim(
            address = "30580:${"a".repeat(64)}:d1", authorPubkey = "a".repeat(64), claimId = "d1", label = null,
            trickId = "kickflip", sport = "skate", performed = null, caption = "", visibility = WireVisibility.FRIENDS,
            clipHash = hash, clipUrl = "https://blossom.example/clip", imageUrl = null, contentHash = "h",
            contentKeyHex = key.toHex(), createdAt = 1,
        )
        val blossom = ServingBlossom(cipher)
        val feed = temp.newFolder("feed")

        val path = RemoteClipCache(feed, blossom).fetch(claim)

        assertEquals("a kickflip", File(path).readText())
        assertEquals(File(feed, "${claim.cacheKey}.mp4").absolutePath, path)
        assertEquals(listOf<Triple<String, Boolean, Long?>>(Triple("https://blossom.example/clip", true, RemoteClipCache.MAX_CLIP_BYTES)), blossom.asked)
        assertFailsWith<java.io.IOException> { RemoteClipCache(feed, blossom).fetch(claim.copy(clipUrl = null, clipHash = hash, address = "30580:b:d2")) }
    }
}
