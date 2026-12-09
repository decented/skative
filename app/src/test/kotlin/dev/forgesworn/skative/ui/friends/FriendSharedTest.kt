package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "What they've shared" and "They've landed, you haven't" (§36b, Part A). */
class FriendSharedTest {

    private fun theirs(
        trick: String,
        context: String? = "flat",
        modifiers: List<String> = emptyList(),
        outcome: String = "landed",
        sport: String = "skate",
    ) = SharedClaimFact(sport, trick, context, modifiers, outcome)

    private fun mine(trick: String, context: String = "flat", modifiers: List<String> = emptyList(), outcome: Outcome = Outcome.LANDED, sport: Sport = Sport.SKATE) =
        MyClaimFact(TrickVariantKey.of(sport, trick, context, modifiers), outcome)

    @Test
    fun `a variant shared twice is one row, counted`() {
        val result = FriendShared.of(listOf(theirs("kickflip"), theirs("heelflip"), theirs("kickflip")), emptyList())

        assertEquals(listOf("kickflip", "heelflip"), result.shared.map { it.key.trickId })
        assertEquals(listOf(2, 1), result.shared.map { it.times })
    }

    @Test
    fun `modifier order does not make a second variant`() {
        val result = FriendShared.of(
            listOf(theirs("kickflip", modifiers = listOf("switch", "fakie-out")), theirs("kickflip", modifiers = listOf("fakie-out", "switch"))),
            emptyList(),
        )

        assertEquals(1, result.shared.size)
        assertEquals(2, result.shared.single().times)
    }

    @Test
    fun `different modifiers or context are different variants`() {
        val result = FriendShared.of(
            listOf(theirs("kickflip"), theirs("kickflip", modifiers = listOf("switch")), theirs("kickflip", context = "ledge")),
            emptyList(),
        )
        assertEquals(3, result.shared.size)
    }

    @Test
    fun `only a landed claim of theirs is shared`() {
        val result = FriendShared.of(
            listOf(theirs("a", outcome = "bail"), theirs("b", outcome = "fail"), theirs("c", outcome = "sketchy"), theirs("d")),
            emptyList(),
        )
        assertEquals(listOf("d"), result.shared.map { it.key.trickId })
    }

    @Test
    fun `an outcome this build does not know reads as landed`() {
        val result = FriendShared.of(listOf(theirs("a", outcome = "something-new")), emptyList())
        assertEquals(1, result.shared.size)
    }

    @Test
    fun `a missing context is the blank context`() {
        val result = FriendShared.of(listOf(theirs("a", context = null)), listOf(mine("a", context = "")))
        assertEquals("", result.shared.single().key.contextId)
        assertTrue(result.notYetYours.isEmpty())
    }

    @Test
    fun `a variant the rider has landed is not on the you haven't list, but is still shared`() {
        val result = FriendShared.of(listOf(theirs("kickflip"), theirs("heelflip")), listOf(mine("kickflip")))

        assertEquals(listOf("kickflip", "heelflip"), result.shared.map { it.key.trickId })
        assertEquals(listOf("heelflip"), result.notYetYours.map { it.key.trickId })
    }

    @Test
    fun `a bail of the riders does not count as landing it`() {
        val result = FriendShared.of(
            listOf(theirs("kickflip")),
            listOf(mine("kickflip", outcome = Outcome.BAIL), mine("kickflip", outcome = Outcome.SKETCHY)),
        )
        assertEquals(1, result.notYetYours.size)
    }

    @Test
    fun `landing it with other modifiers is not landing the same variant`() {
        val result = FriendShared.of(
            listOf(theirs("kickflip", modifiers = listOf("fakie-out", "switch"))),
            listOf(mine("kickflip", modifiers = listOf("switch"))),
        )
        assertEquals(1, result.notYetYours.size)
    }

    @Test
    fun `the riders landing in another sport does not count`() {
        val result = FriendShared.of(
            listOf(theirs("ollie", sport = "skate")),
            listOf(mine("ollie", sport = Sport.BMX)),
        )
        assertEquals(1, result.notYetYours.size)
    }

    @Test
    fun `an unknown sport is skipped`() {
        val result = FriendShared.of(listOf(theirs("a", sport = "curling"), theirs("b")), emptyList())
        assertEquals(listOf("b"), result.shared.map { it.key.trickId })
    }

    @Test
    fun `rows group by sport in the listed order and an empty sport has no group`() {
        val result = FriendShared.of(listOf(theirs("a", sport = "bmx"), theirs("b"), theirs("c", sport = "bmx")), emptyList())
        val groups = FriendShared.bySport(result.shared) { it.key.sport }

        assertEquals(listOf(Sport.SKATE, Sport.BMX), groups.map { it.first })
        assertEquals(listOf("a", "c"), groups.last().second.map { it.key.trickId })
    }

    @Test
    fun `the times mark shows only above one`() {
        assertEquals("", FriendShared.timesMark(1))
        assertEquals("×3", FriendShared.timesMark(3))
    }
}
