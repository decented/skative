package dev.forgesworn.skative.core

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [EventPageParser] against pages written to look like the ones riders will
 * paste (docs/plans/2026-10-05-paste-a-link-event.md). Each fixture under
 * `event-pages/` is the shape of one real source, hand-written so the test
 * does not depend on a stranger's markup staying put.
 */
class EventPageParserTest {

    private val london = ZoneId.of("Europe/London")
    private val today = LocalDate.of(2026, 10, 5)

    private fun page(name: String): String =
        checkNotNull(javaClass.getResource("/event-pages/$name")) { "missing fixture $name" }.readText()

    private fun parse(name: String, url: String = "https://example.org/e/1", zone: ZoneId = london): PastedEvent? =
        EventPageParser.parse(page(name), url, zone, today)

    @Test
    fun `an eventbrite page fills in the lot`() {
        val e = assertNotNull(parse("eventbrite.html"))
        assertEquals("Hackney Wick Scooter Jam", e.title)
        assertEquals(LocalDate.of(2026, 11, 14), e.startDate)
        assertEquals(LocalTime.of(10, 0), e.startTime)
        assertEquals(LocalDate.of(2026, 11, 14), e.endDate)
        assertEquals(LocalTime.of(16, 30), e.endTime)
        assertEquals("Wick Bowl", e.placeName)
        assertEquals("Rothbury Road, London, England, E9 5HH, GB", e.address)
        assertEquals(51.5448, e.lat)
        assertEquals(-0.0203, e.lon)
        assertEquals(PriceGuess(free = false, amount = "12.50", currency = "GBP"), e.price)
        assertEquals("https://www.eventbrite.co.uk/e/hackney-wick-scooter-jam-tickets-123456789", e.url)
        assertEquals("Wick Riders CIC", e.organiser)
        assertEquals(PastedEvent.Source.EVENT_DATA, e.source)
        // Entities decoded, and the <br> in the entity-encoded markup becomes a line break.
        assertEquals(
            "Join us for the end-of-season scooter jam.\nHelmets required. All abilities welcome & spectators too.",
            e.description,
        )
    }

    @Test
    fun `a time with an offset is converted to the given zone`() {
        fun at(stamp: String, end: String? = null): PastedEvent {
            val endField = end?.let { ",\"endDate\":\"$it\"" }.orEmpty()
            val html = """<script type="application/ld+json">{"@type":"Event","name":"X","startDate":"$stamp"$endField}</script>"""
            return assertNotNull(EventPageParser.parse(html, "https://example.org/", london, today))
        }
        // Berlin 19:00 on 14 Nov is 18:00 in London.
        at("2026-11-14T19:00:00+01:00").let {
            assertEquals(LocalDate.of(2026, 11, 14), it.startDate)
            assertEquals(LocalTime.of(18, 0), it.startTime)
            assertEquals("Europe/London", it.zone)
        }
        // +01:00 23:30 is 22:30 the same day.
        at("2026-11-14T23:30:00+01:00").let {
            assertEquals(LocalDate.of(2026, 11, 14), it.startDate)
            assertEquals(LocalTime.of(22, 30), it.startTime)
        }
        // -05:00 21:00 is 02:00 the next day, so the date moves too.
        at("2026-11-14T21:00:00-05:00", end = "2026-11-14T23:00:00-05:00").let {
            assertEquals(LocalDate.of(2026, 11, 15), it.startDate)
            assertEquals(LocalTime.of(2, 0), it.startTime)
            assertEquals(LocalDate.of(2026, 11, 15), it.endDate)
            assertEquals(LocalTime.of(4, 0), it.endTime)
        }
        // Date-only values stay dates.
        at("2026-11-14").let {
            assertEquals(LocalDate.of(2026, 11, 14), it.startDate)
            assertNull(it.startTime)
        }
    }

    @Test
    fun `the events calendar plugin's tabs, entities and nested html`() {
        val e = assertNotNull(parse("events-calendar.html"))
        assertEquals("Winter Skate Series – Round 3", e.title)
        assertEquals(LocalDate.of(2026, 12, 5), e.startDate)
        assertEquals(LocalTime.of(10, 0), e.startTime)
        assertEquals(LocalTime.of(15, 0), e.endTime)
        assertEquals("Northside Skatepark", e.placeName)
        assertEquals("Park Lane, Sheffield, S2 4AB, United Kingdom", e.address)
        assertNull(e.lat)
        assertEquals("Northside Crew", e.organiser)
        assertEquals("Third round of the series. Registration from 9:30.\n\nSpectators free.", e.description)
        assertEquals("https://northside.example/event/winter-skate-series-round-3/", e.url)
        assertNull(e.price)
    }

    @Test
    fun `squarespace single quotes, cdata, a text location and a relative link`() {
        val e = assertNotNull(parse("squarespace.html", url = "https://deckculture.example/events/open-jam?x=1"))
        assertEquals("Open Jam", e.title)
        assertEquals(LocalTime.of(18, 0), e.startTime)
        assertEquals(LocalTime.of(21, 0), e.endTime)
        // No offset on the page: the zone the parser was given.
        assertEquals("Europe/London", e.zone)
        assertEquals("Deck Culture, Unit 4, Mill Road, Leeds", e.placeName)
        assertNull(e.address)
        assertEquals("https://deckculture.example/events/open-jam", e.url)
        assertEquals(PriceGuess(false, "5", "GBP"), e.price)
    }

    @Test
    fun `a graph page gives the event and not the organisation`() {
        val e = assertNotNull(parse("graph.html"))
        assertEquals("Autumn BMX Race Day", e.title)
        assertEquals(LocalDate.of(2026, 10, 24), e.startDate)
        assertNull(e.startTime)
        assertEquals(LocalDate.of(2026, 10, 25), e.endDate)
        assertEquals("Eastside BMX Track", e.placeName)
        assertEquals("Cleveland Road, Hull, HU5 1AA", e.address)
        // The organiser is a reference to the graph, which has no name here.
        assertNull(e.organiser)
    }

    @Test
    fun `a page with several events gives the first upcoming one`() {
        val e = assertNotNull(parse("array-page.html"))
        assertEquals("Second Upcoming", e.title)
        assertEquals("New Hall", e.placeName)
        // 19:00 at +01:00 on 17 October is 19:00 in London (BST).
        assertEquals("Europe/London", e.zone)
        assertEquals(LocalTime.of(19, 0), e.startTime)
    }

    @Test
    fun `when every event has passed the first is still offered`() {
        val e = assertNotNull(EventPageParser.parse(page("array-page.html"), "https://example.org/", london, LocalDate.of(2027, 1, 1)))
        assertEquals("Past Event One", e.title)
    }

    @Test
    fun `an item list is read through its list items`() {
        val e = assertNotNull(parse("item-list.html"))
        assertEquals("Coaching Workshop", e.title)
        assertEquals("Skate Hub", e.placeName)
    }

    @Test
    fun `open graph alone gives a title and description and says so`() {
        val e = assertNotNull(parse("og-only.html"))
        assertEquals(PastedEvent.Source.OPEN_GRAPH, e.source)
        assertEquals("Friday Night Sessions at The Yard", e.title)
        assertEquals("Weekly & welcoming: bring a board.", e.description)
        assertNull(e.startDate)
        assertEquals("https://example.org/e/1", e.url)
    }

    @Test
    fun `open graph tags with the content first and single quotes`() {
        val e = assertNotNull(parse("facebook-like.html"))
        assertEquals(PastedEvent.Source.OPEN_GRAPH, e.source)
        assertEquals("Skate Jam at the Plaza | Facebook", e.title)
        assertEquals("Event by Plaza Crew · Sat, 28 Nov", e.description)
    }

    @Test
    fun `a broken block is skipped and a lenient one is read`() {
        val e = assertNotNull(parse("broken-block.html"))
        assertEquals("Second Block Event", e.title)
        assertEquals(LocalDate.of(2026, 11, 8), e.startDate)
        assertEquals(LocalTime.of(14, 0), e.startTime)
        // The raw line break inside the string survives, and the trailing commas do not matter.
        assertEquals("A raw\nline break and a trailing comma,", e.description)
        assertEquals(PriceGuess(false, "3", "GBP"), e.price)
    }

    @Test
    fun `date-only values have no time and an inclusive last day`() {
        val e = assertNotNull(parse("date-only.html"))
        assertEquals(LocalDate.of(2026, 11, 13), e.startDate)
        assertNull(e.startTime)
        assertEquals(LocalDate.of(2026, 11, 15), e.endDate)
        assertNull(e.endTime)
        assertNull(e.zone)
    }

    @Test
    fun `an offset's clock is moved into the given zone`() {
        val e = assertNotNull(parse("offset-dates.html"))
        // Berlin 15:00-22:00 in November is 14:00-21:00 in London.
        assertEquals(LocalTime.of(14, 0), e.startTime)
        assertEquals(LocalTime.of(21, 0), e.endTime)
        assertEquals("Europe/London", e.zone)
    }

    @Test
    fun `a Z time has no local clock so it is read in the given zone`() {
        val e = assertNotNull(parse("utc-dates.html"))
        // 13:00Z on 18 July is 14:00 in London (BST).
        assertEquals(LocalTime.of(14, 0), e.startTime)
        assertEquals(LocalTime.of(18, 0), e.endTime)
        assertEquals("Europe/London", e.zone)
        val auckland = assertNotNull(parse("utc-dates.html", zone = ZoneId.of("Pacific/Auckland")))
        assertEquals(LocalDate.of(2026, 7, 19), auckland.startDate)
        assertEquals(LocalTime.of(1, 0), auckland.startTime)
    }

    @Test
    fun `an event that says it is accessible for free is free`() {
        val e = assertNotNull(parse("free-event.html"))
        assertEquals(PriceGuess(free = true), e.price)
    }

    @Test
    fun `a price of zero is free`() {
        val e = assertNotNull(parse("free-offer.html"))
        assertEquals(PriceGuess(free = true), e.price)
    }

    @Test
    fun `several offers give the cheapest paid pound price`() {
        val e = assertNotNull(parse("multi-offer.html"))
        assertEquals(PriceGuess(free = false, amount = "18", currency = "GBP"), e.price)
    }

    @Test
    fun `an aggregate offer uses its low price and a comma decimal`() {
        val e = assertNotNull(parse("aggregate-offer.html"))
        assertEquals(PriceGuess(free = false, amount = "10", currency = "EUR"), e.price)
    }

    @Test
    fun `an online event has no place`() {
        val e = assertNotNull(parse("online-event.html"))
        assertEquals("Trick Tips Live Stream", e.title)
        assertNull(e.placeName)
        assertNull(e.address)
        assertEquals("https://stream.example/trick-tips", e.url)
    }

    @Test
    fun `midnight to the end of the day is a whole day`() {
        val e = assertNotNull(parse("midnight-all-day.html"))
        assertNull(e.startTime)
        assertNull(e.endTime)
        assertNull(e.endDate)
        assertEquals(LocalDate.of(2026, 11, 14), e.startDate)
    }

    @Test
    fun `midnight to the next midnight is one day, and two midnights later is two`() {
        fun at(start: String, end: String): PastedEvent {
            val html = """<script type="application/ld+json">{"@type":"Event","name":"X","startDate":"$start","endDate":"$end"}</script>"""
            return assertNotNull(EventPageParser.parse(html, "https://example.org/", london, today))
        }
        at("2026-11-14T00:00:00", "2026-11-15T00:00:00").let {
            assertEquals(LocalDate.of(2026, 11, 14), it.startDate)
            assertNull(it.startTime)
            assertNull(it.endDate)
        }
        at("2026-11-14T00:00:00", "2026-11-16T00:00:00").let {
            assertEquals(LocalDate.of(2026, 11, 15), it.endDate)
        }
    }

    @Test
    fun `an end on the next day keeps its date and clock`() {
        val e = assertNotNull(parse("overnight.html"))
        assertEquals(LocalTime.of(21, 0), e.startTime)
        assertEquals(LocalDate.of(2026, 11, 15), e.endDate)
        assertEquals(LocalTime.of(1, 0), e.endTime)
    }

    @Test
    fun `type arrays, schema urls and geo given as text`() {
        val e = assertNotNull(parse("type-forms.html"))
        assertEquals("Typed Oddly", e.title)
        assertEquals(53.4808, e.lat)
        assertEquals(-2.2426, e.lon)
        assertEquals("1 High Street", e.address)
    }

    @Test
    fun `a page with no event and no open graph gives nothing`() {
        assertNull(parse("no-event.html"))
        assertNull(EventPageParser.parse("", "https://example.org/", london, today))
        assertNull(EventPageParser.parse("<html>\u0000\u0001 not html at all", "https://example.org/", london, today))
    }

    @Test
    fun `strings are trimmed, cleaned and not trusted`() {
        val e = assertNotNull(parse("messy-text.html"))
        assertEquals("Messy Name", e.title)
        assertEquals("First para & more\nSecond para\nline two\nbold", e.description)
        assertEquals("Crew & Co", e.organiser)
        // A javascript: link is not a link: the pasted page stands in.
        assertEquals("https://example.org/e/1", e.url)
        // 0,0 is a missing coordinate that somebody filled in.
        assertNull(e.lat)
        assertNull(e.lon)
        assertEquals("Spot", e.placeName)
    }

    @Test
    fun `a long description is cut at the cap`() {
        val long = "word ".repeat(1000)
        val html = """<script type="application/ld+json">{"@type":"Event","name":"Long","startDate":"2026-11-14","description":"$long"}</script>"""
        val e = assertNotNull(EventPageParser.parse(html, "https://example.org/", london, today))
        assertTrue(e.description!!.length <= EventPageParser.MAX_DESCRIPTION)
        assertTrue(e.description!!.length > 1990)
    }

    @Test
    fun `a script tag in either case with its attributes in either order`() {
        val html = """<SCRIPT data-x="1" TYPE="Application/LD+JSON" id=a>{"@type":"Event","name":"Shouty","startDate":"2026-11-14"}</SCRIPT>"""
        val e = assertNotNull(EventPageParser.parse(html, "https://example.org/", london, today))
        assertEquals("Shouty", e.title)
    }

    @Test
    fun `a nonsense date leaves the date out and keeps the title`() {
        val html = """<script type="application/ld+json">{"@type":"Event","name":"Nonsense","startDate":"2026-13-45"}</script>"""
        val e = assertNotNull(EventPageParser.parse(html, "https://example.org/", london, today))
        assertEquals("Nonsense", e.title)
        assertNull(e.startDate)
        assertFalse(e.title.isNullOrEmpty())
    }

    @Test
    fun `price fields carry the page's currency with the amount`() {
        assertEquals(PriceFields("", "12.50", "GBP"), PriceFields.of(PriceGuess(false, "12.50", "GBP")))
        assertEquals(PriceFields("", "5", "GBP"), PriceFields.of(PriceGuess(false, "5", null)))
        assertEquals(PriceFields("", "10", "EUR"), PriceFields.of(PriceGuess(false, "10", "EUR")))
        assertEquals(PriceFields("", "8", "USD"), PriceFields.of(PriceGuess(false, "8", "usd")))
        assertEquals(PriceFields("", "120", "SEK"), PriceFields.of(PriceGuess(false, "120", "SEK")))
        assertEquals(PriceFields("", "5", "GBP"), PriceFields.of(PriceGuess(false, "5", "pounds")))
        assertEquals(PriceFields("Free", "0", "GBP"), PriceFields.of(PriceGuess(free = true)))
        assertNull(PriceFields.of(PriceGuess(false, null, "GBP")))
    }

    // ---- hostile pages: the parse has to stay fast and small --------------------

    private fun ld(body: String) = """<script type="application/ld+json">$body</script>"""

    private fun parseText(html: String) = EventPageParser.parse(html, "https://example.org/e/1", london, today)

    private fun assertFast(name: String, html: String) {
        val started = System.nanoTime()
        parseText(html)
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue(millis < 2000, "$name took $millis ms")
    }

    @Test
    fun `a two megabyte page of every pathological shape parses in well under two seconds`() {
        val size = 2 * 1024 * 1024
        fun repeated(unit: String) = unit.repeat(size / unit.length)
        assertFast("unclosed scripts", repeated("<script "))
        assertFast("unclosed scripts with a type", repeated("<script type=\"application/ld+json\">"))
        assertFast("unclosed metas", repeated("<meta "))
        assertFast("many bare scripts, one closer", repeated("<script>") + "</script>")
        assertFast("many tiny blocks", repeated("<script type=\"application/ld+json\">{}</script>"))
        assertFast("many metas", repeated("<meta property=\"og:x\" content=\"y\">"))
        assertFast("unclosed tags in a description", ld("""{"@type":"Event","name":"x","description":"${"<a ".repeat(80_000)}"}""") + "<p>".repeat(size / 3))
        assertFast("one far gt", "<script " .repeat(size / 8) + ">")
        assertFast("angle brackets", "<".repeat(size))
        assertFast("ampersands", "&".repeat(size) + "a;".repeat(1000))
        assertFast("entity-like runs", ld("""{"@type":"Event","name":"x","description":"${"&aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa".repeat(5_000)}"}"""))
        assertFast("attribute soup", "<meta " + "a=\"b".repeat(size / 5) + ">")
    }

    @Test
    fun `fields are capped before they leave the parser`() {
        val huge = "x".repeat(30_000)
        val html = ld(
            """{"@type":"Event","name":"$huge","startDate":"2026-11-14","description":"$huge","url":"https://example.org/${"u".repeat(3000)}",
               "organizer":{"name":"$huge"},"location":{"name":"$huge","address":"$huge"}}""",
        )
        val e = assertNotNull(parseText(html))
        assertEquals(EventPageParser.MAX_TITLE, e.title!!.length)
        assertEquals(EventPageParser.MAX_DESCRIPTION, e.description!!.length)
        assertEquals(EventPageParser.MAX_PLACE, e.placeName!!.length)
        assertEquals(EventPageParser.MAX_ADDRESS, e.address!!.length)
        assertEquals(EventPageParser.MAX_ORGANISER, e.organiser!!.length)
        // Too long to publish, so it is dropped and the pasted page stands in.
        assertEquals("https://example.org/e/1", e.url)
    }

    @Test
    fun `a block over the size cap is passed over and a later one is read`() {
        val big = ld("""{"@type":"Event","name":"Big","startDate":"2026-11-14","description":"${"y".repeat(300_000)}"}""")
        val e = assertNotNull(parseText(big + ld("""{"@type":"Event","name":"Small","startDate":"2026-11-15"}""")))
        assertEquals("Small", e.title)
    }

    @Test
    fun `deeply nested json is skipped, not recursed into`() {
        val deep = "[".repeat(100_000) + "]".repeat(100_000)
        val e = assertNotNull(parseText(ld("""{"@type":"Event","name":$deep}""") + ld("""{"@type":"Event","name":"Fine","startDate":"2026-11-15"}""")))
        assertEquals("Fine", e.title)
        val nested = assertNotNull(parseText(ld("""{"@type":"Event","startDate":"2026-11-15","name":[[[[[[["too deep"]]]]]]],"description":"ok"}""")))
        assertNull(nested.title)
        assertEquals("ok", nested.description)
    }

    @Test
    fun `an og title is capped and a meta tag that never closes is ignored`() {
        val e = assertNotNull(parseText("""<meta property="og:title" content="${"t".repeat(1500)}">"""))
        assertEquals(EventPageParser.MAX_TITLE, e.title!!.length)
        assertNull(parseText("""<meta property="og:title" content="${"t".repeat(5000)}">"""))
    }

    @Test
    fun `an amount is the first number, small, and not a range run together`() {
        fun price(raw: String): PriceGuess? {
            val html = ld("""{"@type":"Event","name":"P","startDate":"2026-11-14","offers":{"price":"$raw","priceCurrency":"GBP"}}""")
            return parseText(html)?.price
        }
        assertEquals(PriceGuess(false, "5", "GBP"), price("£5 - £10"))
        assertEquals(PriceGuess(false, "10", "GBP"), price("10/15"))
        assertEquals(PriceGuess(false, "5", "GBP"), price("£5 (£3 conc.)"))
        assertEquals(PriceGuess(false, "0.50", "GBP"), price(".50"))
        assertEquals(PriceGuess(false, "100000", "GBP"), price("100000"))
        assertNull(price("100001"))
        assertNull(price("1".repeat(13)))
        assertNull(price("1".repeat(60_000)))
        assertNull(price("free-ish"))
    }

    @Test
    fun `an offset no zone has costs the time and not the event`() {
        val html = ld("""{"@type":"Event","name":"Odd","startDate":"2026-11-14T19:00:00+99:00"}""")
        val e = assertNotNull(parseText(html))
        assertEquals("Odd", e.title)
        assertEquals(LocalDate.of(2026, 11, 14), e.startDate)
        assertNull(e.startTime)
        val minutes = assertNotNull(parseText(ld("""{"@type":"Event","name":"Odd","startDate":"2026-11-14T19:00:00+05:99"}""")))
        assertEquals(LocalDate.of(2026, 11, 14), minutes.startDate)
    }

    @Test
    fun `links are web links of a sane length without credentials`() {
        fun link(url: String) = parseText(ld("""{"@type":"Event","name":"L","startDate":"2026-11-14","url":"$url"}"""))?.url
        assertEquals("https://example.org/x", link("https://user:secret@example.org/x"))
        assertEquals("https://example.org/e/1", link("javascript:alert(1)"))
        assertEquals("https://example.org/e/1", link("ftp://example.org/x"))
        assertEquals("https://example.org/a/b", link("/a/b"))
        // The pasted address is cleaned the same way.
        val pasted = EventPageParser.parse(ld("""{"@type":"Event","name":"L","startDate":"2026-11-14"}"""), "https://me:pw@example.org/p", london, today)
        assertEquals("https://example.org/p", pasted?.url)
        assertNull(EventPageParser.parse("<meta property=\"og:title\" content=\"T\">", "ftp://example.org/", london, today)?.url)
    }

    @Test
    fun `direction overrides and lone surrogates are removed`() {
        val e = assertNotNull(parseText(ld("""{"@type":"Event","name":"A\u202Eb\u2066c &#xD800; d","startDate":"2026-11-14"}""")))
        assertEquals("Abc  d".replace("  ", " "), e.title!!.replace(Regex("\\s+"), " "))
    }
}
