package dev.forgesworn.skative.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** An existing session and the capture times of the clips already in it. */
data class SessionWindow(
    val sessionId: String,
    /** ISO-8601 local date, `YYYY-MM-DD`. */
    val date: String,
    val captureTimes: List<Long>,
    /**
     * When the session itself was made, for a session that has no clips yet.
     *
     * Two things mint a session before a single claim exists: a train, filed
     * before any of its segments has been cut, and marking a friend present at
     * a scan. With nothing but capture times to go on, a window like that
     * matched nothing, so the first clip of the afternoon started a *second*
     * session -- and the train's clips ended up filed apart from the train.
     *
     * Null where the caller has nothing to offer, in which case an empty
     * window still joins nothing, as it always did.
     */
    val createdAt: Long? = null,
)

/**
 * Auto-grouping of clips into sessions (decisions-v0.2 §3): clips whose source
 * capture times fall within three hours of each other on the same local date
 * belong to the same session.
 */
object SessionGrouper {

    const val WINDOW_MS = 3 * 60 * 60 * 1000L

    /** The session a clip filmed at [capturedAt] joins, or null if it starts a new one. */
    fun assign(
        capturedAt: Long,
        existingSessions: List<SessionWindow>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String? {
        val date = localDate(capturedAt, zone)
        return existingSessions
            .filter { it.date == date }
            .mapNotNull { session ->
                // A session with no clips in it is placed by when it was made
                // -- see [SessionWindow.createdAt]. Only as a fallback: once
                // there is footage in it, the footage is the better answer.
                val times = session.captureTimes.ifEmpty { listOfNotNull(session.createdAt) }
                val nearest = times.minOfOrNull { kotlin.math.abs(it - capturedAt) }
                if (nearest != null && nearest <= WINDOW_MS) session.sessionId to nearest else null
            }
            .minByOrNull { it.second }
            ?.first
    }

    fun localDate(timestampMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DateTimeFormatter.ISO_LOCAL_DATE.format(Instant.ofEpochMilli(timestampMs).atZone(zone))

    /**
     * The time a clip counts as filmed at. Some videos carry no usable capture
     * metadata, in which case the moment it was imported is the best we have.
     */
    /**
     * Midnight local time on [date], as milliseconds.
     *
     * The inverse of [localDate], and lossy on purpose: a session knows the
     * day it happened and nothing finer, so re-cutting a train saved yesterday
     * files its clips under yesterday rather than under whenever the retry
     * happened. An unparseable date reads as null rather than as today.
     */
    fun startOfDay(date: String, zone: ZoneId = ZoneId.systemDefault()): Long? = runCatching {
        java.time.LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()
    }.getOrNull()

    fun captureTimeOf(capturedAt: Long?, importedAt: Long): Long =
        if (capturedAt != null && capturedAt > 0L) capturedAt else importedAt
}
