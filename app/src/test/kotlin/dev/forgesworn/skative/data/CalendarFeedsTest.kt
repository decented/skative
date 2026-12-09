package dev.forgesworn.skative.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a park's calendar URL is allowed to do to this phone (§12).
 *
 * `calendarUrl` is a string a stranger put in a kind 30581 that this device
 * mirrors by the hundred. The class kdoc always said "redirects are followed
 * only to https"; the builder said nothing at all, so a URL could hand the
 * fetch to any host it liked. And the cache never shrank: one parsed timetable
 * per park, for the life of the process.
 */
class CalendarFeedsTest {

    private val server = MockWebServer()

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val ics = """
        BEGIN:VCALENDAR
        BEGIN:VEVENT
        UID:1
        SUMMARY:Beginners session
        DTSTART:20240601T100000Z
        DTEND:20240601T120000Z
        END:VEVENT
        END:VCALENDAR
    """.trimIndent()

    @Test
    fun `a redirect is not followed, whoever it points at`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.example/x.ics"))
        val feeds = CalendarFeeds()

        val events = feeds.events(server.url("/park.ics").toString())

        assertEquals(emptyList(), events, "a 302 is not a timetable")
        assertEquals(1, server.requestCount, "and nothing was fetched from the host it named")
    }

    @Test
    fun `an ordinary feed still loads`() = runBlocking {
        server.enqueue(MockResponse().setBody(ics))
        val feeds = CalendarFeeds()

        assertEquals(1, feeds.events(server.url("/park.ics").toString()).size)
    }

    /**
     * The cache is bounded and least-recently-used, so a rider scrolling a
     * busy region does not accumulate a timetable per park forever. Proved by
     * eviction: the first URL read is the first to be asked for again.
     */
    @Test
    fun `the cache forgets the parks the rider has stopped looking at`() = runBlocking {
        val feeds = CalendarFeeds()
        val first = server.url("/park-0.ics").toString()
        repeat(CACHE_PROBE + 5) { server.enqueue(MockResponse().setBody(ics)) }

        feeds.events(first)
        repeat(CACHE_PROBE) { feeds.events(server.url("/park-${it + 1}.ics").toString()) }
        val before = server.requestCount
        feeds.events(first)

        assertTrue(server.requestCount > before, "the first park's feed was evicted and is fetched again")
    }

    private companion object {
        /** Comfortably past `CalendarFeeds.MAX_CACHED`, whatever it is set to. */
        const val CACHE_PROBE = 80
    }
}
