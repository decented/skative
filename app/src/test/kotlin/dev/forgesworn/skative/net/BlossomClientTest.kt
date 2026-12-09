package dev.forgesworn.skative.net

import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.KeyGen
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BlossomClientTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val server = MockWebServer()
    private val signer = KeyGen.randomSigner()
    private val client = BlossomClient(OkHttpClient())

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun base(): String = server.url("/").toString().trimEnd('/')

    private fun clipFile(content: String = "a trimmed kickflip"): java.io.File =
        temp.newFile("clip.mp4").apply { writeText(content) }

    @Test fun `optional preflight sends hash mime and length without leaking identity`() = runBlocking {
        val file = clipFile()
        server.enqueue(MockResponse().setResponseCode(200))
        client.checkUpload(file, "video/mp4", base())
        val request = server.takeRequest()
        assertEquals("HEAD", request.method); assertEquals("/upload", request.path)
        assertEquals(BlossomAuth.sha256(file.inputStream()), request.getHeader("X-SHA-256"))
        assertEquals("video/mp4", request.getHeader("X-Content-Type"))
        assertEquals(file.length().toString(), request.getHeader("X-Content-Length"))
        assertEquals(null, request.getHeader("Authorization"))
    }

    @Test fun `preflight size type payment rate and unavailable refusals stop upload`() = runBlocking {
        val file = clipFile()
        for (code in listOf(413, 415, 402, 429, 503)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("X-Reason", "Refused"))
            assertFailsWith<BlossomRefused> { client.checkUpload(file, "video/mp4", base()) }
            server.takeRequest()
        }
    }

    @Test fun `unsupported or unauthenticated optional preflight leaves signed PUT available`() = runBlocking {
        val file = clipFile()
        for (code in listOf(401, 403, 404, 405)) {
            server.enqueue(MockResponse().setResponseCode(code))
            client.checkUpload(file, "video/mp4", base()); assertEquals("HEAD", server.takeRequest().method)
        }
    }

    /**
     * BUD-02, which had no implementation at all until §14's "unpublished
     * means the bytes go too" needed one.
     *
     * The authorisation is the same kind 24242 the upload uses, so a server can
     * check that the key asking to delete is the key that put the blob there.
     */
    @Test
    fun `a delete is authorised by a kind 24242 naming the blob and the verb`() = runBlocking {
        val hash = "b".repeat(64)
        server.enqueue(MockResponse().setResponseCode(200))

        client.delete(hash, base(), signer)

        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/$hash", request.path)
        val token = assertNotNull(BlossomAuth.parseHeader(request.getHeader("Authorization").orEmpty()))
        assertEquals(BlossomAuth.KIND, token.kind)
        assertEquals("delete", token.tagValue("t"))
        assertEquals(hash, token.tagValue("x"))
        assertEquals(signer.pubkeyHex, token.pubkey)
        assertTrue(
            token.tagValue("expiration") != null,
            "a standing grant to delete under the rider's key is not wanted",
        )
    }

    /**
     * The caller only ever wanted the bytes not to be there. A server that has
     * already dropped the blob -- or that never had it, because a mirror did --
     * has given exactly that answer.
     */
    @Test
    fun `a blob the server does not have is a blob that is gone`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"not found"}"""))

        client.delete("b".repeat(64), base(), signer)

        assertEquals("DELETE", server.takeRequest().method)
    }

    @Test
    fun `a server that refuses the delete says so rather than pretending`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"not your blob"}"""))

        assertFailsWith<java.io.IOException> { client.delete("b".repeat(64), base(), signer) }
        Unit
    }

    @Test
    fun `an upload body reports its bytes, ending at the total, and starts again when written again`() {
        val file = clipFile("k".repeat(200 * 1024))
        val reports = mutableListOf<Pair<Long, Long>>()
        val body = CountingFileBody(file, null) { sent, total -> reports += sent to total }

        body.writeTo(okio.Buffer())
        val first = reports.toList()
        body.writeTo(okio.Buffer())
        val second = reports.drop(first.size)

        assertTrue(first.size > 1, "more than one report for 200 KiB: $first")
        assertEquals(first.map { it.first }.sorted(), first.map { it.first }, "never down")
        assertEquals(file.length() to file.length(), first.last())
        assertTrue(first.all { it.second == file.length() })
        assertEquals(first, second, "the second write counts from zero")
    }

    @Test
    fun `an upload reports its progress while the request is sent`() = runBlocking {
        val file = clipFile("k".repeat(200 * 1024))
        val hash = BlossomAuth.sha256(file.readBytes())
        server.enqueue(
            MockResponse().setBody(
                """{"url":"${base()}/$hash.mp4","sha256":"$hash","size":${file.length()},"type":"video/mp4"}""",
            ),
        )
        val sent = mutableListOf<Long>()

        client.upload(file, "video/mp4", signer, base()) { done, _ -> sent += done }

        assertEquals(file.length(), sent.last())
        assertEquals(file.length(), server.takeRequest().bodySize)
    }

    @Test
    fun `an upload is authorised by a signed kind 24242 naming the blob hash`() = runBlocking {
        val file = clipFile()
        val hash = BlossomAuth.sha256(file.readBytes())
        server.enqueue(
            MockResponse().setBody(
                """{"url":"${base()}/$hash.mp4","sha256":"$hash","size":${file.length()},"type":"video/mp4"}""",
            ),
        )

        val descriptor = client.upload(file, "video/mp4", signer, base())

        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/upload", request.path)
        val token = assertNotNull(BlossomAuth.parseHeader(request.getHeader("Authorization").orEmpty()))
        assertEquals(BlossomAuth.KIND, token.kind)
        assertEquals("upload", token.tagValue("t"))
        assertEquals(hash, token.tagValue("x"))
        assertEquals(signer.pubkeyHex, token.pubkey)
        assertEquals(hash, descriptor.sha256)
        assertEquals(file.length(), descriptor.size)
    }

    @Test
    fun `a server that rejects the upload surfaces its status`() {
        val file = clipFile()
        server.enqueue(MockResponse().setResponseCode(401).setBody("no"))

        val failure = runCatching { runBlocking { client.upload(file, "video/mp4", signer, base()) } }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("401"), failure.message.orEmpty())
        val refused = assertIs<BlossomRefused>(failure, "typed, with the status")
        assertEquals(401, refused.code)
        assertEquals(401, BlossomRefused.codeIn(refused.message), "and the code reads back out of the stored text")
    }

    @Test
    fun `a descriptor without a url falls back to the canonical blob location`() = runBlocking {
        val file = clipFile()
        val hash = BlossomAuth.sha256(file.readBytes())
        server.enqueue(MockResponse().setBody("""{"sha256":"$hash"}"""))

        val descriptor = client.upload(file, "video/mp4", signer, base())

        assertEquals(BlossomAuth.blobUrl(base(), hash), descriptor.url)
    }

    @Test
    fun `a descriptor whose sha256 is not the one we uploaded is refused`() {
        val file = clipFile()
        server.enqueue(MockResponse().setBody("""{"sha256":"${"cd".repeat(32)}"}"""))

        val failure = runCatching { runBlocking { client.upload(file, "video/mp4", signer, base()) } }
            .exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("different blob"), failure.message.orEmpty())
    }

    @Test
    fun `a descriptor url that does not name the blob is refused`() {
        val file = clipFile()
        val hash = BlossomAuth.sha256(file.readBytes())
        server.enqueue(MockResponse().setBody("""{"sha256":"$hash","url":"${base()}/somewhere-else.mp4"}"""))

        val failure = runCatching { runBlocking { client.upload(file, "video/mp4", signer, base()) } }
            .exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("does not name the blob"), failure.message.orEmpty())
    }

    @Test
    fun `an https server may not hand back a plain http url`() {
        val hash = "ab".repeat(32)
        val failure = runCatching {
            client.descriptorFor(
                body = """{"sha256":"$hash","url":"http://cdn.example.com/$hash.mp4"}""",
                server = "https://blossom.example.com",
                hash = hash,
                size = 1,
                mimeType = "video/mp4",
            )
        }.exceptionOrNull()

        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("https"), failure.message.orEmpty())
    }

    @Test
    fun `an https url naming the blob is taken as given`() {
        val hash = "ab".repeat(32)
        val descriptor = client.descriptorFor(
            body = """{"sha256":"$hash","url":"https://cdn.example.com/$hash.mp4"}""",
            server = "https://blossom.example.com",
            hash = hash,
            size = 7,
            mimeType = "video/mp4",
        )

        assertEquals("https://cdn.example.com/$hash.mp4", descriptor.url)
        assertEquals(hash, descriptor.sha256)
    }

    @Test
    fun `has reports present, gone and unknown`() = runBlocking {
        val hash = "ab".repeat(32)
        listOf(200, 404, 410, 401, 403, 405).forEach { server.enqueue(MockResponse().setResponseCode(it)) }

        assertEquals(BlobPresence.Present, client.has(hash, base()))
        assertEquals("HEAD", server.takeRequest().method)
        assertEquals(BlobPresence.Gone, client.has(hash, base()))
        assertEquals(BlobPresence.Gone, client.has(hash, base()))
        repeat(3) { assertEquals(BlobPresence.Unknown, client.has(hash, base())) }
    }

    @Test
    fun `has throws on a 5xx or no network`() {
        val hash = "ab".repeat(32)
        server.enqueue(MockResponse().setResponseCode(503))

        listOf(base(), "http://127.0.0.1:1").forEach { at ->
            val failure = runCatching { runBlocking { client.has(hash, at) } }.exceptionOrNull()
            assertIs<java.io.IOException>(failure, "could not ask is not gone")
            assertEquals(at == base(), failure is BlossomHeadFailed, "an HTTP answer, or none at all")
        }
    }

    @Test
    fun `a download that does not hash to what was asked for is refused`() {
        server.enqueue(MockResponse().setBody("someone else's video"))
        val destination = temp.newFile("out.bin").also { it.delete() }

        val failure = runCatching {
            runBlocking {
                client.download(server.url("/blob").toString(), destination, expectedSha256 = "cd".repeat(32))
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertFalse(destination.exists())
        assertFalse(partOf(destination).exists(), "the half that was written is not left lying about")
    }

    @Test
    fun `a download writes the body and reports progress`() = runBlocking {
        val body = "a friend's encrypted clip"
        server.enqueue(MockResponse().setBody(body))
        val destination = temp.newFile("out.bin").also { it.delete() }
        var lastSeen = 0L

        client.download(
            url = server.url("/blob").toString(),
            destination = destination,
            expectedSha256 = BlossomAuth.sha256(body.toByteArray()),
        ) { read, _ -> lastSeen = read }

        assertEquals(body, destination.readText())
        assertEquals(body.length.toLong(), lastSeen)
    }

    @Test
    fun `a body larger than the cap is refused and leaves no file`() {
        // A sticker url is a stranger's instruction to fill this phone's disk.
        server.enqueue(MockResponse().setBody("x".repeat(5_000)))
        val destination = temp.newFile("big.bin").also { it.delete() }

        val failure = runCatching {
            runBlocking {
                client.download(server.url("/blob").toString(), destination, maxBytes = 1_000)
            }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertFalse(destination.exists())
        assertFalse(partOf(destination).exists())
    }

    @Test
    fun `a download the network cuts off leaves nothing a cache would call a clip`() {
        // The bytes that did arrive used to be written straight to the
        // destination, which is the name the clip cache looks under -- and the
        // cache's rule was "a file with bytes in it". So a download the phone
        // lost signal halfway through became a permanently broken clip: every
        // later tap was answered out of the cache with the same half a video.
        // Now the half lives at `<name>.part` and is deleted on the way out.
        server.enqueue(
            MockResponse()
                .setBody("a friend's clip, most of it")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        val destination = temp.newFile("cut-off.bin").also { it.delete() }

        val failure = runCatching {
            runBlocking { client.download(server.url("/blob").toString(), destination) }
        }.exceptionOrNull()

        assertNotNull(failure)
        assertFalse(destination.exists(), "a download that never finished is not a downloaded clip")
        assertFalse(partOf(destination).exists())
    }

    /** Where a download in flight is written: `<name>.part`, beside the destination. */
    private fun partOf(destination: java.io.File): java.io.File =
        java.io.File(destination.parentFile, destination.name + BlossomClient.PART_SUFFIX)

    @Test
    fun `a body inside the cap is written as normal`() = runBlocking {
        val body = "a small sticker"
        server.enqueue(MockResponse().setBody(body))
        val destination = temp.newFile("small.bin").also { it.delete() }

        client.download(server.url("/blob").toString(), destination, maxBytes = 1_000)

        assertEquals(body, destination.readText())
    }
}

/**
 * What a download is allowed to do (review round 2).
 *
 * A Blossom url arrives on an event somebody else signed -- a clip offer, a
 * spot photo, a feed row -- so it is a stranger's instruction to this phone to
 * open a socket and write a file. Three limits keep that honest, and none of
 * them needs a server to test.
 */
class BlossomDownloadPolicyTest {

    private val client = BlossomClient()

    @Test
    fun `an https url is fine when https is required`() {
        client.checkDownloadUrl("https://blossom.example/abc", requireHttps = true)
    }

    @Test
    fun `a plain http url is refused when https is required`() {
        val failure = assertFailsWith<java.io.IOException> {
            client.checkDownloadUrl("http://blossom.example/abc", requireHttps = true)
        }
        assertTrue("http" in failure.message.orEmpty())
    }

    @Test
    fun `so is anything that is not http at all`() {
        for (url in listOf("file:///etc/passwd", "content://media/1", "ftp://x/y", "/data/local/tmp/x")) {
            assertFailsWith<java.io.IOException> { client.checkDownloadUrl(url, requireHttps = true) }
            assertFailsWith<java.io.IOException> { client.checkDownloadUrl(url, requireHttps = false) }
        }
    }

    @Test
    fun `plain http is allowed only where it was not required otherwise`() {
        client.checkDownloadUrl("http://192.168.1.10:3000/abc", requireHttps = false)
    }
}
