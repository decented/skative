package dev.forgesworn.skative.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The wire of report abuse v1a: the label, the `a` tag, kinds 30594 and 30595, and the u18 content warning. */
class ReportAbuseWireTest {

    private val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")
    private val author = "a".repeat(64)
    private val event = "b".repeat(64)
    private val address = "30580:$author:clip-1"

    private fun sign(unsigned: UnsignedEvent) = signer.signBlocking(unsigned, ByteArray(32))

    // --- ReportType ---

    @Test
    fun `each type has the tier the plan gives it`() {
        val tiers = ReportType.entries.associateWith { it.tier }
        assertEquals(
            mapOf(
                ReportType.ILLEGAL to ReportTier.A, ReportType.MALWARE to ReportTier.A,
                ReportType.NUDITY to ReportTier.B, ReportType.HARASSMENT to ReportTier.B, ReportType.VIOLENCE to ReportTier.B,
                ReportType.PROFANITY to ReportTier.C, ReportType.SPAM to ReportTier.C,
                ReportType.IMPERSONATION to ReportTier.C, ReportType.OTHER to ReportTier.C,
            ),
            tiers,
        )
    }

    @Test
    fun `the seven NIP types keep their tag values and the two Skative types go out as other plus a label`() {
        assertEquals(
            listOf("nudity", "malware", "profanity", "illegal", "spam", "impersonation", "other"),
            ReportType.entries.filter { it.label == null }.map { it.nipValue },
        )
        assertEquals("other", ReportType.HARASSMENT.nipValue)
        assertEquals("other", ReportType.VIOLENCE.nipValue)
        assertEquals("harassment", ReportType.HARASSMENT.tagValue)
        assertEquals(ReportType.VIOLENCE, ReportType.fromTag("violence"))
        assertEquals(
            listOf(listOf("L", "skative-type"), listOf("l", "harassment", "skative-type")),
            ReportType.HARASSMENT.labelTags(),
        )
        assertEquals(emptyList(), ReportType.SPAM.labelTags())
    }

    @Test
    fun `a harassment report is NIP type other with the label tags`() {
        val report = Nip56Report(pubkey = author, eventId = event, type = ReportType.HARASSMENT, address = address)
        assertEquals(
            listOf(
                listOf("e", event, "other"),
                listOf("a", address, "other"),
                listOf("p", author, "other"),
                listOf("L", "skative-type"),
                listOf("l", "harassment", "skative-type"),
                listOf("client", "skative"),
            ),
            report.toTags(),
        )
    }

    @Test
    fun `the label and the a tag round trip, signed`() {
        for (type in listOf(ReportType.HARASSMENT, ReportType.VIOLENCE)) {
            val report = Nip56Report(pubkey = author, eventId = event, type = type, note = "n", address = address)
            assertEquals(report, Nip56Report.parse(sign(report.toUnsigned(createdAt = 1_757_030_400))))
        }
        val addressOnly = Nip56Report(pubkey = author, type = ReportType.VIOLENCE, address = address)
        val parsed = assertNotNull(Nip56Report.parse(sign(addressOnly.toUnsigned(createdAt = 1))))
        assertEquals(address, parsed.address)
        assertNull(parsed.eventId)
        assertEquals(ReportType.VIOLENCE, parsed.type)
    }

    @Test
    fun `a plain NIP report with no address writes exactly what it always did`() {
        assertEquals(
            listOf(listOf("e", event, "nudity"), listOf("p", author, "nudity"), listOf("client", "skative")),
            Nip56Report(pubkey = author, eventId = event, type = ReportType.NUDITY).toTags(),
        )
    }

    @Test
    fun `an unknown or absent label reads as the NIP type, and an old reader reads other`() {
        fun parse(vararg tags: List<String>) =
            assertNotNull(Nip56Report.parse(sign(UnsignedEvent(kind = 1984, createdAt = 1, tags = tags.toList()))))

        // An unknown label: the NIP type stands.
        assertEquals(ReportType.OTHER, parse(listOf("p", author, "other"), listOf("l", "teapots", "skative-type")).type)
        assertEquals(ReportType.SPAM, parse(listOf("p", author, "spam"), listOf("l", "teapots", "skative-type")).type)
        // A label in another namespace is not ours.
        assertEquals(ReportType.OTHER, parse(listOf("p", author, "other"), listOf("l", "harassment", "someone.else")).type)
        // Known label, present: wins.
        assertEquals(ReportType.HARASSMENT, parse(listOf("p", author, "other"), listOf("l", "harassment", "skative-type")).type)
        // `harassment` in the NIP slot is not a NIP type.
        assertEquals(ReportType.OTHER, parse(listOf("p", author, "harassment")).type)

        // An older Skative looked at the NIP slot alone: the new report reads other there.
        val wire = Nip56Report(pubkey = author, type = ReportType.HARASSMENT).toTags()
        val nipSlot = wire.first { it[0] == "p" }[2]
        assertEquals(ReportType.OTHER, ReportType.fromNip(nipSlot))
    }

    @Test
    fun `a malformed a tag is dropped and the report survives`() {
        val parsed = assertNotNull(
            Nip56Report.parse(sign(UnsignedEvent(kind = 1984, createdAt = 1, tags = listOf(listOf("p", author, "spam"), listOf("a", "nonsense"))))),
        )
        assertNull(parsed.address)
    }

    // --- PrivateReport, kind 30594 ---

    @Test
    fun `the new kinds are 30594 and 30595`() {
        assertEquals(30594, PrivateReport.KIND)
        assertEquals(30595, SecondLook.KIND)
    }

    @Test
    fun `an active private report carries exactly the wire's tags`() {
        val report = PrivateReport(id = "r-1", authorPubkey = author, address = address, type = ReportType.HARASSMENT, note = "he keeps at it")
        val rumor = report.toUnsigned(1_757_000_000L)
        assertEquals(30594, rumor.kind)
        assertEquals("he keeps at it", rumor.content)
        assertEquals(
            listOf(
                listOf("d", "r-1"),
                listOf("p", author),
                listOf("a", address),
                listOf("report", "other"),
                listOf("L", "skative-type"),
                listOf("l", "harassment", "skative-type"),
                listOf("status", "active"),
            ),
            rumor.tags,
        )
        assertEquals(report, PrivateReport.parse(rumor))
    }

    @Test
    fun `a private report by event id, a plain NIP type and a withdrawal round trip`() {
        val active = PrivateReport(id = "r-2", authorPubkey = author, eventId = event, type = ReportType.SPAM)
        assertEquals(
            listOf(listOf("d", "r-2"), listOf("p", author), listOf("e", event), listOf("report", "spam"), listOf("status", "active")),
            active.toTags(),
        )
        assertEquals(active, PrivateReport.parse(active.toUnsigned(1)))

        val withdrawn = active.copy(withdrawn = true)
        assertEquals(listOf("status", "withdrawn"), withdrawn.toTags().last())
        val parsed = assertNotNull(PrivateReport.parse(withdrawn.toUnsigned(2)))
        assertTrue(parsed.withdrawn)
        assertEquals(withdrawn, parsed)
    }

    @Test
    fun `a private report parses from a signed event too`() {
        val report = PrivateReport(id = "r-3", authorPubkey = author, address = address, type = ReportType.VIOLENCE)
        assertEquals(report, PrivateReport.parse(sign(report.toUnsigned(5))))
    }

    @Test
    fun `a private report's note is cut to 280 characters and a bad one is refused`() {
        val rumor = UnsignedEvent(
            kind = 30594, createdAt = 1,
            tags = PrivateReport(id = "r", authorPubkey = author, address = address, type = ReportType.OTHER).toTags(),
            content = "x".repeat(400),
        )
        assertEquals(280, PrivateReport.parse(rumor)!!.note.length)

        fun parse(vararg tags: List<String>) = PrivateReport.parse(UnsignedEvent(kind = 30594, createdAt = 1, tags = tags.toList()))
        assertNull(parse(listOf("p", author), listOf("a", address)), "no d")
        assertNull(parse(listOf("d", "x"), listOf("a", address)), "no p")
        assertNull(parse(listOf("d", "x"), listOf("p", author)), "names no item")
        assertNull(parse(listOf("d", "x"), listOf("p", "short"), listOf("a", address)), "p is not a pubkey")
        assertNull(parse(listOf("d", "x"), listOf("p", author), listOf("e", "nothex")), "e is not an event id")
        assertNull(PrivateReport.parse(UnsignedEvent(kind = 30590, createdAt = 1, tags = emptyList())), "another kind")
        // An unknown status is not a withdrawal; an unknown type reads other.
        val odd = assertNotNull(parse(listOf("d", "x"), listOf("p", author), listOf("a", address), listOf("status", "paused"), listOf("report", "zzz")))
        assertFalse(odd.withdrawn)
        assertEquals(ReportType.OTHER, odd.type)
    }

    @Test
    fun `a private report must name its item exactly one way`() {
        val both = PrivateReport(id = "r", authorPubkey = author, address = address, eventId = event, type = ReportType.OTHER)
        val neither = PrivateReport(id = "r", authorPubkey = author, type = ReportType.OTHER)
        for (bad in listOf(both, neither)) {
            val thrown = runCatching { bad.toTags() }.exceptionOrNull()
            assertTrue(thrown is IllegalArgumentException, "expected a refusal, got $thrown")
        }
    }

    @Test
    fun `an address with an upper case pubkey is normalised`() {
        val report = PrivateReport(id = "r", authorPubkey = author.uppercase(), address = "30580:${author.uppercase()}:clip-1", type = ReportType.OTHER)
        val parsed = PrivateReport.parse(report.toUnsigned(1))!!
        assertEquals(address, parsed.address)
        assertEquals(author, parsed.authorPubkey)
    }

    // --- SecondLook, kind 30595 ---

    @Test
    fun `a second look round trips by address, by event id and with no message`() {
        val byAddress = SecondLook(id = "r-1", address = address, message = "I was only messing about")
        val rumor = byAddress.toUnsigned(1_757_000_000L)
        assertEquals(30595, rumor.kind)
        assertEquals(listOf(listOf("d", "r-1"), listOf("a", address)), rumor.tags)
        assertEquals("I was only messing about", rumor.content)
        assertEquals(byAddress, SecondLook.parse(rumor))

        val byEvent = SecondLook(id = event, eventId = event)
        assertEquals(listOf(listOf("d", event), listOf("e", event)), byEvent.toTags())
        assertEquals(byEvent, SecondLook.parse(sign(byEvent.toUnsigned(3))))
        assertEquals("", SecondLook.parse(byEvent.toUnsigned(3))!!.message)
    }

    @Test
    fun `a second look can use the item key as its id, and is cut and checked on parse`() {
        // The id is the item key when the report id is not known, and an address is longer than a UUID.
        val longId = SecondLook(id = address, address = address)
        assertEquals(longId, SecondLook.parse(longId.toUnsigned(1)))

        val cut = SecondLook.parse(UnsignedEvent(kind = 30595, createdAt = 1, tags = longId.toTags(), content = "y".repeat(500)))!!
        assertEquals(280, cut.message.length)
        assertNull(SecondLook.parse(UnsignedEvent(kind = 30595, createdAt = 1, tags = listOf(listOf("d", "x")))), "names no item")
        assertNull(SecondLook.parse(UnsignedEvent(kind = 30595, createdAt = 1, tags = listOf(listOf("a", address)))), "no d")
        assertNull(SecondLook.parse(UnsignedEvent(kind = 30594, createdAt = 1, tags = longId.toTags())), "another kind")
    }

    // --- content-warning u18 ---

    private fun claim(u18: Boolean = false) = SkativeClaim(
        id = "c1", sport = "skate", trick = "kickflip", clipHash = "c".repeat(64), contentWarningU18 = u18,
    )

    @Test
    fun `a claim writes the u18 content warning only when asked, and reads it back`() {
        val without = claim(false).toTags()
        assertTrue(without.none { it[0] == "content-warning" })
        val with = claim(true).toTags()
        assertEquals(without.size + 1, with.size)
        assertEquals(listOf("content-warning", "u18"), with[with.size - 2], "just before client")
        assertEquals(without, with - listOf(listOf("content-warning", "u18")), "nothing else moved")

        assertTrue(SkativeClaim.parse(claim(true).toUnsigned(1))!!.contentWarningU18)
        assertFalse(SkativeClaim.parse(claim(false).toUnsigned(1))!!.contentWarningU18)
        assertEquals(claim(true), SkativeClaim.parse(sign(claim(true).toUnsigned(1))))
    }

    @Test
    fun `another client's content warning is not ours, and the u18 flag stays out of the vouch hash`() {
        val other = UnsignedEvent(kind = 30580, createdAt = 1, tags = claim().toTags() + listOf(listOf("content-warning", "nsfw")))
        assertFalse(SkativeClaim.parse(other)!!.contentWarningU18)
        val bare = UnsignedEvent(kind = 30580, createdAt = 1, tags = claim().toTags() + listOf(listOf("content-warning")))
        assertFalse(SkativeClaim.parse(bare)!!.contentWarningU18)
        assertEquals(claim(false).contentHash(), claim(true).contentHash())
    }

    @Test
    fun `a NIP-71 video carries the u18 content warning the same way`() {
        val plain = Nip71Video.fromClaim(sport = "skate", label = "Kickflip", videoUrl = "https://x/y.mp4", claimAddress = address)
        val tagged = Nip71Video.fromClaim(sport = "skate", label = "Kickflip", videoUrl = "https://x/y.mp4", claimAddress = address, contentWarningU18 = true)
        assertTrue(plain.toTags().none { it[0] == "content-warning" })
        assertEquals(listOf("content-warning", "u18"), tagged.toTags().let { it[it.size - 2] })
        assertEquals(plain.toTags(), tagged.toTags() - listOf(listOf("content-warning", "u18")))
        assertFalse(Nip71Video.parse(sign(plain.toUnsigned(1)))!!.contentWarningU18)
        assertTrue(Nip71Video.parse(sign(tagged.toUnsigned(1)))!!.contentWarningU18)
        assertTrue(Nip71Video.parse(tagged.toUnsigned(1))!!.contentWarningU18)
    }
}
