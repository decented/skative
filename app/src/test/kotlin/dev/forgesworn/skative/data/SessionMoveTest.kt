package dev.forgesworn.skative.data

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Moving a clip between sessions (decisions-v0.2 §3).
 *
 * The write itself is two UPDATEs; what needs thinking about is what becomes
 * of the session the clip left, and this is where that lives.
 */
class SessionMoveTest {

    @Test
    fun `a clip joining a busier session leaves its own session standing`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = "s2",
            targetExists = true,
            claimsInCurrentSession = 3,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.Move(targetSessionId = "s2", emptiedSessionId = null), plan)
    }

    @Test
    fun `the last clip out of a session takes the session with it`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = "s2",
            targetExists = true,
            claimsInCurrentSession = 1,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.Move(targetSessionId = "s2", emptiedSessionId = "s1"), plan)
    }

    @Test
    fun `a session a train still groups by is not swept away`() {
        // §15's trains group by session too, so "no claims left" is not the
        // same thing as "nothing left".
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = "s2",
            targetExists = true,
            claimsInCurrentSession = 1,
            trainsInCurrentSession = 1,
        )
        assertEquals(SessionMove.Plan.Move(targetSessionId = "s2", emptiedSessionId = null), plan)
    }

    @Test
    fun `a new session of its own is a move with nowhere named yet`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = null,
            targetExists = true,
            claimsInCurrentSession = 4,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.Move(targetSessionId = null, emptiedSessionId = null), plan)
    }

    @Test
    fun `a clip already alone in its session is left where it is`() {
        // Otherwise "start a new session" would make a second session, move the
        // clip into it and delete the first: a new id for no change at all.
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = null,
            targetExists = true,
            claimsInCurrentSession = 1,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.AlreadyThere, plan)
    }

    @Test
    fun `a clip alone in a session a train holds can still be pulled out of it`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = null,
            targetExists = true,
            claimsInCurrentSession = 1,
            trainsInCurrentSession = 2,
        )
        assertEquals(SessionMove.Plan.Move(targetSessionId = null, emptiedSessionId = null), plan)
    }

    @Test
    fun `moving a clip to the session it is already in does nothing`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = "s1",
            targetExists = true,
            claimsInCurrentSession = 3,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.AlreadyThere, plan)
    }

    @Test
    fun `a session that has gone since the sheet was drawn is refused`() {
        val plan = SessionMove.plan(
            currentSessionId = "s1",
            targetSessionId = "s2",
            targetExists = false,
            claimsInCurrentSession = 3,
            trainsInCurrentSession = 0,
        )
        assertEquals(SessionMove.Plan.NoSuchSession, plan)
    }
}
