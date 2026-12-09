package dev.forgesworn.skative.notify

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** §25d: what the inbox check decides, against fake sources, a map for a ledger and a list for a poster. */
class InboxNotifierTest {

    private val me = "a".repeat(64)

    private class MapLedger : InboxLedger {
        val states = mutableMapOf<String, LedgerState>()
        override suspend fun load(owner: String) = states[owner]
        override suspend fun save(owner: String, state: LedgerState) { states[owner] = state }
        override suspend fun clearAll() = states.clear()
    }

    private class FakeSource(var items: List<InboxItem> = emptyList(), var failing: Boolean = false) : InboxSource {
        override suspend fun items(me: String, now: Long): List<InboxItem> {
            if (failing) error("unreadable")
            return items
        }
    }

    private val ledger = MapLedger()
    private val posted = mutableListOf<List<InboxNote>>()
    private val source = FakeSource()
    private var held = 0
    private var loggedIn: String? = me
    private var foreground = false

    private val notifier = InboxNotifier(
        sources = listOf(source),
        heldWraps = { held },
        ledger = ledger,
        poster = { posted += it },
        activePubkey = { loggedIn },
        isForeground = { foreground },
    )

    private fun item(key: String, title: String = key, target: InboxTarget = InboxTarget.Friends) = InboxItem(key, title, target)

    private fun check() = runBlocking { notifier.check(now = 1_000) }

    private fun titles() = posted.flatten().map { it.title }

    /** Seeds with [existing], so the next check is a real one. */
    private fun seeded(vararg existing: InboxItem) {
        source.items = existing.toList()
        assertEquals(InboxNotifier.Outcome.SEEDED, check())
        posted.clear()
    }

    @Test
    fun `the first check seeds the ledger and says nothing`() {
        source.items = listOf(item("offer:1"), item("vouch:2"))
        held = 4

        assertEquals(InboxNotifier.Outcome.SEEDED, check())

        assertTrue(posted.isEmpty())
        assertEquals(listOf("offer:1", "vouch:2"), ledger.states[me]?.keys)
        assertEquals(4, ledger.states[me]?.heldCount)
    }

    @Test
    fun `a new item notifies once and never again`() {
        seeded(item("offer:1"))
        source.items = listOf(item("offer:1"), item("offer:2", "Sam sent you a clip"))

        assertEquals(InboxNotifier.Outcome.POSTED, check())
        assertEquals(listOf("Sam sent you a clip"), titles())

        posted.clear()
        assertEquals(InboxNotifier.Outcome.QUIET, check())
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a game's key changes with each move, so the next move notifies again`() {
        seeded(item("game:g1:1"))
        source.items = listOf(item("game:g1:2", "Your move in SKATE with Sam", InboxTarget.Game("g1")))

        assertEquals(InboxNotifier.Outcome.POSTED, check())
        assertEquals(InboxTarget.Game("g1"), posted.single().single().target)

        posted.clear()
        source.items = listOf(item("game:g1:4", "Your move in SKATE with Sam", InboxTarget.Game("g1")))
        assertEquals(InboxNotifier.Outcome.POSTED, check())
    }

    @Test
    fun `up to three are posted singly`() {
        seeded()
        source.items = listOf(item("offer:1"), item("offer:2"), item("offer:3"))

        check()

        assertEquals(3, posted.single().size)
        assertEquals(3, posted.single().map { it.id }.toSet().size, "each has its own id")
    }

    @Test
    fun `more than three become one summary of all of them`() {
        seeded()
        source.items = (1..5).map { item("offer:$it") }

        check()

        assertEquals(listOf("5 new things in Skative"), titles())
    }

    @Test
    fun `the held-wrap line appears only when the count rose and nothing specific was new`() {
        seeded()
        held = 2
        assertEquals(InboxNotifier.Outcome.POSTED, check())
        assertEquals(listOf(InboxCopy.HELD_WRAPS), titles())
        assertEquals("Something from a friend is waiting. Open Skative, with My Signet on, to see it.", InboxCopy.HELD_WRAPS)

        posted.clear()
        assertEquals(InboxNotifier.Outcome.QUIET, check(), "the same count is not news")

        // Rose again, but something readable came too: the specific line wins.
        held = 3
        source.items = listOf(item("offer:9", "Sam sent you a clip"))
        check()
        assertEquals(listOf("Sam sent you a clip"), titles())

        // Falling (Signet opened some) says nothing, and lowers the bar for the next rise.
        posted.clear()
        held = 0
        assertEquals(InboxNotifier.Outcome.QUIET, check())
        held = 1
        assertEquals(InboxNotifier.Outcome.POSTED, check())
    }

    @Test
    fun `logged out does nothing at all`() {
        loggedIn = null
        source.items = listOf(item("offer:1"))

        assertEquals(InboxNotifier.Outcome.LOGGED_OUT, check())

        assertTrue(posted.isEmpty())
        assertTrue(ledger.states.isEmpty())
    }

    @Test
    fun `in the foreground the ledger moves on and nothing is posted`() {
        seeded()
        foreground = true
        source.items = listOf(item("offer:1"))
        held = 2

        assertEquals(InboxNotifier.Outcome.FOREGROUND, check())
        assertTrue(posted.isEmpty())
        assertEquals(listOf("offer:1"), ledger.states[me]?.keys)
        assertEquals(2, ledger.states[me]?.heldCount)

        // Once it is in the background again, it is not told about what it saw.
        foreground = false
        assertEquals(InboxNotifier.Outcome.QUIET, check())
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `the ledger keeps the newest 500 keys`() {
        seeded()
        source.items = (1..450).map { item("offer:$it") }
        check()
        source.items = (451..600).map { item("offer:$it") }
        check()

        val keys = ledger.states.getValue(me).keys
        assertEquals(500, keys.size)
        assertEquals("offer:101", keys.first())
        assertEquals("offer:600", keys.last())
    }

    @Test
    fun `the ledger is per rider`() {
        seeded(item("offer:1"))
        loggedIn = "b".repeat(64)
        source.items = listOf(item("offer:1"))

        assertEquals(InboxNotifier.Outcome.SEEDED, check(), "the other rider has not been seeded")
        assertEquals(setOf(me, "b".repeat(64)), ledger.states.keys)
    }

    @Test
    fun `an unreadable source does not silence the others, or seed a partial ledger`() {
        val broken = FakeSource(failing = true)
        val working = FakeSource(listOf(item("offer:1")))
        val notifier = InboxNotifier(listOf(broken, working), { 0 }, ledger, { posted += it }, { me }, { false })

        assertEquals(InboxNotifier.Outcome.QUIET, runBlocking { notifier.check(1) }, "not seeded from half a read")
        assertTrue(ledger.states.isEmpty())

        broken.failing = false
        assertEquals(InboxNotifier.Outcome.SEEDED, runBlocking { notifier.check(2) })

        broken.items = listOf(item("vouch:1", "Sam vouched your kickflip"))
        assertEquals(InboxNotifier.Outcome.POSTED, runBlocking { notifier.check(3) })
    }

    @Test
    fun `ledger trimming is pure, and what is still current is never the part that goes`() {
        val state = LedgerState(listOf("a", "b"), heldCount = 0)

        assertEquals(listOf("a", "b", "c"), state.after(listOf(item("b"), item("c")), 1).keys)
        assertEquals(listOf("b", "c", "d"), state.after(listOf(item("c"), item("d")), 1, cap = 3).keys)
        // "a" is still current, so it moves to the newest end and "b" goes instead.
        assertEquals(listOf("c", "d", "a"), LedgerState(listOf("a", "b", "c", "d"), 0).after(listOf(item("a")), 0, cap = 3).keys)
        // More current than the cap: none of them is trimmed.
        assertEquals(listOf("x", "y", "z"), LedgerState(emptyList(), 0).after(listOf(item("x"), item("y"), item("z")), 0, cap = 2).keys)
    }

    @Test
    fun `a vouch that stays current is not notified again after 500 newer keys`() {
        seeded(item("vouch:old"))
        source.items = listOf(item("vouch:old")) + (1..450).map { item("offer:$it") }
        check()
        posted.clear()
        source.items = listOf(item("vouch:old")) + (451..900).map { item("offer:$it") }
        check()
        posted.clear()

        assertEquals(InboxNotifier.Outcome.QUIET, check(), "the old vouch survived the trim")
        assertTrue("vouch:old" in ledger.states.getValue(me).keys)
    }

    @Test
    fun `a ledger-only check moves the ledger on and posts nothing`() {
        seeded()
        source.items = listOf(item("offer:1"))
        held = 2

        assertEquals(InboxNotifier.Outcome.LEDGER_ONLY, runBlocking { notifier.check(now = 1_000, post = false) })

        assertTrue(posted.isEmpty())
        assertEquals(listOf("offer:1"), ledger.states[me]?.keys)
        assertEquals(2, ledger.states[me]?.heldCount)
        assertEquals(InboxNotifier.Outcome.QUIET, check(), "seen in the app, so not told about later")
    }

    @Test
    fun `a game has one notification id however many moves it has seen`() {
        assertEquals(InboxNotifier.idFor("game:g1:2"), InboxNotifier.idFor("game:g1:4"))
        assertTrue(InboxNotifier.idFor("game:g1:2") != InboxNotifier.idFor("game:g2:2"))
        assertTrue(InboxNotifier.idFor("offer:1") != InboxNotifier.idFor("offer:2"))
    }

    @Test
    fun `a target survives the intent extra, and an unknown one is nothing`() {
        for (target in listOf(InboxTarget.Game("g-1"), InboxTarget.Friends, InboxTarget.Bag)) {
            assertEquals(target, InboxTarget.decode(target.encode()))
        }
        assertEquals(null, InboxTarget.decode("settings"))
        assertEquals(null, InboxTarget.decode("game:"))
        assertEquals(null, InboxTarget.decode(null))
    }

    @Test
    fun `the copy is the plan's`() {
        assertEquals("Your move in SKATE with Sam", InboxCopy.yourMove("Sam", "SKATE"))
        assertEquals("Sam sent you a clip", InboxCopy.sentClip("Sam"))
        assertEquals("Sam vouched your Switch Kickflip on Ledge", InboxCopy.vouched("Sam", "Switch Kickflip on Ledge"))
        assertEquals("Sam wants to see: Kickflip", InboxCopy.wantsToSee("Sam", "Kickflip"))
        assertEquals("From friends", InboxCopy.CHANNEL_NAME)
    }

    @Test
    fun `every note says which rider it was posted for`() {
        seeded()
        source.items = listOf(item("offer:1"), item("offer:2"))
        check()
        assertTrue(posted.flatten().all { it.owner == me })
    }

    @Test
    fun `the held-wraps note says which rider it was posted for too`() {
        seeded()
        held = 5
        check()
        assertEquals(me, posted.single().single().owner, "the generic held-wraps note too")
    }

    @Test
    fun `the posted notifications are cleared when the rider logs out or changes`() = runBlocking {
        var cleared = 0
        val poster = object : InboxPoster {
            override fun post(notes: List<InboxNote>) = Unit
            override fun cancelAll() { cleared++ }
        }
        val owner = kotlinx.coroutines.flow.MutableStateFlow<String?>(me)
        val job = CoroutineScope(Dispatchers.Unconfined).launch {
            poster.cancelWhenRiderLeaves(owner)
        }

        assertEquals(0, cleared, "starting up as the same rider clears nothing")
        owner.value = null
        assertEquals(1, cleared, "logging out")
        owner.value = "someone-else"
        assertEquals(1, cleared, "logging in from nothing has nothing of the last rider's to clear")
        owner.value = "a-third"
        assertEquals(2, cleared, "switching rider")
        job.cancel()
    }
}
