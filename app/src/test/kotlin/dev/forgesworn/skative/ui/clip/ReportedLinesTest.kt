package dev.forgesworn.skative.ui.clip

import dev.forgesworn.skative.data.db.ReportSeenEntity
import dev.forgesworn.skative.protocol.ReportType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The "Reported as ..." lines on a rider's own clip (decision 10). */
class ReportedLinesTest {

    private val me = "aa".repeat(32)
    private val ada = "bb".repeat(32)

    private fun row(reporter: String, type: ReportType, at: Long = 100, withdrawn: Boolean = false, id: String = "$reporter:$type") =
        ReportSeenEntity(
            id = id, owner = me, reporterPubkey = reporter, authorPubkey = me, itemKey = "30580:$me:c",
            nipType = type.nipValue, skativeType = type.label, isPrivate = false, withdrawn = withdrawn,
            note = "", createdAt = at, receivedAt = at * 1000,
        )

    private val names = mapOf(ada to "Ada")

    @Test
    fun `a friend is named and strangers are counted, one line per type`() {
        val lines = ReportedLines.of(
            listOf(
                row(ada, ReportType.HARASSMENT),
                row("cc".repeat(32), ReportType.HARASSMENT),
                row("dd".repeat(32), ReportType.HARASSMENT),
                row("ee".repeat(32), ReportType.SPAM, at = 50),
            ),
        ) { names[it] }

        assertEquals(2, lines.size)
        assertEquals(ReportedLine(ReportType.HARASSMENT, listOf("Ada"), 2), lines.first { it.type == ReportType.HARASSMENT })
        assertEquals(ReportedLine(ReportType.SPAM, emptyList(), 1), lines.first { it.type == ReportType.SPAM })
    }

    @Test
    fun `a withdrawn report drops off, and the same reporter twice is one`() {
        val lines = ReportedLines.of(
            listOf(
                row(ada, ReportType.NUDITY, withdrawn = true),
                row("cc".repeat(32), ReportType.SPAM, id = "one"),
                row("cc".repeat(32), ReportType.SPAM, id = "two"),
            ),
        ) { names[it] }

        assertEquals(listOf(ReportedLine(ReportType.SPAM, emptyList(), 1)), lines)
    }

    @Test
    fun `nothing reported is no lines`() {
        assertTrue(ReportedLines.of(emptyList()) { null }.isEmpty())
    }
}
