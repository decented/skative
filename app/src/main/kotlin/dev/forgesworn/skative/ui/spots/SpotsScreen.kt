@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.events.EventsList
import dev.forgesworn.skative.ui.events.EventsView
import dev.forgesworn.skative.ui.events.SpotsSegment

/**
 * The spots and parks directory (decisions-v0.2 §12, §25n).
 *
 * Map first since §25n -- "it's a text-based directory, but really it should be
 * map first" -- so what is left here is the assembly: the tab's bar, the
 * Places | Events segment, the first-open location nudge, and then either
 * [SpotsMapView] or the Events list. The map, the sheet and the list it holds
 * are [SpotsMapView] and [SpotsList].
 *
 * §12's rule survives the change and is why the search field is the first
 * thing over the map: a rider who never grants location can still find every
 * spot by typing, and the permission is asked for on a tap rather than on the
 * way in.
 */
@Composable
fun SpotsScreen(
    onOpenSpot: (String) -> Unit,
    onAddSpot: () -> Unit,
    onOpenEvent: (String) -> Unit,
    onAddEvent: () -> Unit,
    /**
     * The gear at the right end of the header (navigation overhaul §5,
     * decisions §55). Logged out too: this is the landing, and Settings has to
     * stay reachable from it.
     */
    onOpenSettings: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: SpotsViewModel = viewModel(factory = SpotsViewModel.factory(application))
    val state by viewModel.state.collectAsStateWithLifecycle()
    val container = remember { SkativeContainer.get(application) }
    val segment by container.spotsSegment.collectAsStateWithLifecycle()
    val eventsView by container.eventsView.collectAsStateWithLifecycle()
    // Both segments now draw a map over the bottom of the screen -- Events
    // when it is on its map view, Places always -- and a map is where the
    // Scaffold's own button cannot go.
    val mapIsShowing = segment == SpotsSegment.PLACES ||
        (segment == SpotsSegment.EVENTS && eventsView == EventsView.MAP)

    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.onLocationPermission(granted) }
    val context = LocalContext.current

    // The tab's own first-open nudge (bug sweep 2026-09-15), mirroring the
    // Events segment's: the view model decides, once, whether this is a
    // fresh phone with nothing to subscribe to, and this effect is only how
    // it reaches the system dialog -- the same one "Use my location" opens.
    LaunchedEffect(state.autoRequestLocation) {
        if (!state.autoRequestLocation) return@LaunchedEffect
        permission.launch(CoarseLocation.PERMISSION)
        viewModel.autoLocationRequestHandled()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Spots") },
                actions = { dev.forgesworn.skative.ui.common.SettingsGear(onOpenSettings) },
            )
        },
        floatingActionButton = {
            // One button, two meanings, following the segment: a rider looking
            // at Events who taps "Add" means an event, and a form for a spot
            // would be the app not listening.
            //
            // Except over a map, which has its own controls along its edges
            // and, on Places, a sheet across its bottom. Each map draws its
            // own small button, over the map rather than over the controls.
            if (!mapIsShowing) {
                ExtendedFloatingActionButton(
                    onClick = if (segment == SpotsSegment.PLACES) onAddSpot else onAddEvent,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(if (segment == SpotsSegment.PLACES) "Add a spot" else "Add an event") },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // Places | Events (§13). Two halves of one question -- where can I
            // go, and what is on -- so one tab with a segment rather than two
            // tabs competing for the same corner of the screen.
            SingleChoiceSegmentedButtonRow(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                SpotsSegment.entries.forEachIndexed { index, choice ->
                    SegmentedButton(
                        selected = segment == choice,
                        onClick = { container.spotsSegment.value = choice },
                        shape = SegmentedButtonDefaults.itemShape(index, SpotsSegment.entries.size),
                        label = { Text(choice.label) },
                    )
                }
            }

            if (segment == SpotsSegment.EVENTS) {
                EventsList(onOpenEvent = onOpenEvent, onAddEvent = onAddEvent)
                return@Column
            }

            SpotsMapView(
                state = state,
                viewModel = viewModel,
                onOpenSpot = onOpenSpot,
                onAddSpot = onAddSpot,
                // The chip on the landing card asks the same way the old one
                // did: granted already, take the fix; otherwise the system
                // dialog, and nothing happens until the rider answers.
                onUseMyLocation = {
                    if (CoarseLocation.granted(context)) {
                        viewModel.onLocationPermission(true)
                    } else {
                        permission.launch(CoarseLocation.PERMISSION)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** A sport as one character, because a row has no room for three words. */
fun sportIcon(sport: String): String = when (sport) {
    "skate" -> "🛹"
    "scooter" -> "🛴"
    "bmx" -> "🚲"
    else -> "•"
}

/** The attribute chips a spot's detail and its list row share. */
@Composable
fun SpotAttributeChips(row: SpotRowUi) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        row.spot.features.forEach { feature ->
            SuggestionChip(onClick = {}, label = { Text(SpotVocabulary.label(feature)) })
        }
    }
}
