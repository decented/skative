package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip52EventTest {

    private val pubkey = "a".repeat(64)

    private val jam = SkativeEvent(
        id = "9f2a",
        title = "Bowl jam",
        schedule = EventSchedule.Dates("2026-07-18", "2026-07-19"),
        type = SkativeEventType.JAM,
        sports = listOf("skate", "bmx"),
        spotId = "osm:way:123456",
        spotAddress = "30581:${"b".repeat(64)}:osm:way:123456",
        geohash = "gcpvj27h",
        location = "Southbank Undercroft, London",
        summary = "Open bowl jam, all ages",
        image = "https://nostr.download/${"c".repeat(64)}.jpg",
        urls = listOf("https://example.org/jam"),
        hashtags = listOf("london"),
        participants = listOf(SkativeEvent.Participant("d".repeat(64), "wss://relay.example", "host")),
        prices = listOf(SkativeSpot.Price("Entry", "5.00", "GBP")),
        description = "Bring a board.",
    )

    private fun dated(schedule: EventSchedule.Dates) =
        SkativeEvent(id = "d1", title = "A day of it", schedule = schedule)

    private val comp = SkativeEvent(
        id = "7c31",
        title = "Winter comp",
        schedule = EventSchedule.Times(1_774_000_800, 1_774_022_400, startTzid = "Europe/London"),
        type = SkativeEventType.COMP,
        sports = listOf("scooter"),
    )

    @Test
    fun `a date-based event is kind 31922 and a time-based one is 31923`() {
        assertEquals(31922, jam.kind)
        assertEquals(31923, comp.kind)
        assertEquals(31922, SkativeEvent.KIND_DATE_BASED)
        assertEquals(31923, SkativeEvent.KIND_TIME_BASED)
    }

    @Test
    fun `a date-based event carries the tags of the decisions table`() {
        assertEquals(
            listOf(
                listOf("d", "9f2a"),
                listOf("title", "Bowl jam"),
                listOf("summary", "Open bowl jam, all ages"),
                listOf("image", "https://nostr.download/${"c".repeat(64)}.jpg"),
                listOf("start", "2026-07-18"),
                listOf("end", "2026-07-19"),
                // NIP-52's `D` covers 31922 as much as 31923: a jam on a
                // Saturday should be findable by a client that queries a
                // calendar by day.
                listOf("D", "20652"),
                listOf("location", "Southbank Undercroft, London"),
                listOf("g", "gcpvj27h"),
                listOf("g", "gcpvj2"),
                listOf("g", "gcpv"),
                listOf("sport", "skate"),
                listOf("sport", "bmx"),
                listOf("type", "jam"),
                listOf("spot", "osm:way:123456"),
                listOf("a", "30581:${"b".repeat(64)}:osm:way:123456"),
                listOf("price", "Entry|5.00|GBP"),
                listOf("r", "https://example.org/jam"),
                listOf("t", "skative"),
                listOf("t", "london"),
                listOf("p", "d".repeat(64), "wss://relay.example", "host"),
                listOf("client", "skative"),
            ),
            jam.toTags(),
        )
    }

    @Test
    fun `the description is the content`() {
        assertEquals("Bring a board.", jam.toUnsigned(1_700_000_000).content)
        assertEquals(31922, jam.toUnsigned(1_700_000_000).kind)
    }

    @Test
    fun `a time-based event publishes unix seconds, its time zone and its day tags`() {
        val tags = comp.toTags()
        assertEquals(listOf("start", "1774000800"), tags.first { it[0] == "start" })
        assertEquals(listOf("end", "1774022400"), tags.first { it[0] == "end" })
        assertEquals(listOf("start_tzid", "Europe/London"), tags.first { it[0] == "start_tzid" })
        assertEquals(listOf(listOf("D", "20532")), tags.filter { it[0] == "D" })
    }

    @Test
    fun `a time-based event spanning midnight carries a day tag for each day`() {
        val overnight = comp.copy(schedule = EventSchedule.Times(1_774_000_800, 1_774_100_000))
        assertEquals(listOf("20532", "20533"), overnight.toTags().filter { it[0] == "D" }.map { it[1] })
    }

    @Test
    fun `the skative hashtag is always published and never duplicated`() {
        val tagged = jam.copy(hashtags = listOf("skative", "london"))
        assertEquals(listOf("skative", "london"), tagged.toTags().filter { it[0] == "t" }.map { it[1] })
    }

    @Test
    fun `a participant with no relay keeps the role in its positional slot`() {
        val tags = jam.copy(
            participants = listOf(SkativeEvent.Participant("d".repeat(64), role = "judge")),
        ).toTags()
        assertEquals(listOf("p", "d".repeat(64), "", "judge"), tags.first { it[0] == "p" })
    }

    @Test
    fun `a bare participant is a two-element tag`() {
        val tags = jam.copy(participants = listOf(SkativeEvent.Participant("d".repeat(64)))).toTags()
        assertEquals(listOf("p", "d".repeat(64)), tags.first { it[0] == "p" })
    }

    @Test
    fun `the address is the kind, the author and the d tag`() {
        assertEquals("31922:$pubkey:9f2a", jam.address(pubkey))
        assertEquals("31923:$pubkey:7c31", comp.address(pubkey))
    }

    @Test
    fun `parseAddress splits a calendar coordinate and rejects any other kind`() {
        assertEquals(Triple(31922, pubkey, "9f2a"), SkativeEvent.parseAddress("31922:$pubkey:9f2a"))
        assertNull(SkativeEvent.parseAddress("30581:$pubkey:osm:way:1"))
        assertNull(SkativeEvent.parseAddress("31922:not-a-pubkey:9f2a"))
        assertNull(SkativeEvent.parseAddress("31922:$pubkey"))
    }

    @Test
    fun `an event round-trips through its tags`() {
        assertEquals(jam, SkativeEvent.parseTags(31922, jam.toTags(), jam.description))
        assertEquals(comp, SkativeEvent.parseTags(31923, comp.toTags(), comp.description))
    }

    @Test
    fun `parse takes a signed event of either calendar kind`() {
        val signer = LocalSigner("1".repeat(63) + "2")
        val signed = signer.signBlocking(jam.toUnsigned(1_700_000_000))
        assertEquals(jam, SkativeEvent.parse(signed))
    }

    @Test
    fun `parse refuses an event of some other kind`() {
        val signer = LocalSigner("1".repeat(63) + "2")
        val signed = signer.signBlocking(UnsignedEvent(kind = 1, tags = jam.toTags()))
        assertNull(SkativeEvent.parse(signed))
    }

    @Test
    fun `a calendar event that is not tagged skative is not a Skative event`() {
        val tags = jam.toTags().filterNot { it[0] == "t" && it[1] == "skative" }
        assertNull(SkativeEvent.parseTags(31922, tags, ""))
    }

    @Test
    fun `a d tag or a title is required`() {
        assertNull(SkativeEvent.parseTags(31922, jam.toTags().filterNot { it[0] == "d" }, ""))
        assertNull(SkativeEvent.parseTags(31922, jam.toTags().filterNot { it[0] == "title" }, ""))
    }

    @Test
    fun `a start that is not a date is not a date-based event`() {
        val tags = jam.toTags().map { if (it[0] == "start") listOf("start", "18 July") else it }
        assertNull(SkativeEvent.parseTags(31922, tags, ""))
    }

    @Test
    fun `a start that is not unix seconds is not a time-based event`() {
        val tags = comp.toTags().map { if (it[0] == "start") listOf("start", "2026-07-18") else it }
        assertNull(SkativeEvent.parseTags(31923, tags, ""))
    }

    @Test
    fun `only representable starts and ends reach the calendar`() {
        fun parsed(kind: Int, start: String, end: String): EventSchedule? {
            val tags = jam.toTags().filterNot { it[0] in setOf("start", "end") }
            return SkativeEvent.parseTags(kind, tags + listOf(listOf("start", start), listOf("end", end)), "")?.schedule
        }
        assertNull(parsed(31922, "2026-02-29", "2026-03-03"))
        assertEquals(EventSchedule.Dates("2024-02-29"), parsed(31922, "2024-02-29", "2024-02-30"))
        assertNull(parsed(31923, Long.MAX_VALUE.toString(), ""))
        assertEquals(EventSchedule.Times(42), parsed(31923, "42", Long.MAX_VALUE.toString()))
    }

    @Test
    fun `a timed event ending at midnight only tags the preceding day`() {
        val tags = comp.copy(schedule = EventSchedule.Times(86_400, 172_800)).toTags()
        assertEquals(listOf(listOf("D", "1")), tags.filter { it[0] == "D" })
    }

    @Test
    fun `an end before the start is dropped rather than fatal`() {
        val tags = jam.toTags().map { if (it[0] == "end") listOf("end", "2026-07-17") else it }
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, tags, ""))
        assertEquals(EventSchedule.Dates("2026-07-18", null), parsed.schedule)
    }

    @Test
    fun `an unknown event type is dropped, the rest of the event survives`() {
        val tags = jam.toTags().map { if (it[0] == "type") listOf("type", "rave") else it }
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, tags, ""))
        assertNull(parsed.type)
        assertEquals("Bowl jam", parsed.title)
    }

    @Test
    fun `a tag nobody understands is ignored`() {
        val parsed = SkativeEvent.parseTags(31922, jam.toTags() + listOf(listOf("zzz", "future")), "")
        assertEquals(jam.copy(description = ""), parsed)
    }

    @Test
    fun `only the longest geohash is read back, never a region prefix`() {
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, jam.toTags(), ""))
        assertEquals("gcpvj27h", parsed.geohash)
    }

    @Test
    fun `every event type has a distinct tag value`() {
        assertEquals(
            listOf("comp", "jam", "demo", "lesson", "session", "workshop"),
            SkativeEventType.entries.map { it.tagValue },
        )
        assertEquals(SkativeEventType.LESSON, SkativeEventType.fromTag("lesson"))
        // §22 made "workshop" the sixth. Riding tuition is still `lesson`.
        assertEquals(SkativeEventType.WORKSHOP, SkativeEventType.fromTag("workshop"))
        assertNull(SkativeEventType.fromTag("masterclass"))
    }

    @Test
    fun `a price that will not parse is dropped, the others are kept`() {
        val tags = jam.toTags() + listOf(listOf("price", "broken"))
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, tags, ""))
        assertEquals(listOf(SkativeSpot.Price("Entry", "5.00", "GBP")), parsed.prices)
    }

    @Test
    fun `an a tag pointing at a calendar is not mistaken for the spot`() {
        val tags = jam.toTags().toMutableList()
        tags.add(0, listOf("a", "31924:${"e".repeat(64)}:my-calendar"))
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, tags, ""))
        assertEquals("30581:${"b".repeat(64)}:osm:way:123456", parsed.spotAddress)
    }

    @Test
    fun `an event with no spot still parses`() {
        val bare = SkativeEvent(
            id = "x1",
            title = "Street meet",
            schedule = EventSchedule.Dates("2026-08-01"),
        )
        val parsed = assertNotNull(SkativeEvent.parseTags(31922, bare.toTags(), ""))
        assertEquals(bare, parsed)
        assertNull(parsed.spotId)
        assertTrue(parsed.sports.isEmpty())
    }

    @Test
    fun `a date-based event carries day tags too`() {
        // NIP-52 defines `D` on 31922 as much as on 31923, and the KDoc here
        // claimed a day tag "covering the event's timeframe" while emitting
        // none for a date-based one -- so a jam on a Saturday was invisible to
        // any client that queries a calendar by day.
        val tags = dated(EventSchedule.Dates(start = "2026-04-11")).toTags()
        // 2026-04-11 is 20554 days after the epoch.
        assertEquals(listOf("20554"), tags.filter { it[0] == "D" }.map { it[1] })
    }

    @Test
    fun `a multi-day date-based event covers every day of it`() {
        val tags = dated(EventSchedule.Dates(start = "2026-04-11", end = "2026-04-13")).toTags()
        assertEquals(listOf("20554", "20555"), tags.filter { it[0] == "D" }.map { it[1] })
    }

    @Test
    fun `a season-long listing is capped at its first day, like a timed one`() {
        val tags = dated(EventSchedule.Dates(start = "2026-04-11", end = "2026-12-31")).toTags()
        assertEquals(listOf("20554"), tags.filter { it[0] == "D" }.map { it[1] })
    }

    @Test
    fun `an unreadable end date leaves the start day alone`() {
        val tags = dated(EventSchedule.Dates(start = "2026-04-11", end = "not a date")).toTags()
        assertEquals(listOf("20554"), tags.filter { it[0] == "D" }.map { it[1] })
    }

    // ---- §18a: audience, source and series --------------------------------

    private val beginnersNight = SkativeEvent(
        id = "rollersnakes:beginners:2026-09-15",
        title = "Beginners night",
        schedule = EventSchedule.Times(1_789_500_000, startTzid = "Europe/London"),
        type = SkativeEventType.SESSION,
        sports = listOf("skate"),
        audiences = listOf("beginners", "kids"),
        source = "https://example.org/whats-on",
        series = "example:derby:beginners-night",
    )

    @Test
    fun `an aggregated event round-trips its audience, source and series`() {
        val tags = beginnersNight.toTags()
        assertEquals(listOf("beginners", "kids"), tags.filter { it[0] == "audience" }.map { it[1] })
        assertEquals(listOf("https://example.org/whats-on"), tags.filter { it[0] == "source" }.map { it[1] })
        assertEquals(listOf("example:derby:beginners-night"), tags.filter { it[0] == "series" }.map { it[1] })
        assertEquals(beginnersNight, SkativeEvent.parseTags(31923, tags, beginnersNight.description))
    }

    @Test
    fun `an audience this build has never heard of is kept, not dropped`() {
        val parsed = SkativeEvent.parseTags(
            31922,
            listOf(
                listOf("d", "x"),
                listOf("title", "Wheelchair session"),
                listOf("start", "2026-09-15"),
                listOf("audience", "wcmx"),
                listOf("audience", "beginners"),
                listOf("t", "skative"),
            ),
            "",
        )
        assertNotNull(parsed)
        assertEquals(
            listOf("wcmx", "beginners"),
            parsed.audiences,
            "the vocabulary is closed in the app and free text on the wire; a word we do not know is still an answer",
        )
    }

    @Test
    fun `only one source is read, and only if it is a link somebody could open`() {
        fun parseWithSource(vararg values: String) = SkativeEvent.parseTags(
            31922,
            buildList {
                add(listOf("d", "x"))
                add(listOf("title", "Jam"))
                add(listOf("start", "2026-09-15"))
                values.forEach { add(listOf("source", it)) }
                add(listOf("t", "skative"))
            },
            "",
        )

        assertNull(parseWithSource("rollersnakes.co.uk")?.source, "no scheme is not a page a rider can open")
        assertNull(parseWithSource("javascript:alert(1)")?.source)
        assertNull(parseWithSource("https://")?.source)
        assertNull(parseWithSource()?.source)
        assertEquals("https://example.org/a", parseWithSource("https://example.org/a", "https://example.org/b")?.source)
        assertEquals(
            "HTTP://example.org/a",
            parseWithSource("HTTP://example.org/a")?.source,
            "the scheme is matched case-insensitively and the URL is handed back verbatim",
        )
    }

    @Test
    fun `a source that is not a link is not published either`() {
        val tags = beginnersNight.copy(source = "rollersnakes.co.uk").toTags()
        assertTrue(tags.none { it[0] == "source" }, "a source nobody can check is worse than no source")
    }

    @Test
    fun `an event with no audience says nothing about who it is for`() {
        assertTrue(jam.toTags().none { it[0] == "audience" })
        assertEquals(emptyList(), SkativeEvent.parseTags(31922, jam.toTags(), jam.description)?.audiences)
    }
    // ---- weather (decisions v0.2 §21b) ------------------------------------

    @Test
    fun `an outdoor session says so, and says it once`() {
        val event = SkativeEvent(
            id = "e1",
            title = "Tuesday group",
            schedule = EventSchedule.Dates("2026-09-15"),
            type = SkativeEventType.LESSON,
            weatherDependent = true,
        )
        val tags = event.toTags()
        assertEquals(listOf(listOf("weather", "dependent")), tags.filter { it[0] == "weather" })
        assertEquals(event, SkativeEvent.parseTags(event.kind, tags, ""))
    }

    @Test
    fun `an event that said nothing about the weather carries no tag and reads as indoors`() {
        val event = SkativeEvent(id = "e1", title = "Jam", schedule = EventSchedule.Dates("2026-09-15"))
        assertTrue(event.toTags().none { it[0] == "weather" })
        assertFalse(SkativeEvent.parseTags(event.kind, event.toTags(), "")!!.weatherDependent)
    }

    @Test
    fun `a weather value this build does not know is not read as a warning`() {
        // Guessing that "permitting" meant "dependent" would be inventing a
        // warning the publisher did not give.
        val tags = listOf(
            listOf("d", "e1"),
            listOf("title", "Jam"),
            listOf("start", "2026-09-15"),
            listOf("weather", "permitting"),
            listOf("t", "skative"),
        )
        assertFalse(SkativeEvent.parseTags(SkativeEvent.KIND_DATE_BASED, tags, "")!!.weatherDependent)
    }

    // ---- workshops (decisions v0.2 §22) -----------------------------------

    @Test
    fun `workshop is the sixth type, and it round-trips with its topic`() {
        val event = SkativeEvent(
            id = "e1",
            title = "Skateboards to Starships",
            schedule = EventSchedule.Dates("2026-10-24"),
            type = SkativeEventType.WORKSHOP,
            topic = "engineering",
            fundedBy = "Hertfordshire County Council",
        )
        val tags = event.toTags()
        assertEquals("workshop", tags.first { it[0] == "type" }[1])
        assertEquals("engineering", tags.first { it[0] == "topic" }[1])
        assertEquals("Hertfordshire County Council", tags.first { it[0] == "funded_by" }[1])
        assertEquals(event, SkativeEvent.parseTags(event.kind, tags, ""))
    }

    @Test
    fun `an event with no topic and no funder carries neither tag`() {
        val tags = SkativeEvent(id = "e1", title = "Jam", schedule = EventSchedule.Dates("2026-09-15")).toTags()
        assertTrue(tags.none { it[0] == "topic" || it[0] == "funded_by" })
    }

    @Test
    fun `a topic this build has never heard of is kept rather than dropped`() {
        // Free text on the wire for the same reason the type is: a word
        // another client uses is still a word the publisher meant.
        val tags = listOf(
            listOf("d", "e1"),
            listOf("title", "Zine night"),
            listOf("start", "2026-09-15"),
            listOf("type", "workshop"),
            listOf("topic", "printing"),
            listOf("t", "skative"),
        )
        val parsed = checkNotNull(SkativeEvent.parseTags(SkativeEvent.KIND_DATE_BASED, tags, ""))
        assertEquals("printing", parsed.topic)
        assertEquals(SkativeEventType.WORKSHOP, parsed.type)
    }

}
