package dev.forgesworn.skative.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * How much of a stranger's answer this device is willing to hold in memory.
 *
 * Three fetches reached out to hosts the rider never chose -- a domain named
 * in a spot record, a Lightning provider, somebody's NIP-05 server -- and read
 * the whole body with `string()` before anything could look at its length. A
 * host that answers a three-hundred-byte question with a gigabyte was answered
 * by an OutOfMemoryError.
 */
class BoundedBodyTest {

    private val server = MockWebServer()
    private val client = OkHttpClient()

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fetch(maxBytes: Long): String? =
        client.newCall(Request.Builder().url(server.url("/x")).get().build()).execute().use { response ->
            BoundedBody.read(response, maxBytes)
        }

    @Test
    fun `a document inside the cap comes back whole`() {
        server.enqueue(MockResponse().setBody("""{"names":{"rider":"aa"}}"""))

        assertEquals("""{"names":{"rider":"aa"}}""", fetch(maxBytes = 1024))
    }

    @Test
    fun `a body that will not stop is read up to the cap and no further`() {
        server.enqueue(MockResponse().setBody("x".repeat(200_000)))

        val body = fetch(maxBytes = 4096)

        assertEquals(4096, body?.length)
    }

    /**
     * Truncated rather than refused, deliberately. Every caller parses what
     * comes back and treats unparseable as "no answer", so a document that ran
     * past the cap fails at the parse -- the same outcome, without a second
     * failure mode to get wrong.
     */
    @Test
    fun `what comes back past the cap is not valid JSON, which is how the caller finds out`() {
        server.enqueue(MockResponse().setBody("""{"names":{"rider":"""" + "a".repeat(50_000) + """"}}"""))

        val body = fetch(maxBytes = 1024)

        assertTrue(body != null && !body.endsWith("}"))
    }
}
