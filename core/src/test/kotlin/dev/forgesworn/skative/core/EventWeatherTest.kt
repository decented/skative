package dev.forgesworn.skative.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What an outdoor session says on a card (decisions-v0.2 §21b).
 *
 * Two sentences and one rule for choosing between them, and the rule is
 * whether it happens again: a one-off gets the warning, a series gets its
 * shape. Both are pinned here because both are quoted in §21b, and because a
 * rider reading "Every Tuesday, weather dependent" is answering a different
 * question from one reading "may be cancelled at short notice".
 */
class EventWeatherTest {

    private val london = ZoneId.of("Europe/London")

    private fun event(
        weather: Boolean = true,
        series: String? = null,
        whenIs: EventWhen = EventWhen.OnDates(LocalDate.of(2026, 9, 15)),
    ) = SpotEvent(
        address = "31922:a:e1",
        id = "e1",
        authorPubkey = "a".repeat(64),
        title = "Beginners group",
        whenIs = whenIs,
        type = EventVocabulary.TYPE_LESSON,
        series = series,
        weatherDependent = weather,
    )

    @Test
    fun `an event that is not weather dependent says nothing`() {
        assertNull(EventWeather.line(event(weather = false), london))
    }

    @Test
    fun `a one-off gets the warning §21b words`() {
        assertEquals(
            "Weather dependent: may be cancelled at short notice",
            EventWeather.line(event(), london),
        )
        assertEquals(EventWeather.WARNING, EventWeather.line(event(), london))
    }

    @Test
    fun `a series says its shape`() {
        // The 15th of September 2026 is a Tuesday.
        assertEquals(
            "Every Tuesday, weather dependent",
            EventWeather.line(event(series = "rollersnakes:oxhey:beginners"), london),
        )
    }

    @Test
    fun `the series id is never shown to anybody`() {
        val line = EventWeather.line(event(series = "rollersnakes:oxhey:beginners"), london)
        assertEquals(false, line?.contains("rollersnakes"), "the series id means nothing to a rider")
    }

    @Test
    fun `a timed occurrence takes its day from the reader's own zone`() {
        // 15:30 UTC on a Tuesday is half past four in Watford and half past
        // one the next morning in Sydney, and a rider in either place should
        // be told the day they would have to turn up on.
        val late = EventWhen.AtTimes(start = Instant.parse("2026-09-15T15:30:00Z"))
        assertEquals(
            "Every Tuesday, weather dependent",
            EventWeather.line(event(series = "s", whenIs = late), london),
        )
        assertEquals(
            "Every Wednesday, weather dependent",
            EventWeather.line(event(series = "s", whenIs = late), ZoneId.of("Australia/Sydney")),
        )
    }
}
