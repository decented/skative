package dev.forgesworn.skative.ui.events

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.net.InetAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fetch behind "Fill in from the link": what it will and will not read.
 *
 * The tests reach a local MockWebServer, which the real policy forbids by
 * design, so most pass a policy that allows loopback and nothing else the
 * real one would. One test uses the real default to prove it refuses.
 */
class EventPageFetcherTest {

    private val server = MockWebServer().apply { start() }

    @AfterTest
    fun stop() = server.shutdown()

    /** Loopback is the test server; every other private range stays refused. */
    private fun fetcher(resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }) =
        EventPageFetcher(
            resolver = resolver,
            allowed = { it.isLoopbackAddress || !dev.forgesworn.skative.core.PrivateAddress.isPrivate(it) },
        )

    private fun html(body: String = "<html>ok</html>") =
        MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody(body)

    private fun fetch(url: String, f: EventPageFetcher = fetcher()) = runBlocking { f.fetch(url) }

    @Test
    fun `a page comes back with its text and address`() {
        server.enqueue(html("<html>hello</html>"))
        val result = assertIs<PageFetch.Page>(fetch(server.url("/e/1").toString()))
        assertEquals("<html>hello</html>", result.html)
        assertEquals(server.url("/e/1").toString(), result.finalUrl)
        assertEquals("text/html,application/xhtml+xml;q=0.9", server.takeRequest().getHeader("Accept"))
    }

    @Test
    fun `a redirect is followed and the final address reported`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/moved/here"))
        server.enqueue(html())
        val result = assertIs<PageFetch.Page>(fetch(server.url("/old").toString()))
        assertEquals(server.url("/moved/here").toString(), result.finalUrl)
    }

    @Test
    fun `five redirects are allowed and a sixth is not`() {
        repeat(5) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/r${it + 1}")) }
        server.enqueue(html())
        assertIs<PageFetch.Page>(fetch(server.url("/r0").toString()))

        repeat(6) { server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/s${it + 1}")) }
        server.enqueue(html())
        assertEquals(PageFetch.Failed(PageFetch.Reason.NETWORK), fetch(server.url("/s0").toString()))
    }

    @Test
    fun `only html is accepted`() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/pdf").setBody("%PDF"))
        assertEquals(PageFetch.Failed(PageFetch.Reason.NOT_HTML), fetch(server.url("/a.pdf").toString()))
        server.enqueue(MockResponse().setBody("no type at all"))
        assertEquals(PageFetch.Failed(PageFetch.Reason.NOT_HTML), fetch(server.url("/b").toString()))
    }

    @Test
    fun `an error status is a failure`() {
        server.enqueue(MockResponse().setResponseCode(404).setHeader("Content-Type", "text/html").setBody("gone"))
        assertEquals(PageFetch.Failed(PageFetch.Reason.HTTP_ERROR), fetch(server.url("/x").toString()))
    }

    @Test
    fun `no more than two megabytes are read`() {
        val big = "a".repeat(3 * 1024 * 1024)
        server.enqueue(html(big))
        val result = assertIs<PageFetch.Page>(fetch(server.url("/big").toString()))
        assertEquals(EventPageFetcher.MAX_BYTES.toInt(), result.html.length)
    }

    @Test
    fun `cookies are not kept`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/next").setHeader("Set-Cookie", "a=b; Path=/"))
        server.enqueue(html())
        fetch(server.url("/start").toString())
        server.takeRequest()
        assertNull(server.takeRequest().getHeader("Cookie"))
    }

    @Test
    fun `the page's charset is honoured`() {
        val body = okio.Buffer().write("<html>café</html>".toByteArray(Charsets.ISO_8859_1))
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html; charset=iso-8859-1").setBody(body))
        assertEquals("<html>café</html>", assertIs<PageFetch.Page>(fetch(server.url("/l1").toString())).html)
    }

    @Test
    fun `what is typed becomes an http address or nothing`() {
        assertEquals("https://example.org/e/1", EventPageFetcher.parse("  example.org/e/1 ")?.toString())
        assertEquals("http://example.org/", EventPageFetcher.parse("http://example.org")?.toString())
        assertNull(EventPageFetcher.parse(""))
        assertNull(EventPageFetcher.parse("file:///etc/passwd"))
        assertNull(EventPageFetcher.parse("ftp://example.org/x"))
        assertNull(EventPageFetcher.parse("javascript:alert(1)"))
        assertNull(EventPageFetcher.parse("two words"))
        assertNull(EventPageFetcher.parse("content://contacts/people"))
    }

    // ---- the private-address policy ------------------------------------------

    @Test
    fun `the real policy refuses the local machine without contacting it`() {
        server.enqueue(html())
        val real = EventPageFetcher()
        assertEquals(PageFetch.Failed(PageFetch.Reason.BLOCKED), runBlocking { real.fetch(server.url("/").toString()) })
        assertEquals(0, server.requestCount)
        for (literal in listOf(
            "http://127.0.0.1/", "http://localhost/", "http://192.168.1.1/admin", "http://10.0.0.1/", "http://172.16.5.5/",
            "http://169.254.169.254/latest/meta-data/", "http://[::1]/", "http://[fd00::1]/", "http://[fe80::1]/",
            "http://0.0.0.0/",
            // The same addresses spelled the ways a browser accepts them.
            "http://2130706433/", "http://3232235777/", "http://0177.0.0.1/", "http://0x7f000001/", "http://0300.0250.1.1/",
            "http://localhost./", "http://[::ffff:127.0.0.1]/", "http://[::ffff:c0a8:101]/", "http://evil@127.0.0.1/",
            "http://user:pw@192.168.1.1/", "http://[64:ff9b::c0a8:101]/", "http://[2002:c0a8:101::1]/", "http://100.64.0.1/",
            "http://127.1/", "http://[::]/", "http://[0:0:0:0:0:0:0:1]/",
        )) {
            assertEquals(PageFetch.Failed(PageFetch.Reason.BLOCKED), runBlocking { real.fetch(literal) }, literal)
        }
    }

    @Test
    fun `a name that resolves to a private address is refused`() {
        val table = mapOf("printer.example" to listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))))
        val f = fetcher { host -> table[host] ?: throw java.net.UnknownHostException(host) }
        assertEquals(PageFetch.Failed(PageFetch.Reason.BLOCKED), fetch("http://printer.example/", f))
        // A name that does not resolve at all is a network failure, not a refusal.
        assertEquals(PageFetch.Failed(PageFetch.Reason.NETWORK), fetch("http://unknown.example/", f))
    }

    @Test
    fun `a redirect to the local network is refused`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://192.168.1.1/config"))
        assertEquals(PageFetch.Failed(PageFetch.Reason.BLOCKED), fetch(server.url("/short").toString()))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a redirect to another scheme is refused`() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "file:///etc/passwd"))
        assertEquals(PageFetch.Failed(PageFetch.Reason.BAD_ADDRESS), fetch(server.url("/short").toString()))
        assertTrue(server.requestCount == 1)
        assertNotNull(server.takeRequest())
    }

    @Test
    fun `a name is resolved once, by the connection's own lookup, and the answer is the one checked`() {
        server.enqueue(html())
        var lookups = 0
        val f = fetcher { lookups++; listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) }
        assertIs<PageFetch.Page>(fetch("http://event.example:${server.port}/e", f))
        assertEquals(1, lookups)
    }

    @Test
    fun `a name with one private answer among public ones is never connected to`() {
        val mixed = listOf(
            InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)),
            InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)),
        )
        val strict = EventPageFetcher(resolver = { mixed }, allowed = { !dev.forgesworn.skative.core.PrivateAddress.isPrivate(it) })
        assertEquals(PageFetch.Failed(PageFetch.Reason.BLOCKED), fetch("http://rebind.example:${server.port}/", strict))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a gzip body that inflates past two megabytes is cut at two megabytes`() {
        val bomb = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(ByteArray(8 * 1024 * 1024) { 'a'.code.toByte() }) }
        }.toByteArray()
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html").setHeader("Content-Encoding", "gzip")
                .setBody(okio.Buffer().write(bomb)),
        )
        val result = assertIs<PageFetch.Page>(fetch(server.url("/bomb").toString()))
        assertEquals(EventPageFetcher.MAX_BYTES.toInt(), result.html.length)
    }

    @Test
    fun `the app says who it is and credentials in the link are not sent or kept`() {
        server.enqueue(html())
        val f = EventPageFetcher(
            allowed = { it.isLoopbackAddress },
            userAgent = "Skative/9.9 (Android)",
        )
        val result = assertIs<PageFetch.Page>(fetch("http://user:secret@127.0.0.1:${server.port}/x", f))
        assertEquals("http://127.0.0.1:${server.port}/x", result.finalUrl)
        val request = server.takeRequest()
        assertEquals("Skative/9.9 (Android)", request.getHeader("User-Agent"))
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun `a response with no content type is refused and a missing body is a failure`() {
        server.enqueue(MockResponse().setResponseCode(200))
        assertEquals(PageFetch.Failed(PageFetch.Reason.NOT_HTML), fetch(server.url("/none").toString()))
    }
}
