package dev.forgesworn.skative.data

import dev.forgesworn.skative.core.IcsEvent
import dev.forgesworn.skative.core.IcsFeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * The ICS feed a spot names in `calendarUrl`, fetched and remembered for an
 * hour (decisions-v0.2 §12).
 *
 * An hour is chosen against two costs. A park's calendar changes about weekly,
 * so a shorter window buys nothing; and the fetch happens the moment a rider
 * opens a spot, so a longer one would leave somebody standing outside reading
 * yesterday's answer.
 *
 * What is *not* here is as deliberate: the URL is somebody else's, so the body
 * is capped, redirects are followed only to https, and every failure is quiet.
 * A calendar that will not load is a spot without an "Upcoming sessions"
 * section, not an error a rider has to dismiss.
 */
class CalendarFeeds(
    private val client: OkHttpClient = newHttpClient(),
    private val now: () -> Long = System::currentTimeMillis,
) {

    private data class Cached(val at: Long, val events: List<IcsEvent>)

    private val mutex = Mutex()

    /**
     * The last [MAX_CACHED] feeds read, oldest evicted first.
     *
     * A plain map never shrank. The keys are urls out of spot records -- rows
     * a stranger can write and this device mirrors by the hundred -- so the
     * bound is not a nicety: a rider scrolling a busy region would otherwise
     * accumulate one parsed timetable per park, for the life of the process.
     * `accessOrder` makes it the *least recently used* that goes, which is the
     * park the rider has stopped looking at.
     */
    private val cache = object : LinkedHashMap<String, Cached>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>): Boolean = size > MAX_CACHED
    }

    /** The feed's events, from the cache when it is fresh and from the network when it is not. */
    suspend fun events(url: String): List<IcsEvent> {
        val key = url.trim()
        if (!key.startsWith("https://", ignoreCase = true) && !key.startsWith("http://", ignoreCase = true)) {
            return emptyList()
        }
        mutex.withLock {
            cache[key]?.takeIf { now() - it.at < CACHE_MILLIS }?.let { return it.events }
        }
        val events = fetch(key)
        mutex.withLock { cache[key] = Cached(now(), events) }
        return events
    }

    private suspend fun fetch(url: String): List<IcsEvent> = withContext(Dispatchers.IO) {
        runCatching {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
                if (!response.isSuccessful) return@use emptyList()
                // A body cap, because the URL is a stranger's and an ICS feed
                // that is a hundred megabytes is not a timetable.
                val text = response.body?.source()?.let { source ->
                    source.request(MAX_BODY_BYTES)
                    source.buffer.snapshot(minOf(source.buffer.size, MAX_BODY_BYTES).toInt()).utf8()
                }.orEmpty()
                IcsFeed.parse(text)
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val TIMEOUT_SECONDS = 10L
        private const val CACHE_MILLIS = 60 * 60 * 1000L
        private const val MAX_BODY_BYTES = 512L * 1024

        /** How many parks' timetables are held at once. A region, not a country. */
        private const val MAX_CACHED = 64

        /**
         * The configured client. Exposed so a test can read the policy off it.
         *
         * **Redirects are not followed**, the same as
         * [dev.forgesworn.skative.data.WellKnownFetch] and
         * [dev.forgesworn.skative.net.LnurlClient]. The kdoc above always said
         * https-only, and the builder never enforced it: a `calendarUrl` is a
         * string a stranger put in a spot record, and a redirect is exactly the
         * one way it could hand the fetch to a host nobody agreed to.
         */
        fun newHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
