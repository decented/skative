package dev.forgesworn.skative.notify

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Leaving the app marks what is there at that moment and does not wait for
 * anything still arriving (re-review R-P2-2): whatever lands afterwards was
 * never shown, so the next background check must tell the rider about it.
 */
class LeavingCheckTest {

    private val me = "a".repeat(64)

    private class MapLedger : InboxLedger {
        val states = mutableMapOf<String, LedgerState>()
        override suspend fun load(owner: String) = states[owner]
        override suspend fun save(owner: String, state: LedgerState) { states[owner] = state }
        override suspend fun clearAll() = states.clear()
    }

    private class FakeSource(var items: List<InboxItem> = emptyList()) : InboxSource {
        override suspend fun items(me: String, now: Long): List<InboxItem> = items
    }

    private val ledger = MapLedger()
    private val posted = mutableListOf<List<InboxNote>>()
    private val source = FakeSource()
    private var enabled = true

    private val notifier = InboxNotifier(
        sources = listOf(source),
        heldWraps = { 0 },
        ledger = ledger,
        poster = { posted += it },
        activePubkey = { me },
        isForeground = { false },
    )

    private val leaving = LeavingCheck(enabled = { enabled }, notifier = notifier, now = { 1_000L })

    private fun item(key: String) = InboxItem(key, key, InboxTarget.Friends)

    @Test
    fun `leaving marks what is there, and what lands afterwards is notified by the next check`() = runBlocking {
        source.items = listOf(item("offer:1"))
        assertEquals(InboxNotifier.Outcome.SEEDED, notifier.check(1))

        // The rider sees one more thing and leaves; a second lands just after.
        source.items = listOf(item("offer:1"), item("offer:2"))
        assertEquals(InboxNotifier.Outcome.LEDGER_ONLY, leaving.run())
        source.items = listOf(item("offer:1"), item("offer:2"), item("offer:3"))

        assertEquals(listOf("offer:1", "offer:2"), ledger.states[me]?.keys, "only what was there at that moment")
        assertTrue(posted.isEmpty(), "leaving says nothing")
        assertEquals(InboxNotifier.Outcome.POSTED, notifier.check(2))
        assertEquals(listOf("offer:3"), posted.flatten().map { it.title })
    }

    @Test
    fun `leaving with notifications off does not touch the ledger`() = runBlocking {
        enabled = false
        assertEquals(null, leaving.run())
        assertEquals(null, ledger.states[me])
    }
}
