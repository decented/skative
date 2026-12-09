package dev.forgesworn.skative.ui.feed

import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.social.ReportPreview
import dev.forgesworn.skative.social.ReportTarget
import dev.forgesworn.skative.data.db.MyReportEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class ReportSheetRulesTest {

    @Test
    fun `the chips are grouped A, B, C and each type is in exactly its own tier`() {
        assertEquals(listOf(ReportTier.A, ReportTier.B, ReportTier.C), ReportSheetRules.groups.map { it.first })
        ReportSheetRules.groups.forEach { (tier, types) -> types.forEach { assertEquals(tier, it.tier) } }
        val all = ReportSheetRules.groups.flatMap { it.second }
        assertEquals(ReportType.entries.toSet(), all.toSet())
        assertEquals(all.size, all.toSet().size, "no chip twice")
    }

    @Test
    fun `the copy table's order within each tier`() {
        val byTier = ReportSheetRules.groups.toMap()
        assertEquals(listOf(ReportType.ILLEGAL, ReportType.MALWARE), byTier[ReportTier.A])
        assertEquals(listOf(ReportType.NUDITY, ReportType.HARASSMENT, ReportType.VIOLENCE), byTier[ReportTier.B])
        assertEquals(
            listOf(ReportType.PROFANITY, ReportType.SPAM, ReportType.IMPERSONATION, ReportType.OTHER),
            byTier[ReportTier.C],
        )
    }

    @Test
    fun `an account-only report that would be private cannot be sent, nothing else is blocked`() {
        assertFalse(ReportSheetRules.canSend(ReportPreview(isPrivate = true, needsItem = true), busy = false))
        assertTrue(ReportSheetRules.canSend(ReportPreview(isPrivate = true, needsItem = false), busy = false))
        assertTrue(ReportSheetRules.canSend(ReportPreview(isPrivate = false, needsItem = false), busy = false))
        // The audience must be known before a report can leave the phone.
        assertFalse(ReportSheetRules.canSend(null, busy = false))
        assertFalse(ReportSheetRules.canSend(null, busy = true))
    }

    @Test
    fun `a failed audience lookup blocks sending until a fresh retry succeeds`() = runBlocking {
        var attempts = 0
        val lookup: suspend () -> ReportPreview = {
            attempts += 1
            if (attempts == 1) throw java.io.IOException("offline")
            ReportPreview(isPrivate = true, needsItem = false)
        }
        assertFalse(ReportSheetRules.canSend(ReportPreviewState.Loading, busy = false))
        val failed = loadReportPreview(lookup)
        assertIs<ReportPreviewState.Failed>(failed)
        assertFalse(ReportSheetRules.canSend(failed, busy = false))
        val retried = loadReportPreview(lookup)
        assertEquals(2, attempts)
        assertTrue(ReportSheetRules.canSend(retried, busy = false))
        assertFalse(ReportSheetRules.canSend(retried, busy = true))
    }

    @Test
    fun `a cancelled audience lookup does not become a failed or successful preview`() = runBlocking {
        assertFailsWith<CancellationException> { loadReportPreview { throw CancellationException("closed") } }
        Unit
    }

    @Test
    fun `report management opens only the report for this author and item`() {
        val author = "a".repeat(64)
        val item = MyReportEntity("r1", "me", author, type = "spam", note = "note", createdAt = 1, targetAddress = "30596:$author:t1")
        val account = item.copy(id = "r2", targetAddress = null)
        val reports = listOf(item, account)
        assertEquals(item, reportForTarget(reports, ReportTarget(author, address = item.targetAddress)))
        assertEquals(account, reportForTarget(reports, ReportTarget(author)))
        assertEquals(null, reportForTarget(reports, ReportTarget("another", address = item.targetAddress)))
        assertEquals(null, reportForTarget(reports, ReportTarget(author, address = "30596:$author:t2")))
        assertEquals(null, reportForTarget(emptyList(), ReportTarget(author, address = item.targetAddress)), "after withdrawal the action returns to Report")
    }
}
