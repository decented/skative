package dev.forgesworn.skative.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import dev.forgesworn.skative.core.EventTimes

/**
 * "Add to calendar" (§35 session 3, review): an `Intent.ACTION_INSERT`
 * against `CalendarContract`, so the phone's own calendar app does the
 * writing, in its own UI, and Skative never asks for the calendar
 * permission at all -- the same reason [sendFile] never asks for storage.
 *
 * [insert] is [EventTimes.calendarInsert]'s answer for the event's own
 * `EventWhen`, worked out there rather than here so the one rule about
 * turning a date-based event into an all-day insert and a time-based one
 * into its own instants is in one place and unit-tested without a device.
 *
 * Returns whether an activity actually answered the intent, for the same
 * reason [sendFile] does: a phone with no calendar app installed is not
 * something to crash on.
 */
fun addToCalendar(
    context: Context,
    title: String,
    description: String,
    location: String?,
    insert: EventTimes.CalendarInsert,
): Boolean {
    val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
        putExtra(CalendarContract.Events.TITLE, title)
        putExtra(CalendarContract.Events.DESCRIPTION, description)
        location?.takeIf { it.isNotBlank() }?.let { putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, insert.startMillis)
        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, insert.endMillis)
        putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, insert.allDay)
    }
    return try {
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
