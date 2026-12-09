package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.PrivateAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** What fetching an event's page came to. */
sealed interface PageFetch {
    /** The page's text and the address it finally came from, after redirects. */
    data class Page(val html: String, val finalUrl: String) : PageFetch

    data class Failed(val reason: Reason) : PageFetch

    enum class Reason { BAD_ADDRESS, BLOCKED, NOT_HTML, HTTP_ERROR, NETWORK }
}

/**
 * Fetching the page an event's link points at, for "Fill in from the link"
 * (docs/plans/2026-10-05-paste-a-link-event.md).
 *
 * The page is a stranger's and so is what it redirects to, so the rules are
 * tight: http or https only; a ten-second budget for the whole thing, not per
 * hop; at most five redirects, each followed here by hand so every hop is
 * checked; HTML only; and no more than two megabytes read. No cookies are
 * kept, and a host that resolves to the rider's own network is never
 * contacted -- the check is made on the resolved addresses, once up front and
 * again by the client's own DNS, so a name that changes its answer between the
 * two still does not get through.
 *
 * Runs only when the rider taps the button; nothing calls it on paste.
 */
class EventPageFetcher(
    /** Name to addresses. Injected so the private-address check can be tested without a network. */
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** Whether an address may be contacted. Only a test replaces this, to reach a local server. */
    private val allowed: (InetAddress) -> Boolean = { !PrivateAddress.isPrivate(it) },
    /** Who is asking. A page host that blocks "okhttp/4.12.0" is common, and an app should say what it is. */
    private val userAgent: String = "Skative (Android)",
    base: OkHttpClient = OkHttpClient(),
) {
    /**
     * Hosts the client's DNS refused. OkHttp wraps what its DNS throws, so the
     * reason for a failed call is read from here rather than from the exception.
     */
    private val refused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val guardedDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addresses = resolver(hostname)
            if (addresses.isEmpty() || !addresses.all(allowed)) {
                refused += hostname
                throw UnknownHostException("blocked: $hostname")
            }
            return addresses
        }
    }

    private val client: OkHttpClient = base.newBuilder()
        .dns(guardedDns)
        .followRedirects(false)
        .followSslRedirects(false)
        // A system proxy would resolve the name itself and bypass the guard.
        .proxy(java.net.Proxy.NO_PROXY)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES)
        .build()

    suspend fun fetch(typed: String): PageFetch = withContext(Dispatchers.IO) {
        var url: HttpUrl = parse(typed) ?: return@withContext PageFetch.Failed(PageFetch.Reason.BAD_ADDRESS)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
        for (hop in 0..MAX_REDIRECTS) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return@withContext PageFetch.Failed(PageFetch.Reason.NETWORK)
            // Only a literal address is checked up front: OkHttp does not ask its
            // DNS about "192.168.1.1", so this is the only place that is caught.
            // A name is checked by the client's own DNS on the connection it
            // makes -- one lookup, so there is nothing to rebind between, and
            // none that can run past the time budget before the call starts.
            if (isLiteral(url.host) && !(canonicalAddress(url.host) && publicHost(url.host))) {
                return@withContext PageFetch.Failed(PageFetch.Reason.BLOCKED)
            }
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml;q=0.9")
                .get()
                .build()
            val outcome = try {
                client.newBuilder().callTimeout(remaining, TimeUnit.NANOSECONDS).build()
                    .newCall(request).execute().use { response -> step(response, url) }
            } catch (e: java.io.IOException) {
                return@withContext PageFetch.Failed(
                    if (url.host in refused) PageFetch.Reason.BLOCKED else PageFetch.Reason.NETWORK,
                )
            } catch (_: IllegalArgumentException) {
                return@withContext PageFetch.Failed(PageFetch.Reason.NETWORK)
            }
            when (outcome) {
                is Step.Done -> return@withContext outcome.result
                is Step.Redirect -> url = outcome.to
            }
        }
        // Still being sent somewhere else after the fifth redirect.
        PageFetch.Failed(PageFetch.Reason.NETWORK)
    }

    private sealed interface Step {
        data class Done(val result: PageFetch) : Step
        data class Redirect(val to: HttpUrl) : Step
    }

    private fun step(response: okhttp3.Response, url: HttpUrl): Step {
        if (response.isRedirect) {
            val next = response.header("Location")?.let { url.resolve(it) }
            return if (next == null || !isWeb(next)) {
                Step.Done(PageFetch.Failed(PageFetch.Reason.BAD_ADDRESS))
            } else {
                Step.Redirect(next.noCredentials())
            }
        }
        if (!response.isSuccessful) return Step.Done(PageFetch.Failed(PageFetch.Reason.HTTP_ERROR))
        val type = response.body?.contentType()
        val isHtml = type != null && type.type == "text" && type.subtype == "html" ||
            type != null && type.type == "application" && type.subtype == "xhtml+xml"
        if (!isHtml) return Step.Done(PageFetch.Failed(PageFetch.Reason.NOT_HTML))
        val source = response.body?.source() ?: return Step.Done(PageFetch.Failed(PageFetch.Reason.NETWORK))
        // request(n) fills the buffer up to n bytes and stops: a host that
        // answers with a gigabyte is read for two megabytes and no further.
        source.request(MAX_BYTES)
        val bytes = source.buffer.snapshot(minOf(source.buffer.size, MAX_BYTES).toInt())
        val html = bytes.string(type?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
        return Step.Done(PageFetch.Page(html, response.request.url.toString()))
    }

    /** HttpUrl has already turned 2130706433, 0x7f000001 and 0177.0.0.1 into dotted form, so this is all a literal looks like. */
    private fun isLiteral(host: String): Boolean =
        ':' in host || host.all { it.isDigit() || it == '.' } || hexForm.containsMatchIn(host)

    /** "0x7f000001" and "0x7f.0.0.1": numbers in hex, which some resolvers read as addresses. */
    private val hexForm = Regex("""(^|\.)0[xX][0-9a-fA-F]*(\.|$)""")

    /**
     * A literal is judged only in the one spelling every parser agrees on:
     * IPv6, or a dotted quad of plain decimal numbers. "0177.0.0.1" is 127.0.0.1
     * to a C library and 177.0.0.1 to Java, and what is checked must be what is
     * connected to, so a spelling the two could disagree on is refused.
     */
    private fun canonicalAddress(host: String): Boolean =
        ':' in host || host.split('.').let { parts ->
            parts.size == 4 && parts.all { it.isNotEmpty() && it.length <= 3 && (it == "0" || !it.startsWith("0")) && it.toInt() <= 255 }
        }

    private fun publicHost(host: String): Boolean = runCatching {
        guardedDns.lookup(host)
    }.isSuccess

    companion object {
        const val TIMEOUT_SECONDS: Long = 10
        const val MAX_REDIRECTS: Int = 5
        const val MAX_BYTES: Long = 2L * 1024 * 1024

        /**
         * What the rider typed, as an http(s) address, or null. A bare
         * `example.org/e/1` is read as https, since that is what somebody who
         * copied it from a poster meant.
         */
        fun parse(typed: String): HttpUrl? {
            val text = typed.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            val withScheme = if ("://" in text) text else "https://$text"
            return withScheme.toHttpUrlOrNull()?.takeIf { isWeb(it) }?.noCredentials()
        }

        private fun isWeb(url: HttpUrl): Boolean = url.scheme == "http" || url.scheme == "https"

        /** `user:password@` is never sent as a login, and never ends up in the event's link. */
        private fun HttpUrl.noCredentials(): HttpUrl = if (username.isEmpty() && password.isEmpty()) this else newBuilder().username("").password("").build()
    }
}
