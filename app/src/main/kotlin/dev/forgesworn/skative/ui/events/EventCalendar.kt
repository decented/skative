package dev.forgesworn.skative.ui.events

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventMonth
import dev.forgesworn.skative.core.EventTimes
import dev.forgesworn.skative.core.MonthCell
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.ui.theme.sportColour
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/**
 * The Calendar view: a month above the same diary (decisions-v0.2 §18d).
 *
 * The grid sits above the diary and stays there, and tapping a day scrolls
 * the diary underneath to that day instead of replacing it. A calendar that
 * answered "what is on the 12th" by throwing away the rest of the month would
 * be a worse list, not a better one -- and one that scrolled the month away
 * to answer is the same mistake with extra steps.
 *
 * No library. A month is a handful of rows of seven days ([EventMonth] does
 * the arithmetic, and is tested), and the dots are the same events the list
 * below is already holding.
 */
@Composable
fun EventCalendarView(
    state: EventsUiState,
    onOpenEvent: (String) -> Unit,
    pastExpanded: Boolean,
    onTogglePast: () -> Unit,
) {
    val zone = ZoneId.systemDefault()
    // Recomputed every time the screen comes back, because a phone left open
    // on the calendar overnight would otherwise outline yesterday.
    var today by remember { mutableStateOf(LocalDate.now(zone)) }
    LifecycleResumeEffect(zone) {
        today = LocalDate.now(zone)
        onPauseOrDispose { }
    }
    var month by remember { mutableStateOf(YearMonth.from(today)) }
    var selected by remember { mutableStateOf<LocalDate?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    // A tap on a day before the diary's first upcoming day used to scroll to
    // the top and stop, because [EventListing.indexOfDay] only ever walked
    // `upcoming` -- the dots on a past day were real, and tapping one did
    // nothing useful (P3, review round 6). The past section has to expand
    // first, which is a recomposition away, so the target date is held here
    // until [pastExpanded] actually says it is open.
    var pendingPastScroll by remember { mutableStateOf<LocalDate?>(null) }
    LaunchedEffect(pendingPastScroll, pastExpanded, state.listing, state.loading) {
        val target = pendingPastScroll ?: return@LaunchedEffect
        if (!pastExpanded) return@LaunchedEffect
        val position = pastDayPosition(state.listing.past, target, zone) ?: return@LaunchedEffect
        listState.animateScrollToItem(state.listing.pastSectionStart(state.loading) + position)
        pendingPastScroll = null
    }

    // Everything the filters left, past included: a dot on a day gone by is a
    // fact about that day, and a month with holes in it reads as a bug.
    val events: List<SpotEvent> = remember(state.listing) {
        state.listing.upcoming.flatMap { it.events } + state.listing.elsewhere + state.listing.past
    }
    val weeks = remember(month, events, zone) { EventMonth.weeks(month, events, zone) }

    // The grid is pinned above the list rather than being its first item.
    // As a header it went off the top the moment a tap scrolled the diary to
    // a day -- `animateScrollToItem` puts the item it is given at the top,
    // and the calendar a rider had just tapped was the thing it pushed out of
    // the way. A month you cannot see while reading the days is not a month
    // view.
    Column(Modifier.fillMaxSize()) {
        MonthGrid(
            month = month,
            weeks = weeks,
            today = today,
            selected = selected,
            onMonth = { month = it; selected = null },
            onDay = { date ->
                selected = date
                val index = state.listing.indexOfDay(date)
                if (index != null) {
                    scope.launch { listState.animateScrollToItem(index) }
                } else if (state.listing.past.isNotEmpty()) {
                    // Before the diary starts: expand "Already happened" (if
                    // it is not already) and let the LaunchedEffect above
                    // finish the scroll once that section's rows exist.
                    if (!pastExpanded) onTogglePast()
                    pendingPastScroll = date
                }
            },
        )
        HorizontalDivider()
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            eventListing(
                state = state,
                onOpenEvent = onOpenEvent,
                pastExpanded = pastExpanded,
                onTogglePast = onTogglePast,
            )
        }
    }
}

/**
 * Where in the lazy list the header for [date] sits, or `null` when [date]
 * is not this list's to answer -- before the diary's first upcoming day
 * (P3, review round 6: that used to fall through to the `!isBefore` check on
 * the very first day and return item zero, scrolling to the top of the
 * diary for a tap on a day that already happened, with dots and nothing
 * else to show for it).
 *
 * Counted rather than looked up by key, because the item a rider tapped is
 * almost always off screen and `layoutInfo` only knows about the ones that are
 * not. A day with nothing on it scrolls to the next day that has something --
 * an empty tap that does nothing feels broken, and the honest answer to "what
 * is on the 14th" when nothing is is "here is the 15th". A day past the end of
 * the diary scrolls to the last day there is, for the same reason: the answer
 * to "what is on in December" is "nothing after this", and a rider has to be
 * able to see that it is the end rather than a tap that missed.
 *
 * The grid is not in this list, so the first day's header is item zero.
 */
internal fun EventListing.indexOfDay(date: LocalDate): Int? {
    if (upcoming.isEmpty() || upcoming.first().date.isAfter(date)) return null
    var index = 0
    var lastHeader = 0
    upcoming.forEach { day ->
        if (!day.date.isBefore(date)) return index
        lastHeader = index
        index += 1 + day.events.size
    }
    return lastHeader
}

/**
 * The position within [EventListing.past] (not the lazy list's own index --
 * see [pastSectionStart]) that a tap on a day before the diary should land
 * on, once "Already happened" is expanded (P3, review round 6).
 *
 * `past` carries no day grouping of its own and is most-recent-first
 * (`EventListing.of`), so a day with nothing on it lands on the nearest day
 * that has something, going further back in time -- the mirror of
 * [indexOfDay]'s "the next day that has something", the other direction
 * being unreachable since the past can never run later than today.
 */
internal fun pastDayPosition(past: List<SpotEvent>, date: LocalDate, zone: ZoneId): Int? {
    if (past.isEmpty()) return null
    val position = past.indexOfFirst { !EventTimes.listedOn(it.whenIs, zone).isAfter(date) }
    return if (position >= 0) position else past.lastIndex
}

/**
 * How many items `eventListing` (`EventsScreen.kt`) has already drawn by the
 * time it reaches the first past event -- every upcoming day's header and
 * events, the "Elsewhere" section if there is one, the empty-diary message if
 * that is what is showing instead, and the "Already happened" header itself.
 *
 * This has to describe `eventListing`'s shape precisely, the same
 * responsibility [indexOfDay] already carries for the diary above it: a tap
 * that lands on the wrong row is worse than one that does not move at all.
 */
internal fun EventListing.pastSectionStart(loading: Boolean): Int {
    var index = upcoming.sumOf { 1 + it.events.size }
    if (elsewhere.isNotEmpty()) index += 1 + elsewhere.size
    if (upcoming.isEmpty() && elsewhere.isEmpty() && !loading) index += 1
    return index + 1
}

@Composable
private fun MonthGrid(
    month: YearMonth,
    weeks: List<List<MonthCell>>,
    today: LocalDate,
    selected: LocalDate?,
    onMonth: (YearMonth) -> Unit,
    onDay: (LocalDate) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            // Swipe as well as the arrows: a month grid that can only be
            // changed by hitting a 24dp chevron is a month grid nobody moves.
            .pointerInput(month) {
                var travelled = 0f
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (travelled <= -SWIPE_THRESHOLD) onMonth(month.plusMonths(1))
                        if (travelled >= SWIPE_THRESHOLD) onMonth(month.minusMonths(1))
                        travelled = 0f
                    },
                ) { _, amount -> travelled += amount }
            },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = { onMonth(month.minusMonths(1)) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Previous month")
            }
            Text(
                EventMonth.title(month),
                style = MaterialTheme.typography.titleMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { onMonth(month.plusMonths(1)) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Next month")
            }
        }

        Row(Modifier.fillMaxWidth()) {
            EventMonth.WEEKDAY_INITIALS.forEach { initial ->
                Text(
                    initial,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        weeks.forEach { week ->
            Row(Modifier.fillMaxWidth()) {
                week.forEach { cell ->
                    DayCell(
                        cell = cell,
                        isToday = cell.date == today,
                        isSelected = cell.date != null && cell.date == selected,
                        onClick = { cell.date?.let(onDay) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * One square: the date, and up to three dots with a count for the rest.
 *
 * Today is outlined rather than filled, so that "today" and "the day you
 * tapped" are two different marks and a rider can see both at once.
 */
@Composable
private fun DayCell(
    cell: MonthCell,
    isToday: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .aspectRatio(1f)
            .padding(2.dp)
            .clip(RoundedCornerShape(8.dp))
            // A wash rather than a solid fill: the brand accent is also the
            // colour of a skate dot, and a solid selection swallowed the very
            // dot the rider had just tapped the day for.
            .then(
                if (isSelected) {
                    Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = SELECTED_WASH))
                } else {
                    Modifier
                },
            )
            .then(
                if (isToday) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                } else {
                    Modifier
                },
            )
            .then(if (cell.blank) Modifier else Modifier.clickable(onClick = onClick)),
        contentAlignment = Alignment.Center,
    ) {
        val date = cell.date ?: return@Box
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                date.dayOfMonth.toString(),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 2.dp),
            ) {
                cell.dots.forEach { sport ->
                    Box(
                        Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(sportColour(sport)),
                    )
                }
                if (cell.more > 0) {
                    Text(
                        "+${cell.more}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** How far a drag has to travel before it counts as a month rather than a wobble. */
private const val SWIPE_THRESHOLD = 80f

/** Enough tint to read as chosen, not enough to hide what is on that day. */
private const val SELECTED_WASH = 0.28f
