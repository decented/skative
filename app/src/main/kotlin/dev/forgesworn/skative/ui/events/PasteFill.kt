package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.PastedEvent
import dev.forgesworn.skative.core.PlaceMatcher
import dev.forgesworn.skative.core.PriceFields
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotSearch
import dev.forgesworn.skative.ui.spots.SpotSuggestion
import dev.forgesworn.skative.ui.spots.SuggestionKind
import java.time.LocalDate
import java.time.LocalTime

/** What "Fill in from the link" said about the page, as the line under the button. */
enum class PasteResult {
    FILLED,
    TITLE_ONLY,
    TITLE_AND_DESCRIPTION_ONLY,
    FAILED,
}

/**
 * The names of the form's fields that still hold a pre-fill from a pasted page.
 *
 * A field in [AddEventUiState.filled] was written by "Fill in from the link"
 * and has not been touched since, so a second paste may replace it. A field the
 * rider typed in is not in the set, and nothing here overwrites it.
 */
internal object Filled {
    const val TITLE = "title"
    const val DATE = "date"
    const val LAST_DATE = "lastDate"
    const val TIMED = "timed"
    const val START_TIME = "startTime"
    const val END_TIME = "endTime"
    const val PRICE_LABEL = "priceLabel"
    const val PRICE_AMOUNT = "priceAmount"
    const val URL = "url"
    const val DESCRIPTION = "description"
    const val COARSE = "coarse"
}

/**
 * The form after pasting an event's page (docs/plans/2026-10-05-paste-a-link-event.md).
 *
 * Pure, so the rule that matters -- **never overwrite what the rider typed** --
 * is a property of this function and not of the screen around it. A field is
 * written only if it is empty or still holds an earlier pre-fill; the date is
 * the one field with a default, next Saturday, and that default counts as
 * empty for a new event (but never for an edit, whose date is the event's).
 *
 * The place is only ever *suggested*: a spot chip for the rider to tap, plus
 * the venue's own coarse cell as the fallback where the page gave coordinates.
 * In edit mode the kind of event is fixed, so times are filled only into a
 * form that is already timed.
 */
internal fun AddEventUiState.filledFrom(pasted: PastedEvent, spots: List<Spot>): AddEventUiState {
    val filledNow = filled.toMutableSet()

    fun writable(key: String, current: String) = current.isBlank() || key in filledNow
    fun fill(key: String, current: String, value: String?): String {
        if (value.isNullOrBlank() || !writable(key, current)) return current
        filledNow += key
        return value
    }
    /** A field the page has nothing for: a stale pre-fill goes, anything else stays. */
    fun clearStale(key: String, current: String): String =
        if (key in filledNow) {
            filledNow -= key
            ""
        } else {
            current
        }

    var s = this
    val descriptionBefore = description
    s = s.copy(
        title = fill(Filled.TITLE, s.title, pasted.title),
        description = fill(Filled.DESCRIPTION, s.description, pasted.description),
        url = fill(Filled.URL, s.url, pasted.url),
    )

    if (pasted.source == PastedEvent.Source.OPEN_GRAPH) {
        val result = if (s.description != descriptionBefore) {
            PasteResult.TITLE_AND_DESCRIPTION_ONLY
        } else {
            PasteResult.TITLE_ONLY
        }
        return s.copy(filled = filledNow, pasteResult = result)
    }

    // ---- when -------------------------------------------------------------
    val start = pasted.startDate
    if (start != null) {
        // The default next Saturday is the form's guess and so is empty, until
        // the rider sets a date themselves.
        val dateIsOpen = writable(Filled.DATE, s.date) || (!isEditing && !dateTouched && s.date == nextSaturday().toString())
        if (dateIsOpen) {
            s = s.copy(date = start.toString())
            filledNow += Filled.DATE
        }
        val clock = pasted.startTime
        val lastDay = pasted.endDate
        val endClock = clock?.let { sessionEnd(start, it, lastDay, pasted.endTime) }
        // The page's times and last day belong to the page's date: a rider who
        // is announcing another day keeps their own, and gets none of these.
        if (s.date != start.toString()) {
            // Nothing more to say about when.
        } else if (clock != null && (lastDay == null || sessionFits(start, clock, lastDay, pasted.endTime))) {
            // A timed session. Edit mode cannot change the kind, so it fills
            // only a form that is already timed. The page's start and end go in
            // as a pair and only into an empty pair: a page end beside a start
            // the rider typed would publish an event of 23 hours.
            val pairIsOpen = writable(Filled.START_TIME, s.startTime) && writable(Filled.END_TIME, s.endTime)
            if (pairIsOpen) {
                if (!s.timed && !isEditing) {
                    s = s.copy(timed = true)
                    filledNow += Filled.TIMED
                }
                if (s.timed) {
                    s = s.copy(
                        startTime = fill(Filled.START_TIME, s.startTime, hhmm(clock)),
                        endTime = if (endClock != null) {
                            fill(Filled.END_TIME, s.endTime, hhmm(endClock))
                        } else {
                            clearStale(Filled.END_TIME, s.endTime)
                        },
                        lastDate = clearStale(Filled.LAST_DATE, s.lastDate),
                    )
                }
            }
        } else {
            // A whole day, or days: no clock, or a run too long for one session.
            if (s.timed && Filled.TIMED in filledNow && !isEditing) {
                s = s.copy(
                    timed = false,
                    startTime = clearStale(Filled.START_TIME, s.startTime),
                    endTime = clearStale(Filled.END_TIME, s.endTime),
                )
                filledNow -= Filled.TIMED
            }
            if (!s.timed) {
                val last = lastDay?.takeIf { it.isAfter(start) }
                s = s.copy(
                    lastDate = if (last != null) {
                        fill(Filled.LAST_DATE, s.lastDate, last.toString())
                    } else {
                        clearStale(Filled.LAST_DATE, s.lastDate)
                    },
                )
            }
        }
    }

    // ---- what it costs ----------------------------------------------------
    // Both fields or neither: a typed label beside a pasted amount is a price
    // nobody wrote.
    if (writable(Filled.PRICE_LABEL, s.priceLabel) && writable(Filled.PRICE_AMOUNT, s.priceAmount)) {
        val price = pasted.price?.let { PriceFields.of(it) }
        s = if (price != null) {
            s.copy(
                priceLabel = if (price.label.isNotEmpty()) {
                    filledNow += Filled.PRICE_LABEL
                    price.label
                } else {
                    clearStale(Filled.PRICE_LABEL, s.priceLabel)
                },
                priceAmount = if (price.amount.isNotEmpty()) {
                    filledNow += Filled.PRICE_AMOUNT
                    price.amount
                } else {
                    clearStale(Filled.PRICE_AMOUNT, s.priceAmount)
                },
                priceCurrency = price.currency,
            )
        } else {
            // This page has no price, so the last page's goes.
            s.copy(
                priceLabel = clearStale(Filled.PRICE_LABEL, s.priceLabel),
                priceAmount = clearStale(Filled.PRICE_AMOUNT, s.priceAmount),
                priceCurrency = if (Filled.PRICE_AMOUNT in filled) "GBP" else s.priceCurrency,
            )
        }
    }

    // ---- where it is ------------------------------------------------------
    // An edit whose event names a spot this phone's directory does not have
    // has no spot here, but it does have a place: the paste leaves it be.
    val placeIsOpen = !spotPreselected && s.spot == null && (editing?.spotId == null) &&
        (s.coarseGeohash == null || Filled.COARSE in filledNow)
    var suggestion: SpotSuggestion? = null
    if (placeIsOpen && (pasted.placeName != null || pasted.address != null || pasted.lat != null)) {
        suggestion = PlaceMatcher.match(spots, pasted.placeName, pasted.address, pasted.lat, pasted.lon)?.suggestion()
        val lat = pasted.lat
        val lon = pasted.lon
        if (lat != null && lon != null) {
            // The venue's own cell, as the fallback the "no spot" path takes today.
            s = s.copy(coarseGeohash = Geohash.encode(lat, lon, Geohash.SPOT_PRECISION), spotChanged = true)
            filledNow += Filled.COARSE
        } else if (Filled.COARSE in filledNow) {
            s = s.copy(coarseGeohash = null)
            filledNow -= Filled.COARSE
        }
        if (s.spotQuery.isBlank()) s = s.copy(spotQuery = pasted.placeName.orEmpty())
    }

    return s.copy(filled = filledNow, suggestedSpot = suggestion ?: suggestedSpot.takeIf { !placeIsOpen }, pasteResult = PasteResult.FILLED)
}

private fun Spot.suggestion() = SpotSuggestion(
    id = id,
    name = name,
    subtitle = SpotSearch.town(this),
    kind = SuggestionKind.MATCH,
)

private fun hhmm(time: LocalTime): String = "%02d:%02d".format(time.hour, time.minute)

/**
 * Whether one timed session can say it: the form has a start and an end clock,
 * and an end clock earlier than the start rolls to the next day. Anything
 * longer than that -- a two-day contest with times -- is shown as days instead.
 */
private fun sessionFits(start: LocalDate, clock: LocalTime, endDate: LocalDate, endTime: LocalTime?): Boolean = when {
    endDate == start -> true
    endDate == start.plusDays(1) && endTime != null -> endTime < clock
    endDate == start.plusDays(1) -> false
    else -> false
}

/** The end clock the form can hold: later than the start on the same day, earlier on the next. */
private fun sessionEnd(start: LocalDate, clock: LocalTime, endDate: LocalDate?, endTime: LocalTime?): LocalTime? = when {
    endTime == null -> null
    endDate == null || endDate == start -> endTime.takeIf { it > clock }
    endDate == start.plusDays(1) -> endTime.takeIf { it < clock }
    else -> null
}
