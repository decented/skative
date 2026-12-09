package dev.forgesworn.skative.ui.feed

import android.content.Context
import dev.forgesworn.skative.R
import dev.forgesworn.skative.data.db.PublicFeedEntity
import dev.forgesworn.skative.social.RemoteClaim
import dev.forgesworn.skative.ui.player.Shelf
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The Feed tab's rows, and the Friend page's one row (navigation overhaul §2, §3).
 *
 * The one place the rows are decided: the Feed tab and the Friend page draw
 * their cards from these shelves, and the player pages through the very same
 * shelves -- "what you see is what you swipe" is this object being the only
 * place a feed is cut into rows.
 *
 * - **A feed is one row per day**, newest day first, so it stays chronological
 *   like any social feed. Within a day, newest first, so swiping left goes
 *   back in time. The titles are "Today", "Yesterday", then the weekday and
 *   date ("Mon 6 Oct").
 * - **The chip filters the rows**, and a row the chip empties is not a row.
 * - **The Friend page is one row**, "Recent clips": that rider's clips,
 *   newest first.
 *
 * Pure, over the lists the screens already hold, with the day and the zone
 * passed in: midnight is a test, not a wait.
 */
object FeedShelves {

    /** A day row's id: `day:2026-10-08`, in the device's zone. */
    const val DAY_PREFIX: String = "day:"

    /** The Friend page's one row. */
    const val RECENT: String = "recent"

    /** A clip opened on its own because no row holds it (a notification, a game's move). */
    const val SINGLE: String = "clip"

    /** Where the day lines fall: the zone the device is in, and which day it is there now. */
    data class Calendar(val zone: ZoneId, val today: LocalDate) {
        companion object {
            fun now(clock: Clock = Clock.systemDefaultZone()): Calendar = Calendar(clock.zone, LocalDate.now(clock))
        }
    }

    /** The words a day row is titled with; [date] names every day before yesterday. */
    class Titles(
        val today: String,
        val yesterday: String,
        /**
         * The one-clip shelf's title (review P2-2): a fixed word, never the
         * clip's own text. That shelf is exactly a clip the report-filtered
         * feed does not hold -- one the rider hid, or a stranger's -- and its
         * title is in the always-on header, over the cover.
         */
        val clip: String = DEFAULT_CLIP_TITLE,
        val date: (LocalDate) -> String,
    ) {

        fun of(day: LocalDate, calendar: Calendar): String = when (day) {
            calendar.today -> today
            calendar.today.minusDays(1) -> yesterday
            else -> date(day)
        }

        companion object {
            /** For a test's Titles; the app's comes from `player_crumb_clip`. */
            const val DEFAULT_CLIP_TITLE = "Clip"

            /**
             * The app's words, and the date in the device's own order: "Mon 6
             * Oct" in Britain, "Mon, Oct 6" in the US -- a short weekday, the
             * day and a short month, however the locale says that.
             */
            fun from(context: Context, locale: Locale = Locale.getDefault()): Titles {
                val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "EEEdMMM")
                val format = DateTimeFormatter.ofPattern(pattern, locale)
                return Titles(
                    today = context.getString(R.string.feed_today),
                    yesterday = context.getString(R.string.feed_yesterday),
                    clip = context.getString(R.string.player_crumb_clip),
                    date = { day -> format.format(day) },
                )
            }
        }
    }

    fun dayId(day: LocalDate): String = DAY_PREFIX + day

    /** The Friends feed as one chip shows it: a row per day. */
    fun friends(feed: List<RemoteClaim>, chip: FeedChip, calendar: Calendar, titles: Titles): List<Shelf> =
        byDay(feed.filter { chip.admits(it) }, { it.createdAt }, { it.address }, calendar, titles)

    /**
     * The Everyone feed as a page of it stands: a row per day.
     *
     * The chip has already been applied by the query that read the page --
     * the screen and the player run the same one. A row with nothing playable
     * in it is not a card here: the player could not page to it, and a card
     * that opened some other clip would be the app lying about what it shows.
     */
    fun everyone(rows: List<PublicFeedEntity>, calendar: Calendar, titles: Titles): List<Shelf> =
        byDay(rows.filter { !it.videoUrl.isNullOrBlank() }, { it.createdAt }, { it.id }, calendar, titles)

    /** One rider's clips on their page: one row, newest first, empty rows dropped. */
    fun friendPage(claims: List<RemoteClaim>, pubkey: String, title: String): List<Shelf> =
        listOf(
            Shelf(
                RECENT,
                title,
                claims.filter { it.authorPubkey.equals(pubkey, ignoreCase = true) }
                    .sortedWith(compareByDescending<RemoteClaim> { it.createdAt }.thenBy { it.address })
                    .map { it.address },
            ),
        ).filter { it.items.isNotEmpty() }

    /**
     * The player's rows for the Feed origin (§3's notifications row): the
     * day rows when one of them holds the clip it opens on, else that clip
     * on its own -- a friend's clip the feed does not hold (a stranger's
     * claim fetched from a relay, a move in a game, a clip the rider hid) is
     * one shelf of one, titled "Clip" ([Titles.clip]) and never with the
     * clip's own text, rather than a feed it is not in.
     *
     * [opened] is that clip, when the device has it at all; until it does,
     * the day rows stand.
     */
    fun feedOrigin(
        feed: List<RemoteClaim>,
        chip: FeedChip,
        startId: String,
        opened: RemoteClaim?,
        calendar: Calendar,
        titles: Titles,
    ): List<Shelf> {
        val days = friends(feed, chip, calendar, titles)
        val inRows = days.any { row -> row.items.any { it.equals(startId, ignoreCase = true) } }
        if (inRows || opened == null) return days
        return listOf(Shelf(SINGLE, titles.clip, listOf(opened.address)))
    }

    /**
     * Newest first with the id as a tie-break, so two clips posted in the same
     * second cannot come out in different orders on the screen and in the
     * player; then cut at each midnight in [Calendar.zone].
     */
    private fun <T> byDay(
        items: List<T>,
        createdAtSeconds: (T) -> Long,
        id: (T) -> String,
        calendar: Calendar,
        titles: Titles,
    ): List<Shelf> = items
        .filter { createdAtSeconds(it) in Long.MIN_VALUE / 1000..Long.MAX_VALUE / 1000 }
        .sortedWith(compareByDescending(createdAtSeconds).thenBy(id))
        // groupBy keeps the order keys were first seen in: newest day first.
        .groupBy { Instant.ofEpochSecond(createdAtSeconds(it)).atZone(calendar.zone).toLocalDate() }
        .map { (day, clips) -> Shelf(dayId(day), titles.of(day, calendar), clips.map(id)) }
}
