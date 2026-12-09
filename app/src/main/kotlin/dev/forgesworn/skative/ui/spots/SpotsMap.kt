@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package dev.forgesworn.skative.ui.spots

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.BottomSheetScaffold
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetScaffoldState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberStandardBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.SpotKindGroup
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.common.MapFrame
import dev.forgesworn.skative.ui.common.MapPin
import dev.forgesworn.skative.ui.common.MapTilesFailedRow
import dev.forgesworn.skative.ui.common.SkativeMap
import dev.forgesworn.skative.ui.events.MapViewport
import kotlinx.coroutines.delay

/**
 * Spots, as a map (decisions-v0.2 §25n).
 *
 * The owner, opening the tab: "it's a text-based directory, but really it
 * should be map first". So the map is the screen and everything else sits over
 * it -- the search field floating at the top, one filters button beside it,
 * and the list that used to *be* this tab pulled up from the bottom.
 *
 * Three things §12 built into the search-first screen are kept, because they
 * were the reasons it was built that way:
 *
 * - typing needs no permission, and the field is the first thing on the
 *   screen. A rider who will never grant location can still find every spot;
 * - a rider with no location and no search lands on the country rather than
 *   on nothing, and is told plainly what to do about it -- §25n's one explicit
 *   warning;
 * - the permission is still asked for on a tap (the chip here, the crosshair
 *   on the map), never as a toll on the way in.
 *
 * And §25n's other warning -- 2,638 seeded parks is the first thing in the app
 * that could feel slow on a Pixel 4a -- is [SpotsViewport]: the pins are the
 * ones in the visible box, capped, recut whenever the camera settles.
 */
@Composable
fun SpotsMapView(
    state: SpotsUiState,
    viewModel: SpotsViewModel,
    onOpenSpot: (String) -> Unit,
    onAddSpot: () -> Unit,
    onUseMyLocation: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context) }
    // Null until the store answers, and the map is not built until it does --
    // the events map's reason: building a renderer on the default style only
    // to learn the rider set their own is the flicker reported as "the map is
    // blank".
    val styleUrl by container.networkSettings.mapStyleUrl.collectAsState(initial = null)
    var styleFailed by remember { mutableStateOf(false) }
    var filtersOpen by remember { mutableStateOf(false) }
    var areaOpen by remember { mutableStateOf(false) }

    // Where the camera opens, and the box to cut the pins from before the
    // renderer has told us one. Without the second, the first paint of the
    // map has no pins on it at all until the camera first settles.
    val opening = remember(state.region) { openingFrame(state.region) }
    var viewport by remember { mutableStateOf<MapViewport?>(null) }
    val openingBox = remember(opening) {
        MapViewport(south = opening.south, west = opening.west, north = opening.north, east = opening.east)
    }
    val box = viewport ?: openingBox

    // The camera. It is the rider's -- [SkativeMap] leaves it alone unless
    // `reframeKey` changes -- and there are exactly two things allowed to
    // move it.
    var searchFrame by remember { mutableStateOf<MapFrame.Bounds?>(null) }
    var frameKey by remember { mutableIntStateOf(0) }
    var glide by remember { mutableStateOf(false) }

    // One: a search, because it is the only way to reach a park in another
    // town (§12) and a rider who typed "Southbank" and watched the map sit
    // over their own county would think the search had failed.
    //
    // Keyed on the typing settling rather than on the results (review round
    // 1): the results are a new list on every rebuild, so keying on them
    // re-framed the camera at every keystroke and, worse, yanked a rider's
    // pan back when a location fix arrived and perturbed the distances the
    // search orders by. The delay is the typing stopping; the search itself
    // is an in-memory pass and has landed long before it is up.
    val rows = rememberUpdatedState(state.results)
    LaunchedEffect(state.query) {
        if (state.query.isBlank()) {
            searchFrame = null
            return@LaunchedEffect
        }
        delay(SEARCH_SETTLE_MS)
        val frame = boundsOf(rows.value.mapNotNull { it.spot.geohash }) ?: return@LaunchedEffect
        if (frame == searchFrame) return@LaunchedEffect
        searchFrame = frame
        glide = true
        frameKey++
    }

    // Two: the location arriving. Without this the opening frame is only ever
    // read when the style loads, so a fix that lands a moment later left the
    // map sitting on the whole country and "start where you are" was not true
    // (review round 1). It glides rather than jumps once there is something
    // on the screen to glide from.
    LaunchedEffect(opening) {
        if (searchFrame != null) return@LaunchedEffect
        glide = frameKey > 0
        frameKey++
    }

    val pins = remember(state.searching, state.results, state.mapSpots, box) {
        val spots = if (state.searching) {
            // Already capped by the view model's search limit, and the point
            // of a result is that it is off screen until the camera moves.
            state.results.map { it.spot }.filter { !it.geohash.isNullOrBlank() }
        } else {
            SpotsViewport.visible(state.mapSpots, box)
        }
        spots.mapNotNull { spot ->
            val cell = spot.geohash?.let { Geohash.decode(it) } ?: return@mapNotNull null
            MapPin(id = spot.id, latitude = cell.latitude, longitude = cell.longitude)
        }
    }

    val sheetState = rememberBottomSheetScaffoldState(
        bottomSheetState = rememberStandardBottomSheetState(
            // Resting over the map rather than hidden: the nearest few are
            // what the list is for, and a sheet with no handle showing is one
            // nobody finds.
            initialValue = SheetValue.PartiallyExpanded,
            skipHiddenState = true,
        ),
    )
    // A search fills the sheet, so the sheet comes up to meet it.
    LaunchedEffect(state.searching) {
        if (state.searching) sheetState.bottomSheetState.expand() else sheetState.bottomSheetState.partialExpand()
    }

    // §43's rule for landscape, applied here: the bars leave a landscape phone
    // barely 150dp and a 200dp peek is all of it, so the sheet covered the map,
    // the search row and the area chip. The peek follows the room there is.
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    BoxWithConstraints(modifier) {
    BottomSheetScaffold(
        scaffoldState = sheetState,
        sheetPeekHeight = sheetPeekFor(landscape, if (constraints.hasBoundedHeight) maxHeight else null),
        sheetContent = {
            // A `LazyColumn` in a sheet has to be told how tall it is, and the
            // honest answer is "as much as the sheet can have": measured here
            // rather than taken as a fraction of the screen, because the tab
            // sits under a bar, a segment and the app's own navigation bar and
            // a fraction that fits a tall phone runs off the bottom of a short
            // one. `sheetPeekHeight` is what decides where it rests.
            BoxWithConstraints {
                val available = if (constraints.hasBoundedHeight) maxHeight else FALLBACK_LIST_HEIGHT
                // Short of the whole sheet by the height of the floating
                // search row and the sheet's own drag handle (review round
                // 1). A sheet that expands to the full height covers the
                // field, its clear button and the filters button, so a rider
                // pulling the list up over their search can no longer see or
                // clear what they typed -- and the search is exactly what
                // fills the sheet.
                val height = (available - TOP_RESERVE).coerceAtLeast(if (landscape) LANDSCAPE_MIN_PEEK else SHEET_PEEK)
                SpotsList(state, onOpenSpot, Modifier.height(height))
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                // The map stops where the resting sheet starts, so the
                // crosshair and the Add button are not buried under it.
                .padding(bottom = padding.calculateBottomPadding()),
        ) {
            val url = styleUrl
            if (url == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                SkativeMap(
                    styleUrl = url,
                    pins = pins,
                    frame = searchFrame ?: opening,
                    reframeKey = frameKey,
                    // The very first frame jumps, because there is nothing
                    // to glide from; every later one glides, so the rider can
                    // see that the map moved and roughly where from.
                    ease = glide,
                    onViewport = { viewport = it },
                    onPick = onOpenSpot,
                    onStyleLoaded = { styleFailed = false },
                    onStyleFailed = { styleFailed = true },
                    modifier = Modifier.fillMaxSize(),
                    // The same crosshair the events and tricks maps have
                    // (§25n: "the same control on all three maps").
                    locateMe = true,
                )
            }

            Column(Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
                SearchBar(
                    query = state.query,
                    onQuery = viewModel::onQueryChanged,
                    filtersActive = state.filter.isActive,
                    onFilters = { filtersOpen = true },
                )
                if (styleFailed) {
                    Surface(
                        tonalElevation = 3.dp,
                        shadowElevation = 3.dp,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.padding(horizontal = 12.dp),
                    ) {
                        MapTilesFailedRow()
                    }
                }
                // §25n's warning, answered: no location and no search is the
                // whole country on the screen, and the rider is told what to
                // do about it rather than left to guess.
                if (!state.hasLocation && !state.searching) {
                    LandingCard(state = state, onUseMyLocation = onUseMyLocation, onChooseTown = { areaOpen = true })
                }
                // Once an area is set it is one small chip, and the same sheet (§46).
                state.area?.let { AreaChip(label = it.describe(), onClick = { areaOpen = true }) }
                // A fix that never came leaves the area as it was, so this is
                // all it says (the landing card is for a map with no area).
                if (state.locationFailed) {
                    Surface(
                        tonalElevation = 3.dp,
                        shadowElevation = 3.dp,
                        shape = MaterialTheme.shapes.large,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text(
                            "Couldn't get your location",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            // Small, and over the map, for the events map's reason: the
            // extended button says what it does in words and there is no room
            // for words between the sheet and the search field.
            FloatingActionButton(
                onClick = onAddSpot,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add a spot")
            }
        }
    }
    }

    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && filtersOpen) {
        ModalBottomSheet(
            onDismissRequest = { filtersOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            SpotFilterSheet(state, viewModel)
        }
    }

    if (dev.forgesworn.skative.ui.common.LocalRetainedContentVisible.current && areaOpen) {
        ModalBottomSheet(
            onDismissRequest = { areaOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            AreaSheet(state, viewModel, onUseMyLocation = onUseMyLocation, onDone = { areaOpen = false })
        }
    }
}

/**
 * The search field, floating, with the filters button beside it.
 *
 * "If there's additional filters, that should be a little thing you tap and it
 * pops up" (§25n). One button, a dot on it when anything is on, and the chips
 * themselves unchanged behind it.
 */
@Composable
private fun SearchBar(
    query: String,
    onQuery: (String) -> Unit,
    filtersActive: Boolean,
    onFilters: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            tonalElevation = 3.dp,
            shadowElevation = 3.dp,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.weight(1f),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQuery,
                label = { Text("Search spots") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotBlank()) {
                        IconButton(onClick = { onQuery("") }) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear the search")
                        }
                    }
                },
                singleLine = true,
                // The field's own corners follow the card it floats in;
                // left alone they are the square ones a form uses, and a
                // square field inside a rounded card reads as a mistake.
                shape = MaterialTheme.shapes.extraLarge,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // No card behind this one: the tonal button is its own opaque shape,
        // and a second background round it would draw a box on the map.
        BadgedBox(badge = { if (filtersActive) Badge() }) {
            FilledTonalIconButton(onClick = onFilters) {
                Icon(Icons.Filled.FilterList, contentDescription = "Filters")
            }
        }
    }
}

/**
 * What the map says to a rider it has never been told the whereabouts of.
 *
 * Both lines are the ones the search-first screen used, kept word for word and
 * gated the same way (bug sweep 2026-09-15): `subscribesToNothing` first,
 * because it is recomputed from durable state on every launch, and
 * `locationRefused` only as the "a region already exists, so nothing changed"
 * case. The third line is this screen's own, and is the one §25n asks for:
 * the map is showing the country, and here is what to do about that.
 */
@Composable
private fun LandingCard(state: SpotsUiState, onUseMyLocation: () -> Unit, onChooseTown: () -> Unit) {
    Surface(
        tonalElevation = 3.dp,
        shadowElevation = 3.dp,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                when {
                    state.subscribesToNothing ->
                        "No area and no spot saved — search still finds everything, but new " +
                            "listings and edits won't reach this phone yet. Choose a town, allow location, " +
                            "or save a spot, to start watching for them."
                    state.locationRefused -> "No location, no problem — search finds everything."
                    else ->
                        "Showing all of Great Britain. Search for a spot, choose a town, or allow " +
                            "location to start where you are."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AssistChip(
                    onClick = onUseMyLocation,
                    leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                    label = { Text("Use my location") },
                )
                AssistChip(
                    onClick = onChooseTown,
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    label = { Text("Choose a town") },
                )
                if (state.locating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }
        }
    }
}

/**
 * The Spots tab's filters (decisions-v0.2 §12), behind §25n's one button.
 *
 * The chips are unchanged: kind first, because it is the coarsest cut and the
 * one a rider looking for a shop reaches for; then the sports, which also
 * decide what "Sessions today" means; then the four toggles. What changed is
 * only where they live -- a row of chips across the top of a map is a row of
 * chips over the thing the rider came to look at.
 */
@Composable
private fun SpotFilterSheet(state: SpotsUiState, viewModel: SpotsViewModel) {
    Column(
        Modifier
            .fillMaxWidth()
            // Scrollable and clear of the navigation bar: two rows of chips
            // wrap to three or four on a narrow phone, and the "N of M spots
            // match" line was the first thing off the bottom.
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .navigationBarsPadding(),
    ) {
        Text("Filters", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SpotKindGroup.entries.forEach { group ->
                FilterChip(
                    selected = group in state.filter.kinds,
                    onClick = { viewModel.toggleKind(group) },
                    label = { Text(group.label) },
                )
            }
            SpotVocabulary.sports.forEach { sport ->
                FilterChip(
                    selected = sport in state.filter.sports,
                    onClick = { viewModel.toggleFilterSport(sport) },
                    label = { Text("${sportIcon(sport)} ${SpotVocabulary.label(sport)}") },
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = state.filter.indoor,
                onClick = { viewModel.toggleIndoor() },
                label = { Text("Indoor") },
            )
            FilterChip(
                selected = state.filter.openNow,
                onClick = { viewModel.toggleOpenNow() },
                label = { Text("Open now") },
            )
            FilterChip(
                selected = state.filter.hasPrices,
                onClick = { viewModel.toggleHasPrices() },
                label = { Text("Has prices") },
            )
            FilterChip(
                selected = state.filter.sessionsToday,
                onClick = { viewModel.toggleSessionsToday() },
                label = { Text("Sessions today") },
            )
            if (state.filter.isActive) {
                AssistChip(onClick = { viewModel.clearFilters() }, label = { Text("Clear") })
            }
        }
        if (state.filter.isActive) {
            Text(
                "${state.matching} of ${state.total} spots match.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The camera's opening view: the rider's own region, or the country.
 *
 * The events map's, for the same reason it gives: a four-character geohash is
 * about 20km across, which is the right first question without pretending to a
 * precision the app never asked the phone for. With no location at all the
 * answer is Great Britain, which is where §12's seed is -- §25n: "when there
 * is no location and no search, open on the country rather than on nothing".
 */
internal fun openingFrame(region: String?): MapFrame.Bounds {
    val cell = region?.let { Geohash.decode(it) } ?: return MapFrame.UNITED_KINGDOM
    return MapFrame.Bounds(
        south = cell.minLatitude,
        west = cell.minLongitude,
        north = cell.maxLatitude,
        east = cell.maxLongitude,
    )
}

/** A box round some geohashes, with a little room, or null when there are none. */
internal fun boundsOf(geohashes: List<String>): MapFrame.Bounds? {
    val cells = geohashes.mapNotNull { Geohash.decode(it) }
    if (cells.isEmpty()) return null
    return MapFrame.Bounds(
        south = cells.minOf { it.minLatitude } - RESULT_MARGIN,
        west = cells.minOf { it.minLongitude } - RESULT_MARGIN,
        north = cells.maxOf { it.maxLatitude } + RESULT_MARGIN,
        east = cells.maxOf { it.maxLongitude } + RESULT_MARGIN,
    )
}

/**
 * Room round a search result, in degrees: about a kilometre.
 *
 * A single result is a precision-8 cell, twenty metres across, and fitting the
 * camera to it exactly is a rider looking at one building from above with no
 * idea which town it is in.
 */
private const val RESULT_MARGIN = 0.01

/**
 * What the expanded sheet leaves uncovered at the top: the floating search
 * row, plus the sheet's own drag handle.
 *
 * The handle is part of the sheet's height but not of the list's, so it is
 * counted here too. Whether the sheet has already taken it off the height the
 * list is measured with depends on how the sheet lays its column out, and
 * over-reserving leaves a little more map showing while under-reserving puts
 * the field back under the sheet -- so it errs upwards.
 */
private val TOP_RESERVE = 128.dp

/** What the sheet's list falls back to if it is ever measured unbounded. */
private val FALLBACK_LIST_HEIGHT = 420.dp

/**
 * How long the typing has to stop before the camera chases a search.
 *
 * Long enough that "Sou", "Sout", "South" is one move rather than three, short
 * enough that a rider who has finished typing is not left waiting.
 */
private const val SEARCH_SETTLE_MS = 400L

/** Enough of the sheet to show its handle and the nearest few (§25n). */
private val SHEET_PEEK = 200.dp

/** What a landscape sheet rests at, at least: its handle and the top of its header. */
private val LANDSCAPE_MIN_PEEK = 56.dp

/** The share of a landscape screen's height the resting sheet may take; the rest is map. */
private const val LANDSCAPE_PEEK_SHARE = 0.25f

/**
 * Where the list sheet rests. Portrait keeps [SHEET_PEEK]. In landscape it is a
 * quarter of the height there is ([available], the room under the bars), but
 * never under [LANDSCAPE_MIN_PEEK] and never over [SHEET_PEEK], so the area chip
 * and the map stay in view and the rider pulls the list up to read it.
 */
internal fun sheetPeekFor(landscape: Boolean, available: Dp?): Dp {
    if (!landscape || available == null) return SHEET_PEEK
    return (available * LANDSCAPE_PEEK_SHARE).coerceIn(LANDSCAPE_MIN_PEEK, SHEET_PEEK)
}
