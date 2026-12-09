@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
)

package dev.forgesworn.skative.ui.events

import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.EventTimes
import dev.forgesworn.skative.core.EventFunding
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventWeather
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.EventAttendance
import dev.forgesworn.skative.protocol.SkativeCalendar
import dev.forgesworn.skative.ui.spots.CoarseLocation
import dev.forgesworn.skative.ui.spots.sportIcon
import java.time.LocalDate
import java.time.ZoneId

/**
 * What is on: the Events half of the Spots tab (decisions-v0.2 §13).
 *
 * A diary rather than a feed. Upcoming events are grouped by the day they are
 * on, because "what is on this weekend" is the question a rider is actually
 * asking; what has already happened is kept, collapsed, because a park's past
 * jams are the evidence that it runs jams.
 *
 * Rendered inside the Spots tab's own Scaffold, so this is a column rather
 * than a screen -- the segmented control above it belongs to both halves.
 */
@Composable
fun EventsList(onOpenEvent: (String) -> Unit, onAddEvent: () -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: EventsViewModel = viewModel(factory = EventsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val view by viewModel.view.collectAsStateWithLifecycle()
    var pastExpanded by remember { mutableStateOf(false) }

    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.onLocationPermission(granted) }

    // The tab's own first-open nudge (bug sweep 2026-09-15, "the Events tab
    // is empty"): the view model decides, once, whether this is a fresh
    // phone with nothing to subscribe to, and this effect is only how it
    // reaches the system dialog -- the same one the "near me" chip launches.
    LaunchedEffect(state.autoRequestLocation) {
        if (!state.autoRequestLocation) return@LaunchedEffect
        permission.launch(CoarseLocation.PERMISSION)
        viewModel.autoLocationRequestHandled()
    }

    Column(Modifier.fillMaxSize()) {
        // §18d: the chips narrow all three views, but only the list has room
        // to wear four rows of them. On the calendar and the map they fold
        // down to whatever is actually ticked plus one "Filters" chip -- three
        // rows of unticked chips at the top of a map is three rows of map a
        // rider cannot see.
        val compact = view != EventsView.LIST && !state.filtersExpanded
        if (compact) {
            CompactFilters(state, viewModel)
        } else {
            FullFilters(
                state = state,
                viewModel = viewModel,
                context = context,
                onAskLocation = { permission.launch(CoarseLocation.PERMISSION) },
                collapsible = view != EventsView.LIST,
            )
        }
        // §2 of the fix (bug sweep 2026-09-15, review round 1): gated on
        // `subscribesToNothing` first, not on `locationRefused` -- a refusal
        // is only remembered as a `LaunchedEffect` side effect of *this*
        // process's permission callback firing, but the auto-ask only ever
        // fires once, ever. Every cold launch after that has
        // `locationRefused = false` again with nothing granted and nothing
        // saved, and gating on it left the honest line showing only in the
        // one process where the dialog happened to appear -- the exact
        // silent-empty-tab bug this was meant to fix. `subscribesToNothing`
        // is recomputed from durable state (the DB, `syncRegion`) on every
        // launch, so it stays true for as long as the tab really is empty.
        if (state.subscribesToNothing) {
            Text(
                "No location and no spot saved — there is nowhere to look yet. " +
                    "Allow location, or save a spot, to see what's on.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        } else if (state.locationRefused) {
            // A region already exists (a saved spot, most likely) -- this
            // session's refusal really did leave the list as it was.
            Text(
                "No location, no problem — the list is unchanged.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        // §18d: one set of filters, three ways of reading what is left.
        SingleChoiceSegmentedButtonRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            EventsView.entries.forEachIndexed { index, choice ->
                SegmentedButton(
                    selected = view == choice,
                    onClick = { viewModel.setView(choice) },
                    shape = SegmentedButtonDefaults.itemShape(index, EventsView.entries.size),
                    icon = { Icon(choice.icon, contentDescription = null, Modifier.size(16.dp)) },
                    label = { Text(choice.label) },
                )
            }
        }

        when (view) {
            EventsView.LIST -> LazyColumn(Modifier.fillMaxSize()) {
                eventListing(
                    state = state,
                    onOpenEvent = onOpenEvent,
                    pastExpanded = pastExpanded,
                    onTogglePast = { pastExpanded = !pastExpanded },
                )
            }

            EventsView.CALENDAR -> EventCalendarView(
                state = state,
                onOpenEvent = onOpenEvent,
                pastExpanded = pastExpanded,
                onTogglePast = { pastExpanded = !pastExpanded },
            )

            EventsView.MAP -> EventMapView(
                state = state,
                onOpenEvent = onOpenEvent,
                onAddEvent = onAddEvent,
            )
        }
    }
}

/**
 * The diary itself: the days ahead, "Elsewhere", and what has passed.
 *
 * A [LazyListScope] extension rather than a composable, because the Calendar
 * view (§18d) shows exactly this content under its month grid and has to be
 * able to scroll it to a day -- one list either way, so the two views cannot
 * drift into disagreeing about what is on.
 */
fun LazyListScope.eventListing(
    state: EventsUiState,
    onOpenEvent: (String) -> Unit,
    pastExpanded: Boolean,
    onTogglePast: () -> Unit,
) {
    state.listing.upcoming.forEach { day ->
        item(key = dayKey(day.date)) { DayHeader(day.date) }
        items(day.events, key = { it.address }) { event ->
            EventRow(event, state.attendance[event.address], onClick = { onOpenEvent(event.address) }, contactAllowed = state.contactAllowed)
        }
    }

    // §18c: a venue the aggregator could not geocode is published with a
    // location and no cell, and "near me" is a geohash prefix -- so is an
    // event another client tagged with a spot and nothing else. Rather than
    // let either vanish the moment a rider turns the toggle on, they get the
    // last header in the list, honest about not knowing where.
    if (state.listing.elsewhere.isNotEmpty()) {
        item(key = "elsewhere-header") {
            Text(
                "Elsewhere",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
            )
            Text(
                "Nothing on these says where they are precisely enough for \"near me\".",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }
        items(state.listing.elsewhere, key = { "elsewhere-${it.address}" }) { event ->
            EventRow(event, state.attendance[event.address], onClick = { onOpenEvent(event.address) }, contactAllowed = state.contactAllowed)
        }
    }

    if (state.listing.upcoming.isEmpty() && state.listing.elsewhere.isEmpty() && !state.loading) {
        item {
            Text(
                when {
                    state.total == 0 ->
                        "Nothing is on yet. Events fill in from parks and riders — " +
                            "add one from a spot, and it shows up here."

                    state.isFiltered ->
                        "Nothing upcoming matches those chips. Untick one, or look further out."

                    else -> "Nothing upcoming. What has already happened is below."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(24.dp),
            )
        }
    }

    if (state.listing.past.isNotEmpty()) {
        item(key = "past-header") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onTogglePast)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Already happened (${state.listing.past.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    if (pastExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (pastExpanded) "Collapse" else "Expand",
                )
            }
            HorizontalDivider()
        }
        if (pastExpanded) {
            items(state.listing.past, key = { "past-${it.address}" }) { event ->
                EventRow(event, state.attendance[event.address], onClick = { onOpenEvent(event.address) }, contactAllowed = state.contactAllowed)
            }
        }
    }
}

/** One key per day header, shared by the list and whatever wants to scroll to it. */
fun dayKey(date: LocalDate): String = "day-$date"

/**
 * Every chip, in three rows: the sports, the kinds, and who it is for.
 *
 * One row deep per question, because a filter panel that has to be opened is a
 * filter panel nobody uses -- which is exactly why the map's version is
 * collapsed rather than hidden behind a sheet.
 */
@Composable
private fun FullFilters(
    state: EventsUiState,
    viewModel: EventsViewModel,
    context: android.content.Context,
    onAskLocation: () -> Unit,
    collapsible: Boolean,
) {
    Column(Modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) {
            SpotVocabulary.sports.forEach { sport ->
                FilterChip(
                    selected = sport in state.sports,
                    onClick = { viewModel.toggleSport(sport) },
                    label = { Text("${sportIcon(sport)} ${SpotVocabulary.label(sport)}") },
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) {
            EventVocabulary.types.forEach { type ->
                FilterChip(
                    selected = type in state.types,
                    onClick = { viewModel.toggleType(type) },
                    label = { Text(EventVocabulary.label(type)) },
                )
            }
            // The same coarse-location affordance the Places half uses: the
            // permission is asked for on a tap, never on the way in, and a
            // refusal leaves the list exactly as it was.
            FilterChip(
                selected = state.nearMe,
                onClick = {
                    if (state.hasLocation || CoarseLocation.granted(context)) {
                        if (state.hasLocation) viewModel.toggleNearMe() else viewModel.onLocationPermission(true)
                    } else {
                        onAskLocation()
                    }
                },
                leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null, Modifier.size(16.dp)) },
                label = { Text("Near me") },
            )
            if (state.locating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            // §35 session 3 (review): only what the rider has already answered "going" to.
            FilterChip(
                selected = state.going,
                onClick = viewModel::toggleGoing,
                label = { Text(stringResource(R.string.events_going_filter)) },
            )
        }
        // Who it is for (§18a). Its own row rather than crowded in with the
        // types, because "beginners" and "jam" answer different questions and
        // a rider ticking one is not narrowing the other.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) {
            EventVocabulary.audiences.forEach { audience ->
                FilterChip(
                    selected = audience in state.audiences,
                    onClick = { viewModel.toggleAudience(audience) },
                    label = { Text(EventVocabulary.audienceLabel(audience)) },
                )
            }
        }
        // §22's topics, and only while Workshop is ticked: a topic is a
        // property of a workshop, and a row of them over a list of jams would
        // be chips that select nothing.
        if (state.showTopics) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            ) {
                EventVocabulary.topics.forEach { topic ->
                    FilterChip(
                        selected = topic in state.topics,
                        onClick = { viewModel.toggleTopic(topic) },
                        label = { Text(EventVocabulary.topicLabel(topic)) },
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        ) {
            // Not `isFiltered`: that counts "near me", and Clear deliberately
            // leaves the toggle alone -- a button that looks like it does
            // something and does not is worse than no button.
            if (state.sports.isNotEmpty() || state.types.isNotEmpty() ||
                state.audiences.isNotEmpty() || state.topics.isNotEmpty()
            ) {
                AssistChip(onClick = viewModel::clearChips, label = { Text("Clear") })
            }
            if (collapsible) {
                AssistChip(
                    onClick = viewModel::toggleFilters,
                    leadingIcon = { Icon(Icons.Filled.ExpandLess, contentDescription = null, Modifier.size(16.dp)) },
                    label = { Text("Done") },
                )
            }
        }
    }
}

/**
 * One row: what is ticked, and a way back to the rest.
 *
 * The ticked chips stay tappable, so the commonest thing a rider wants on a
 * map -- to take a filter off again -- costs one tap and does not move the
 * map. "Near me" appears only when it is already on, which is also why
 * nothing here can ask for a permission.
 */
@Composable
private fun CompactFilters(state: EventsUiState, viewModel: EventsViewModel) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    ) {
        state.sports.forEach { sport ->
            FilterChip(
                selected = true,
                onClick = { viewModel.toggleSport(sport) },
                label = { Text("${sportIcon(sport)} ${SpotVocabulary.label(sport)}") },
            )
        }
        state.types.forEach { type ->
            FilterChip(
                selected = true,
                onClick = { viewModel.toggleType(type) },
                label = { Text(EventVocabulary.label(type)) },
            )
        }
        if (state.showTopics) {
            state.topics.forEach { topic ->
                FilterChip(
                    selected = true,
                    onClick = { viewModel.toggleTopic(topic) },
                    label = { Text(EventVocabulary.topicLabel(topic)) },
                )
            }
        }
        state.audiences.forEach { audience ->
            FilterChip(
                selected = true,
                onClick = { viewModel.toggleAudience(audience) },
                label = { Text(EventVocabulary.audienceLabel(audience)) },
            )
        }
        if (state.nearMe) {
            FilterChip(
                selected = true,
                onClick = viewModel::toggleNearMe,
                leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null, Modifier.size(16.dp)) },
                label = { Text("Near me") },
            )
        }
        AssistChip(
            onClick = viewModel::toggleFilters,
            leadingIcon = { Icon(Icons.Filled.Tune, contentDescription = null, Modifier.size(16.dp)) },
            label = { Text("Filters") },
        )
    }
}

/**
 * Every event at one spot, for the spot's own detail screen (§13).
 *
 * [keyPrefix] distinguishes one call site's rows from another's in the same
 * `LazyColumn`: the same event can legitimately appear in two different
 * sections (a lesson is both "coming up" and, elsewhere, credited to its
 * coach), and Compose requires every key in one `LazyColumn` to be unique.
 * Two calls over lists that are meant to share no event can still use the
 * same prefix; a duplicate key there is a bug in the caller's filtering,
 * which is the point of leaving the default as it was.
 */
fun LazyListScope.spotEventRows(
    events: List<SpotEvent>,
    attendance: Map<String, EventAttendance>,
    onOpenEvent: (String) -> Unit,
    keyPrefix: String = "spot-event-",
    contactAllowed: Boolean = true,
) {
    items(events, key = { "$keyPrefix${it.address}" }) { event ->
        EventRow(event, attendance[event.address], onClick = { onOpenEvent(event.address) }, contactAllowed = contactAllowed)
    }
}

@Composable
private fun DayHeader(date: LocalDate) {
    Text(
        text = EventTimes.render(dev.forgesworn.skative.core.EventWhen.OnDates(date), ZoneId.systemDefault()),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/**
 * One event in a list.
 *
 * The second line answers the three things a rider decides on: what kind of
 * thing it is, what it is for, and when -- with the time spelled out for a
 * time-based event, because the day is already the header above it.
 */
@Composable
fun EventRow(event: SpotEvent, attendance: EventAttendance?, onClick: () -> Unit, contactAllowed: Boolean = true) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        // §18i: above everything else, because a rider scanning a list of
        // Saturdays reads the first line of each and stops. The row stays
        // tappable and the rest of it stays legible: somebody who saw this
        // jam yesterday needs to find it again to see that it is off.
        CancelledNotice(event)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                event.title,
                style = MaterialTheme.typography.titleSmall,
                textDecoration = if (event.cancelled) TextDecoration.LineThrough else null,
                color = if (event.cancelled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    Color.Unspecified
                },
                modifier = Modifier.weight(1f),
            )
            if (event.official) OfficialMark()
        }
        Text(
            listOfNotNull(
                event.type?.let { EventVocabulary.label(it) },
                event.sports.takeIf { it.isNotEmpty() }?.joinToString(" ") { sportIcon(it) },
                EventTimes.render(event.whenIs, ZoneId.systemDefault()),
                // Who says so, when it is not a rider or the park: §18b names
                // the aggregator on its own listings rather than leaving a
                // stranger's key to be taken for the venue's own word.
                SkativeCalendar.DISPLAY_NAME.takeIf { event.fromCalendar },
                attendance?.going?.takeIf { it > 0 }?.let { "$it going" },
                "not sent yet".takeIf { event.pending },
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (event.audiences.isNotEmpty() || event.topic != null || event.source != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // §22: what a workshop is about, beside who it is for. A
                // topic on anything else is shown too -- another client may
                // put one on a session, and dropping it would lose a word the
                // publisher meant.
                event.topic?.let { topic ->
                    SuggestionChip(onClick = {}, label = { Text(EventVocabulary.topicLabel(topic)) })
                }
                AudienceChips(event)
                SourceChip(event, contactAllowed = contactAllowed)
            }
        }
        // §22: "Free · funded by Hertfordshire County Council" is the line a
        // parent acts on, and it names who to thank. On the card as well as
        // the detail, because what it costs is half of why somebody taps.
        EventFunding.priceLine(event)?.let { price ->
            Text(price, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // §21b: outdoors, so it may be off at short notice. Below the chips
        // and above the "double-check" line, because it is the venue's own
        // standing warning rather than something read off a page -- and a
        // series says its shape ("Every Tuesday, weather dependent"), because
        // a rider deciding whether to build a week around a session is asking
        // a different question from one deciding whether to get on a bus.
        EventWeather.line(event, ZoneId.systemDefault())?.let { weather ->
            Text(
                weather,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // §18a: an aggregated listing is a fact read off someone else's
        // page, not the app's own word, so the card that names the source
        // also says to go check it -- one line, so a list of these still
        // reads as a list rather than a wall of disclaimers.
        if (event.source != null) {
            Text(
                stringResource(R.string.event_double_check_caption),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider()
}

/**
 * "Cancelled by the venue" (decisions-v0.2 §18i.2).
 *
 * Shown for both of §18i's paths, because to a rider standing in a car park
 * they mean the same thing: a verified owner of the spot has published a kind
 * 31000 about somebody else's listing, or the host has republished their own
 * event with `status` = `cancelled`.
 *
 * The wording is §18i's own and names **the venue**, not the key. That is
 * exactly what the derive-at-read rule earns the right to say: the app has
 * checked that the attester is a verified owner of the spot this is at, and
 * "cancelled by npub1..." would be true and useless.
 *
 * Nothing here hides the event. §18i chose `status` over a deletion so the
 * listing "keeps the event visible rather than gone" -- a rider who has
 * already made plans has to be able to find it and see the line through it.
 */
@Composable
fun CancelledNotice(event: SpotEvent) {
    if (!event.cancelled) return
    val reason = event.cancelReason
    Text(
        if (reason.isNullOrBlank()) "Cancelled by the venue" else "Cancelled by the venue — $reason",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.error,
    )
}

/**
 * Who a session is for (§18a).
 *
 * Shown on the card as well as the detail, because it is the half of the line
 * a rider is scanning for: "beginners" is the difference between a session
 * they will turn up to and one they will not.
 */
@Composable
fun AudienceChips(event: SpotEvent) {
    event.audiences.forEach { audience ->
        SuggestionChip(
            onClick = {},
            label = { Text(EventVocabulary.audienceLabel(audience)) },
        )
    }
}

/**
 * "Listed from rollersnakes.co.uk" (§18a).
 *
 * The **host**, not the URL: a whole link on a card is unreadable, and the
 * host is the part that answers the question the chip exists for -- whose
 * word is this? Tapping opens the page itself, through the same intent every
 * other link in the app goes out by, so a rider can check the listing against
 * the venue rather than taking ours for it.
 *
 * [contactAllowed] is §21c's gate (review round 6, P2): a lesson or a
 * coach-education workshop's `source` is the coach's own booking page, and a
 * dependant whose guardian's stage does not allow contact must not reach it
 * from this chip either. `true` by default for every caller that is not an
 * events list, none of which needs to know about the gate.
 */
@Composable
fun SourceChip(event: SpotEvent, contactAllowed: Boolean = true) {
    val context = LocalContext.current
    val source = event.source ?: return
    if (event.isCoachContact && !contactAllowed) return
    AssistChip(
        onClick = { openLink(context, source) },
        leadingIcon = { Icon(Icons.Filled.Link, contentDescription = null, Modifier.size(16.dp)) },
        label = { Text("Listed from ${sourceHost(source)}") },
    )
}

/**
 * The bit of a URL a rider recognises: the host, without `www.`.
 *
 * Deliberately string work rather than `Uri.parse`, so it is the same on a
 * phone and in a unit test, and so a URL that will not parse falls back to
 * itself rather than to nothing.
 */
fun sourceHost(url: String): String = url
    .substringAfter("://")
    .substringBefore('/')
    .substringBefore('?')
    .removePrefix("www.")
    .ifEmpty { url }

private val HAS_SCHEME = Regex(
    // "scheme://", the few schemes whose body may be digits, or any "scheme:" that is not "host:port".
    "^(?:[a-z][a-z0-9+.-]*://|(?:mailto|tel|geo|sms):|[a-z][a-z0-9+.-]*:(?!\\d))",
    RegexOption.IGNORE_CASE,
)

/**
 * A typed web address with the scheme it needs: "example.com" becomes
 * "https://example.com", while anything that already has one ("https://",
 * "http://", "mailto:", "tel:", "geo:") is left alone.
 */
fun withScheme(url: String): String {
    val trimmed = url.trim()
    return if (HAS_SCHEME.containsMatchIn(trimmed)) trimmed else "https://$trimmed"
}

/**
 * Every link in the app goes out the same way: an ACTION_VIEW that cannot
 * throw. Returns whether an app took it, so a caller can say so when none did.
 */
fun openLink(context: android.content.Context, url: String): Boolean =
    runCatching {
        context.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(withScheme(url))),
        )
    }.isSuccess

/**
 * "Official": published by a verified owner of the spot (§13).
 *
 * Never something a host asserts about themselves -- it is computed from the
 * spot's ownership claims at read time, so the mark means the same thing on
 * every device that checks.
 */
@Composable
fun OfficialMark() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Filled.Verified,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            " Official",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/** The three RSVP buttons, shared by the detail screen and anything else that answers. */
@Composable
fun RsvpButtons(
    chosen: dev.forgesworn.skative.core.RsvpAnswer?,
    onAnswer: (dev.forgesworn.skative.core.RsvpAnswer) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        dev.forgesworn.skative.core.RsvpAnswer.entries.forEach { answer ->
            FilterChip(
                selected = chosen == answer,
                onClick = { onAnswer(answer) },
                leadingIcon = if (chosen == answer) {
                    { Icon(Icons.Filled.CheckCircle, contentDescription = null, Modifier.size(16.dp)) }
                } else {
                    null
                },
                label = { Text(answer.label) },
            )
        }
    }
}

/**
 * "Free" reads better than "£0.00", and a blank price reads as nothing at all.
 *
 * The rule itself is [EventFunding], in `core`, because §22 folded the funder
 * into it -- "Free · funded by <name>" is one sentence about money and it
 * should be built in one place and tested without a phone.
 */
@Composable
fun eventPriceLine(event: SpotEvent): String? = EventFunding.priceLine(event)

/** Both halves of the Spots tab, so the segmented control can name them. */
enum class SpotsSegment(val label: String) {
    PLACES("Places"),
    EVENTS("Events"),
}

/**
 * The three ways §18d reads the same events.
 *
 * The list is the diary, the calendar is the month a rider plans around, and
 * the map is where they are. One filter set feeds all three -- ticking
 * "Beginners" on the list and finding the map still showing everything would
 * make the chips a lie.
 */
enum class EventsView(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    LIST("List", Icons.AutoMirrored.Filled.List),
    CALENDAR("Calendar", Icons.Filled.CalendarMonth),
    MAP("Map", Icons.Filled.Map),
}
