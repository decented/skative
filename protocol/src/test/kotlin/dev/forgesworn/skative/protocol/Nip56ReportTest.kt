package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Nip56ReportTest {

    private val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
    private val offender = "a".repeat(64)
    private val clipEvent = "b".repeat(64)

    private fun sign(unsigned: UnsignedEvent) = signer.signBlocking(unsigned, ByteArray(32))

    @Test
    fun `the kind is NIP-56's 1984`() {
        assertEquals(1984, Nip56Report.KIND)
    }

    @Test
    fun `every NIP-56 report type is spelled as the NIP spells it`() {
        assertEquals(
            listOf("nudity", "malware", "profanity", "illegal", "spam", "impersonation", "other"),
            ReportType.entries.filter { it.label == null }.map { it.tagValue },
        )
    }

    @Test
    fun `a profile report is a p tag carrying the type`() {
        val report = Nip56Report(pubkey = offender, type = ReportType.IMPERSONATION, note = "Not the real rider")
        assertEquals(
            listOf(
                listOf("p", offender, "impersonation"),
                listOf("client", "skative"),
            ),
            report.toTags(),
        )
    }

    @Test
    fun `a clip report carries the type on both the e and the p tag`() {
        val report = Nip56Report(pubkey = offender, eventId = clipEvent, type = ReportType.NUDITY)
        assertEquals(
            listOf(
                listOf("e", clipEvent, "nudity"),
                listOf("p", offender, "nudity"),
                listOf("client", "skative"),
            ),
            report.toTags(),
        )
    }

    @Test
    fun `hex identifiers are normalised`() {
        val report = Nip56Report(
            pubkey = offender.uppercase(),
            eventId = clipEvent.uppercase(),
            type = ReportType.SPAM,
        )
        assertEquals(offender, report.toTags().first { it[0] == "p" }[1])
        assertEquals(clipEvent, report.toTags().first { it[0] == "e" }[1])
    }

    @Test
    fun `a signed report round trips`() {
        val report = Nip56Report(
            pubkey = offender,
            eventId = clipEvent,
            type = ReportType.ILLEGAL,
            note = "Filmed trespassing on a live railway.",
        )
        val event = sign(report.toUnsigned(createdAt = 1_757_030_400))

        assertEquals(1984, event.kind)
        assertTrue(event.verify())
        assertEquals("Filmed trespassing on a live railway.", event.content)
        assertEquals(report, Nip56Report.parse(event))
    }

    @Test
    fun `a profile report round trips`() {
        val report = Nip56Report(pubkey = offender, type = ReportType.PROFANITY)
        assertEquals(report, Nip56Report.parse(sign(report.toUnsigned(createdAt = 1))))
    }

    @Test
    fun `the parser refuses another kind`() {
        assertNull(
            Nip56Report.parse(
                sign(UnsignedEvent(kind = 1, createdAt = 1, tags = listOf(listOf("p", offender, "spam")))),
            ),
        )
    }

    @Test
    fun `a report with no p tag is not a report`() {
        assertNull(
            Nip56Report.parse(
                sign(UnsignedEvent(kind = 1984, createdAt = 1, tags = listOf(listOf("e", clipEvent, "spam")))),
            ),
        )
        assertNull(Nip56Report.parse(sign(UnsignedEvent(kind = 1984, createdAt = 1, tags = emptyList()))))
    }

    @Test
    fun `the parser never throws on malformed tags`() {
        val messy = Nip56Report.parse(
            sign(
                UnsignedEvent(
                    kind = 1984,
                    createdAt = 1,
                    tags = listOf(listOf("p"), listOf("e"), listOf("p", offender), listOf("x")),
                ),
            ),
        )
        assertEquals(offender, messy!!.pubkey)
        assertNull(messy.eventId)
        assertEquals(ReportType.OTHER, messy.type)
    }

    @Test
    fun `an unrecognised report type reads as other`() {
        // A newer client's vocabulary is still a report; dropping it would
        // lose the signal that somebody objected at all.
        val parsed = Nip56Report.parse(
            sign(
                UnsignedEvent(
                    kind = 1984,
                    createdAt = 1,
                    tags = listOf(listOf("p", offender, "harassment")),
                ),
            ),
        )
        assertEquals(ReportType.OTHER, parsed!!.type)
    }

    @Test
    fun `a real-world report from another client parses`() {
        // NIP-56's own note example: the type sits on the e tag and the p tag
        // is bare, which is the shape most clients publish.
        val json = """
            {
              "kind": 1984,
              "created_at": 1740000000,
              "pubkey": "${"c".repeat(64)}",
              "id": "${"d".repeat(64)}",
              "sig": "${"e".repeat(128)}",
              "content": "He's insulting the king!",
              "tags": [
                ["e", "$clipEvent", "illegal"],
                ["p", "$offender"],
                ["L", "social.nos.ontology"],
                ["l", "NS-nud", "social.nos.ontology"]
              ]
            }
        """.trimIndent()
        val event = NostrEvent.fromJson(Json.parseToJsonElement(json).jsonObject)

        assertEquals(
            Nip56Report(
                pubkey = offender,
                eventId = clipEvent,
                type = ReportType.ILLEGAL,
                note = "He's insulting the king!",
            ),
            Nip56Report.parse(event),
        )
    }

    @Test
    fun `the type on the e tag wins over a disagreeing p tag`() {
        // The reported thing carries the type, per NIP-56; when a client sets
        // both and they disagree, the note is what was reported.
        val parsed = Nip56Report.parse(
            sign(
                UnsignedEvent(
                    kind = 1984,
                    createdAt = 1,
                    tags = listOf(listOf("e", clipEvent, "nudity"), listOf("p", offender, "impersonation")),
                ),
            ),
        )
        assertEquals(ReportType.NUDITY, parsed!!.type)
    }

    @Test
    fun `report types are read whatever their case`() {
        assertEquals(ReportType.SPAM, ReportType.fromTag("SPAM"))
        assertEquals(ReportType.MALWARE, ReportType.fromTag("malware"))
        assertNull(ReportType.fromTag("bullying"))
        assertNull(ReportType.fromTag(null))
    }
}
