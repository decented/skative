package dev.forgesworn.skative.ui.events

import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.protocol.SkativeSpot
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * The date and times on the form as a schedule, the times read in [zone].
 *
 * A new event is in the rider's own zone. An event being edited is in the
 * zone it was announced in, so the times the form shows are the times on the
 * poster, wherever the host happens to be now.
 *
 * [endDayOffset] is the calendar day, counted from the start, that an event
 * being edited ends on, or 0 when the form's overnight rule below gives that
 * day back by itself. The form shows only the end's clock time, so an event
 * that ran past its first day would otherwise come back as a few hours. A
 * non-zero offset is the end's day outright: the overnight rule is not applied
 * on top of it, or moving the start clock past the end clock would add a day.
 */
internal fun AddEventUiState.schedule(zone: ZoneId, endDayOffset: Long = 0): EventWhen {
    val start = LocalDate.parse(date.trim())
    return if (timed) {
        val from = start.atTime(LocalTime.parse(startTime.trim())).atZone(zone).toInstant()
        val until = endTime.trim().takeIf { AddEventUiState.isTime(it) }?.let { text ->
            val time = LocalTime.parse(text)
            // An end before the start is a session that runs past midnight,
            // which is a real thing a park does -- so it rolls to the next
            // day rather than being refused or silently dropped.
            val day = when {
                endDayOffset > 0 -> start.plusDays(endDayOffset)
                time > LocalTime.parse(startTime.trim()) -> start
                else -> start.plusDays(1)
            }
            day.atTime(time).atZone(zone).toInstant()
        }
        EventWhen.AtTimes(start = from, end = until, startZone = zone.id, endZone = until?.let { zone.id })
    } else {
        // NIP-52's `end` is exclusive, so a weekend typed as 12th to 13th
        // goes out as 12th to 14th.
        val last = lastDate.trim().takeIf { AddEventUiState.isDate(it) }?.let { LocalDate.parse(it) }
        EventWhen.OnDates(start, last?.takeIf { it.isAfter(start) }?.plusDays(1))
    }
}

/** The zone an event's times were announced in, or the phone's when it names none we know. */
private fun zoneOf(whenIs: EventWhen): ZoneId =
    (whenIs as? EventWhen.AtTimes)?.startZone
        ?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        ?: ZoneId.systemDefault()

/**
 * Whole calendar days from an event's start to its end, in its own zone; 0 when
 * it has no end, and 0 for a plain overnight session (next day, end clock at or
 * before the start clock), which the form's overnight rule rebuilds by itself
 * and which stays a same-night session if the rider moves the end earlier.
 */
private fun endDayOffset(whenIs: EventWhen): Long {
    val times = whenIs as? EventWhen.AtTimes ?: return 0
    val zone = zoneOf(whenIs)
    val start = times.start.atZone(zone)
    val end = (times.end ?: return 0).atZone(zone)
    val days = java.time.temporal.ChronoUnit.DAYS.between(start.toLocalDate(), end.toLocalDate())
    return if (days == 1L && !end.toLocalTime().isAfter(start.toLocalTime())) 0 else days
}

/**
 * The form as it opens for [event]: every field the form has, filled from the
 * event. The spot itself is the view model's to look up and set.
 *
 * The stored exclusive end shows as the day before it, and only when the
 * event runs over more than the one day (an end of start + 1 is how a
 * one-day event is written, and is what a blank last day publishes).
 */
internal fun editFormOf(event: SpotEvent): AddEventUiState {
    val zone = zoneOf(event.whenIs)
    val first = event.prices.firstOrNull()
    val base = AddEventUiState(
        loading = false,
        title = event.title,
        type = event.type.orEmpty(),
        sports = event.sports.toSet(),
        audiences = event.audiences.toSet(),
        topic = event.topic,
        fundedBy = event.fundedBy.orEmpty(),
        weatherDependent = event.weatherDependent,
        // The switch shows what the event says, not what the form would guess.
        weatherTouched = true,
        priceLabel = first?.label.orEmpty(),
        priceAmount = first?.amount.orEmpty(),
        priceCurrency = first?.currency?.takeIf { it.isNotBlank() } ?: "GBP",
        url = event.urls.firstOrNull().orEmpty(),
        description = event.description,
        spotPreselected = false,
        coarseGeohash = event.geohash.takeIf { event.spotId == null },
        editing = event,
        existingImage = event.image?.takeIf { it.isNotBlank() },
    )
    return when (val schedule = event.whenIs) {
        is EventWhen.OnDates -> base.copy(
            date = schedule.start.toString(),
            lastDate = schedule.end?.takeIf { it.isAfter(schedule.start.plusDays(1)) }?.minusDays(1)?.toString().orEmpty(),
            timed = false,
        )

        is EventWhen.AtTimes -> base.copy(
            date = schedule.start.atZone(zone).toLocalDate().toString(),
            startTime = "%02d:%02d".format(schedule.start.atZone(zone).hour, schedule.start.atZone(zone).minute),
            endTime = schedule.end?.atZone(zone)?.let { "%02d:%02d".format(it.hour, it.minute) }.orEmpty(),
            timed = true,
        )
    }
}

/**
 * The event this form is editing, with the form's fields copied over it.
 *
 * **Not [toDraft].** That mints a new id and builds from nothing, which drops
 * `series`, `source`, further links, prices in another currency, audiences
 * and topics the chips do not know, the spot's `a` tag, a cancellation, the
 * picture and the time zones. This starts from [AddEventUiState.editing] and
 * changes only what the rider changed: a field left alone goes back out
 * exactly as it came in.
 */
internal fun AddEventUiState.toEdited(): SpotEvent {
    val base = checkNotNull(editing) { "not an edit" }
    val opened = editFormOf(base)

    val schedule = if (
        date == opened.date && lastDate == opened.lastDate &&
        startTime == opened.startTime && endTime == opened.endTime
    ) {
        base.whenIs
    } else {
        schedule(zoneOf(base.whenIs), endDayOffset(base.whenIs))
    }

    val urls = if (url == opened.url) {
        base.urls
    } else {
        listOfNotNull(url.trim().takeIf { it.isNotEmpty() }) + base.urls.drop(1)
    }

    val prices = if (priceLabel == opened.priceLabel && priceAmount == opened.priceAmount && priceCurrency == opened.priceCurrency) {
        base.prices
    } else {
        val first = base.prices.firstOrNull()
        listOfNotNull(
            priceAmount.takeIf { it.isNotBlank() }?.let {
                SpotPrice(priceLabel.trim().ifBlank { "Entry" }, it.trim(), priceCurrency, first?.note)
            },
        ) + base.prices.drop(1)
    }

    val place = if (!spotChanged) {
        Triple(base.spotId, base.spotAddress, base.geohash)
    } else {
        val picked = spot
        Triple(
            picked?.id,
            picked?.updatedBy?.let { author -> "${SkativeSpot.KIND}:$author:${picked.id}" },
            geohash,
        )
    }

    return base.copy(
        title = title.trim(),
        whenIs = schedule,
        type = type.ifBlank { null },
        // The chips' vocabulary in its own order, then whatever the event
        // carried that the chips cannot show.
        sports = SpotVocabulary.sports.filter { it in sports } + sports.filter { it !in SpotVocabulary.sports },
        audiences = EventVocabulary.audiences.filter { it in audiences } +
            audiences.filter { it !in EventVocabulary.audiences },
        topic = topic?.takeIf {
            (isWorkshop && it in EventVocabulary.topics) || (it == base.topic && type == opened.type)
        },
        fundedBy = fundedBy.trim().takeIf { it.isNotEmpty() },
        weatherDependent = weather,
        spotId = place.first,
        spotAddress = place.second,
        geohash = place.third,
        urls = urls,
        prices = prices,
        description = description.trim(),
        // A replacement picture goes up after this publishes and swaps the
        // url itself; until then the old one stands.
        image = if (imageRemoved && imagePath == null) null else base.image,
    )
}
