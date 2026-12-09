package dev.forgesworn.skative.core

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Sessions auto-group clips (decisions-v0.2 §3): clips on the same local date
 * whose source capture times fall within three hours of each other join the
 * same session.
 */
class SessionGrouperTest {

    private val zone: ZoneId = ZoneId.of("Europe/London")
    private val hour = 60 * 60 * 1000L

    private fun at(year: Int, month: Int, day: Int, hourOfDay: Int, minute: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hourOfDay, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun `no existing sessions means a new session`() {
        assertNull(SessionGrouper.assign(at(2026, 9, 6, 14), emptyList(), zone))
    }

    @Test
    fun `a clip two hours after an existing clip joins that session`() {
        val existing = listOf(SessionWindow("s1", "2026-09-06", listOf(at(2026, 9, 6, 12))))
        assertEquals("s1", SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `a clip four hours later starts a new session`() {
        val existing = listOf(SessionWindow("s1", "2026-09-06", listOf(at(2026, 9, 6, 10))))
        assertNull(SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `exactly three hours later still joins`() {
        val existing = listOf(SessionWindow("s1", "2026-09-06", listOf(at(2026, 9, 6, 11))))
        assertEquals("s1", SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `a clip earlier the same day joins a later session within the window`() {
        val existing = listOf(SessionWindow("s1", "2026-09-06", listOf(at(2026, 9, 6, 16))))
        assertEquals("s1", SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `a different local date never joins even inside three hours`() {
        // 23:30 and 00:30 are one hour apart but on different local dates.
        val existing = listOf(SessionWindow("s1", "2026-09-06", listOf(at(2026, 9, 6, 23, 30))))
        assertNull(SessionGrouper.assign(at(2026, 9, 7, 0, 30), existing, zone))
    }

    @Test
    fun `the session with the nearest clip wins`() {
        val existing = listOf(
            SessionWindow("morning", "2026-09-06", listOf(at(2026, 9, 6, 9), at(2026, 9, 6, 11))),
            SessionWindow("afternoon", "2026-09-06", listOf(at(2026, 9, 6, 13, 30))),
        )
        assertEquals("afternoon", SessionGrouper.assign(at(2026, 9, 6, 13), existing, zone))
    }

    @Test
    fun `a session with no clips and no time of its own is never joined`() {
        val existing = listOf(SessionWindow("s1", "2026-09-06", emptyList()))
        assertNull(SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `a session with no clips yet is placed by when it was made`() {
        // A train's session, and the session a scan makes when marking a
        // friend present, both exist before any claim does. Placed by nothing,
        // the afternoon's first clip started a second session for the same
        // afternoon and the train's clips went into that one instead.
        val existing = listOf(
            SessionWindow("train", "2026-09-06", emptyList(), createdAt = at(2026, 9, 6, 14)),
        )

        assertEquals("train", SessionGrouper.assign(at(2026, 9, 6, 15), existing, zone))
    }

    @Test
    fun `an empty session four hours earlier is still a different session`() {
        val existing = listOf(
            SessionWindow("morning", "2026-09-06", emptyList(), createdAt = at(2026, 9, 6, 9)),
        )

        assertNull(SessionGrouper.assign(at(2026, 9, 6, 14), existing, zone))
    }

    @Test
    fun `once a session has clips in it, the clips are what place it`() {
        // The session was opened at nine and nothing was filmed until the
        // evening; a clip at ten at night joins it on its footage, not on the
        // hour somebody happened to tap Save.
        val existing = listOf(
            SessionWindow(
                "evening",
                "2026-09-06",
                listOf(at(2026, 9, 6, 21)),
                createdAt = at(2026, 9, 6, 9),
            ),
        )

        assertEquals("evening", SessionGrouper.assign(at(2026, 9, 6, 22), existing, zone))
    }

    @Test
    fun `local date is formatted as an iso date in the given zone`() {
        assertEquals("2026-09-06", SessionGrouper.localDate(at(2026, 9, 6, 23, 30), zone))
        assertEquals("2026-09-07", SessionGrouper.localDate(at(2026, 9, 7, 0, 30), zone))
    }

    @Test
    fun `a missing capture time falls back to the import time`() {
        val importedAt = at(2026, 9, 6, 14)
        assertEquals(importedAt, SessionGrouper.captureTimeOf(capturedAt = null, importedAt = importedAt))
    }

    @Test
    fun `a present capture time is preferred over the import time`() {
        val captured = at(2026, 9, 6, 10)
        val imported = at(2026, 9, 6, 20)
        assertEquals(captured, SessionGrouper.captureTimeOf(capturedAt = captured, importedAt = imported))
    }

    @Test
    fun `a nonsensical zero capture time falls back to the import time`() {
        val imported = at(2026, 9, 6, 20)
        assertEquals(imported, SessionGrouper.captureTimeOf(capturedAt = 0L, importedAt = imported))
    }
}
