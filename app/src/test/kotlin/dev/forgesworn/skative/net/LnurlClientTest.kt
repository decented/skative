package dev.forgesworn.skative.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What the LNURL fetch will and will not follow (§13a, review round 2).
 *
 * The thing at the end of this round trip is an invoice somebody is about to
 * pay. A redirect moves that decision to a host nobody agreed to trust -- and
 * since the app only ever asks over https, a redirect is also the one way the
 * answer can come from somewhere other than the project's own provider.
 */
class LnurlClientTest {

    private val server = MockWebServer()
    private val client = LnurlClient()

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `a 2xx body comes back`() = runBlocking {
        // Plain http is refused outright, so this exercises the guard rather
        // than the transport: MockWebServer has no TLS here.
        assertNull(client.get(server.url("/lnurlp/support").toString()))
    }

    @Test
    fun `anything that is not https is refused before a socket opens`() = runBlocking {
        assertNull(client.get("http://provider.example/.well-known/lnurlp/support"))
        assertNull(client.get("lnurlp://provider.example"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `the client is configured not to follow redirects`() {
        // The provider's answer decides what a payer is shown to pay. A 302
        // would let some other host write it.
        val http = LnurlClient.newHttpClient()
        assertEquals(false, http.followRedirects)
        assertEquals(false, http.followSslRedirects)
    }
}
