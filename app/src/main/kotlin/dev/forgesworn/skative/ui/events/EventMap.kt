@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.events

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventTimes
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.ui.common.MapFrame
import dev.forgesworn.skative.ui.common.MapPin
import dev.forgesworn.skative.ui.common.MapPinStyle
import dev.forgesworn.skative.ui.common.MapTilesFailedRow
import dev.forgesworn.skative.ui.common.SkativeMap
import dev.forgesworn.skative.ui.theme.sportColour
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * The Map view and its timeline (decisions-v0.2 §18d).
 *
 * The map itself is [dev.forgesworn.skative.ui.common.SkativeMap], shared with
 * §20c's map of the rider's own tricks: the renderer, the clustering and --
 * the part that matters -- the third-party tile server whose Settings row and
 * warning have to cover every map in the app. What is left here is what is
 * particular to *events*: which of them are on the day the timeline is
 * showing, the card a tapped pin opens, and the slider that walks the weeks.
 */
/**
 * Where Play starts from (P3, review round 6).
 *
 * Play stops at [TimelinePlayback.restartOffset]'s `lastOffset` -- the last
 * day anything is on, not the end of the slider -- so after one play-through
 * `dayOffset == lastOffset` and the play `LaunchedEffect`'s `while (playing &&
 * dayOffset < lastOffset)` is false the instant it re-enters: `playing` flips
 * back to `false` within a frame and the button looks dead on the second tap.
 * The same happens after dragging the slider past the last event day. Pure
 * and tested, the same way [TimelineCamera] is: restarting from the top is a
 * decision about two numbers, not about the map.
 */
object TimelinePlayback {
    /** The offset Play should start from, given where the slider already is. */
    fun restartOffset(dayOffset: Float, lastOffset: Float): Float =
        if (dayOffset >= lastOffset) 0f else dayOffset
}

@Composable
fun EventMapView(state: EventsUiState, onOpenEvent: (String) -> Unit, onAddEvent: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val zone = ZoneId.systemDefault()
    // Recomputed on resume: a phone left open on the map overnight would
    // otherwise have a timeline that starts yesterday.
    var today by remember { mutableStateOf(LocalDate.now(zone)) }
    LifecycleResumeEffect(zone) {
        today = LocalDate.now(zone)
        onPauseOrDispose { }
    }
    val container = remember { SkativeContainer.get(context) }
    // Null until the store answers, and the map is not built until it does.
    // Starting on the default and then learning the rider set their own would
    // mean building a renderer to throw it away, which on a slow first read is
    // exactly the flicker a rider would report as "the map is blank".
    val styleUrl by container.networkSettings.mapStyleUrl.collectAsState(initial = null)
    var styleFailed by remember { mutableStateOf(false) }

    // The timeline, weather-app style: a day picked out of the next couple of
    // months, a window of one day or seven, and a play button that walks it.
    var dayOffset by remember { mutableStateOf(0f) }
    var week by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<String?>(null) }

    val selectedDay = today.plusDays(dayOffset.toLong())
    val placed = remember(state.listing) {
        (state.listing.upcoming.flatMap { it.events } + state.listing.past)
            .filter { !it.geohash.isNullOrBlank() }
    }
    val visible = remember(placed, selectedDay, week, zone) {
        EventListing.window(placed, selectedDay, if (week) DAYS_IN_WEEK else 1, zone)
    }

    // §18d's gap: the camera fitted once, on style load, so a rider watching
    // play run could sit over an empty county while three jams happened in
    // the next town. It follows now -- but only when there is nothing to see,
    // so it never takes the map away from a rider who has just panned. The
    // decision itself is [TimelineCamera], pure and tested.
    var viewport by remember { mutableStateOf<MapViewport?>(null) }
    var follow by remember { mutableStateOf<MapFrame?>(null) }
    var followKey by remember { mutableStateOf(0) }
    // Keyed on the window and not on the camera: this is what the timeline
    // moving does, and asking it again every time the rider drags the map
    // would be the fight the "leave it alone" default exists to avoid.
    LaunchedEffect(selectedDay, week) {
        val move = TimelineCamera.decide(viewport, visible.mapNotNull { event ->
            event.geohash?.let { Geohash.decode(it) }?.let { MapPoint(it.latitude, it.longitude) }
        })
        val frame = when (move) {
            is CameraMove.Stay -> null
            is CameraMove.Fit -> MapFrame.Bounds(move.south, move.west, move.north, move.east)
            is CameraMove.Centre -> MapFrame.Centre(move.latitude, move.longitude, TOWN_ZOOM)
        }
        if (frame != null) {
            follow = frame
            followKey++
        }
    }

    // Where play stops: the last day anything is on, not the end of the
    // slider. Walking an empty county from the last jam to day sixty is a
    // rider watching nothing happen and wondering whether it has frozen.
    val lastOffset = remember(placed, today, zone) {
        placed
            .maxOfOrNull { ChronoUnit.DAYS.between(today, EventTimes.lastDay(it.whenIs, zone)) }
            ?.coerceIn(0L, TIMELINE_DAYS.toLong())
            ?.toFloat()
            ?: 0f
    }

    // It stops rather than looping: a timeline that wrapped round to today
    // would leave a rider unsure which pass they were watching.
    LaunchedEffect(playing, lastOffset) {
        while (playing && dayOffset < lastOffset) {
            delay(STEP_MILLIS)
            dayOffset = (dayOffset + 1f).coerceAtMost(lastOffset)
        }
        playing = false
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f)) {
            // The button lives over the *map* rather than in the Scaffold,
            // because the Scaffold anchors to the bottom of the screen and
            // the bottom of this screen is the timeline. A small one, and
            // only here: everywhere else the extended button says what it
            // does in words.
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val url = styleUrl
                if (url == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                } else {
                    SkativeMap(
                        styleUrl = url,
                        pins = pinsOf(visible),
                        frame = follow ?: openingFrame(state.region),
                        reframeKey = followKey,
                        // The opening frame jumps; a camera catching up with
                        // the timeline glides, so the rider can see it move.
                        ease = follow != null,
                        onViewport = { viewport = it },
                        onPick = { address -> chosen = address },
                        onStyleLoaded = { styleFailed = false },
                        onStyleFailed = { styleFailed = true },
                        modifier = Modifier.fillMaxSize(),
                        // A pin wears its sport's own colour, so the map and
                        // the calendar's dots cannot say two different things.
                        pinStyle = MapPinStyle(colourProperty = PROPERTY_COLOUR),
                        // The same crosshair the tricks map has (bug sweep
                        // 2026-09-15, "cannot find you") -- bottom-start, so it
                        // never sits under the Add button below.
                        locateMe = true,
                    )
                }
                FloatingActionButton(
                    onClick = onAddEvent,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Add an event")
                }
            }

            if (styleFailed) MapTilesFailedRow()

            // The card for whatever pin was tapped: the same row the list
            // draws, so what a rider taps on the map and what they read in the
            // diary cannot say two different things.
            val picked = chosen?.let { address -> visible.firstOrNull { it.address == address } }
            if (picked != null) {
                Surface(tonalElevation = 3.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            EventRow(
                                picked,
                                null,
                                onClick = { onOpenEvent(picked.address) },
                                contactAllowed = state.contactAllowed,
                            )
                        }
                        IconButton(onClick = { chosen = null }) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        Timeline(
            day = selectedDay,
            offset = dayOffset,
            onOffset = { dayOffset = kotlin.math.floor(it); playing = false },
            week = week,
            onWeek = { week = it },
            playing = playing,
            onPlay = {
                if (!playing) dayOffset = TimelinePlayback.restartOffset(dayOffset, lastOffset)
                playing = !playing
            },
            showing = visible.size,
        )
    }
}

/**
 * The slider, the Day | Week toggle and the play button.
 *
 * Sixty days because that is about as far ahead as anything is announced and
 * because a slider over a year has no useful resolution under a thumb.
 */
@Composable
private fun Timeline(
    day: LocalDate,
    offset: Float,
    onOffset: (Float) -> Unit,
    week: Boolean,
    onWeek: (Boolean) -> Unit,
    playing: Boolean,
    onPlay: () -> Unit,
    showing: Int,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                EventTimes.render(EventWhen.OnDates(day), ZoneId.systemDefault()),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (showing == 1) "1 event" else "$showing events",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onPlay) {
                Icon(
                    if (playing) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = if (playing) "Stop" else "Play the next few weeks",
                )
            }
            Slider(
                value = offset,
                onValueChange = onOffset,
                valueRange = 0f..TIMELINE_DAYS.toFloat(),
                // No step ticks: sixty of them draw a dotted line across the
                // bar and read as decoration. The value is whole days anyway
                // -- the label and the window both floor it.
                steps = 0,
                // The default inactive track is `secondaryContainer`, which in
                // this theme is the brand accent -- so an untouched slider drew
                // a full accent bar and read as "the whole window is selected".
                colors = SliderDefaults.colors(
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier.weight(1f),
            )
        }
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            listOf(false to "Day", true to "Week").forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = week == value,
                    onClick = { onWeek(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, 2),
                    label = { Text(label) },
                )
            }
        }
    }
}

/**
 * The events as pins: one point per event at the centre of its cell.
 *
 * The address is the pin's id, so a tap comes back as the thing the card and
 * the detail screen are keyed on, and the sport's colour rides along as a
 * property because the style engine, not this, decides which pins are drawn.
 */
private fun pinsOf(events: List<SpotEvent>): List<MapPin> = events.mapNotNull { event ->
    val cell = event.geohash?.let { Geohash.decode(it) } ?: return@mapNotNull null
    MapPin(
        id = event.address,
        latitude = cell.latitude,
        longitude = cell.longitude,
        // §35 review: cancelled events used to show as ordinary pins, with no
        // way to tell one apart from the map -- the one place on the map
        // screen that said so was the card under a tapped pin. Greyed out
        // here for the same reason the calendar list strikes the title
        // through: the listing stays put and legible, marked rather than
        // hidden, so a rider re-checking a jam they saw last week can still
        // find it.
        properties = mapOf(PROPERTY_COLOUR to hexColour(event.sports.firstOrNull(), event.cancelled)),
    )
}

/**
 * A sport's colour as a style engine reads one, or a neutral grey when the
 * event is cancelled -- consistent with [EventRow]'s strike-through, which
 * also drops a cancelled event's colour to `onSurfaceVariant`.
 *
 * The same [sportColour] the calendar's dots use, written as `#rrggbb`
 * because a style expression takes a CSS colour and not an Android int.
 */
private fun hexColour(sport: String?, cancelled: Boolean): String {
    val colour = if (cancelled) CancelledPinColour else sportColour(sport)
    return String.format("#%06X", colour.toArgb() and 0xFFFFFF)
}

/** A neutral grey, independent of the theme like every other pin colour on this map. */
private val CancelledPinColour = androidx.compose.ui.graphics.Color(0xFF9E9E9E)

/**
 * The camera's opening view: the rider's own region, or the UK.
 *
 * A four-character geohash is about 20km across, which is the right first
 * question ("what is on near me") without pretending to a precision the app
 * never asked the phone for. With no location at all the answer is the
 * country, which is what §18 is populating.
 */
private fun openingFrame(region: String?): MapFrame {
    val cell = region?.let { Geohash.decode(it) }
    return if (cell != null) {
        MapFrame.Bounds(
            south = cell.minLatitude,
            west = cell.minLongitude,
            north = cell.maxLatitude,
            east = cell.maxLongitude,
        )
    } else {
        MapFrame.UNITED_KINGDOM
    }
}

private const val PROPERTY_COLOUR = "colour"
private const val DAYS_IN_WEEK = 7

/** The zoom a single pin is shown at: a town around it, not a pinhead. */
private const val TOWN_ZOOM = 11.0

/** How far ahead the timeline reaches, and how fast play walks it (§18d). */
private const val TIMELINE_DAYS = 60
private const val STEP_MILLIS = 600L
