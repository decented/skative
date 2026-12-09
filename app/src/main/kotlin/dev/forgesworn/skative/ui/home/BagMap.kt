@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TricksMap
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.ui.common.MapFrame
import dev.forgesworn.skative.ui.common.MapPin
import dev.forgesworn.skative.ui.common.MapPinStyle
import dev.forgesworn.skative.ui.common.MapTilesFailedRow
import dev.forgesworn.skative.ui.common.SkativeMap
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.theme.NotYetFilmedDot
import dev.forgesworn.skative.ui.theme.sportColour
import java.io.File

/**
 * The map of the rider's own tricks (decisions-v0.2 §20c).
 *
 * One pin per **spot**, with the number of clips there written on it. Never a
 * pin per clip: where inside a park a trick happened is not something the app
 * knows or wants to, and a spread of pins across one skatepark would be
 * inventing it. [TricksMap] does the counting, purely; this draws the result
 * and opens what a rider taps.
 *
 * Nothing about the rider's clips leaves the phone for this. The pins are
 * drawn locally over tiles, and the only thing the tile server learns is which
 * part of the country is on the screen -- the same as the events map, which is
 * why they share [SkativeMap] and §18d's one Settings row covers both.
 */
@Composable
fun BagMapView(sport: Sport, state: BagUiState, onOpenDeck: (PlayerDeck) -> Unit, onOpenSpot: (String) -> Unit) {
    val context = LocalContext.current
    val container = remember { SkativeContainer.get(context) }
    // Null until the store answers, and the map is not built until it does:
    // starting on the default and then learning the rider set their own would
    // mean building a renderer to throw it away.
    val styleUrl by container.networkSettings.mapStyleUrl.collectAsState(initial = null)
    var styleFailed by remember { mutableStateOf(false) }

    // §20c's other chip. The sport's chip is the Bag's tab, which is already
    // this sport, so it is not drawn again here.
    var failsAndBailsOnly by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<String?>(null) }

    val counted = remember(state.mapClips, state.spotsById, failsAndBailsOnly) {
        TricksMap.pins(
            claims = state.mapClips.map { it.claim },
            spotsById = state.spotsById,
            sport = sport,
            failsAndBailsOnly = failsAndBailsOnly,
        )
    }

    // §39: every spot and park in the directory, not only the ones with a
    // clip. The full directory, unlike `spotsById` above (which only ever
    // holds the spots this rider's own claims name) -- a deliberate, heavier
    // read that this one screen accepts so the map stops looking empty to a
    // rider who has plenty of parks near them and no clips yet.
    val allSpots by container.spots.observeSpots().collectAsStateWithLifecycle(initialValue = emptyList())
    val notYet = remember(allSpots, counted.filmedSpotIds, sport) {
        TricksMap.notYet(allSpots, sport, counted.filmedSpotIds)
    }

    val frame = remember(counted.pins, notYet) { frameFor(counted.pins, notYet) }
    val colour = hexColour(sport)
    val pins = remember(counted.pins, notYet, colour) {
        val filmed = counted.pins.map { pin ->
            MapPin(
                id = pin.spotId,
                latitude = pin.latitude,
                longitude = pin.longitude,
                // A number, not a string: the style engine adds these up
                // across a cluster, so a cluster reads in clips exactly as
                // the pins it swallowed do.
                properties = mapOf(
                    PROPERTY_CLIPS to pin.clipCount,
                    PROPERTY_COLOUR to colour,
                    PROPERTY_RADIUS to PIN_RADIUS,
                ),
            )
        }
        // Zero, not absent: a mixed source where some pins carry a numeric
        // property and some do not is a cluster sum the style engine cannot
        // add up. The label layer hides a zero on its own (SkativeMap).
        val unfilmed = notYet.map { pin ->
            MapPin(
                id = pin.spotId,
                latitude = pin.latitude,
                longitude = pin.longitude,
                properties = mapOf(
                    PROPERTY_CLIPS to 0,
                    PROPERTY_COLOUR to NOT_YET_COLOUR,
                    PROPERTY_RADIUS to NOT_YET_RADIUS,
                ),
            )
        }
        filmed + unfilmed
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = failsAndBailsOnly,
                onClick = { failsAndBailsOnly = !failsAndBailsOnly },
                label = { Text(stringResource(R.string.section_bails)) },
            )
            if (counted.noSpotCount > 0) {
                // The clips the map cannot place, kept in sight rather than
                // silently missing from the counts -- and one tap from being
                // watched, which is the only thing a rider wants to do with
                // them.
                AssistChip(
                    onClick = {
                        val newest = state.mapClips
                            .filter { it.claim.spotId.isNullOrBlank() }
                            .maxByOrNull { it.claim.performedAt }
                        if (newest != null) onOpenDeck(PlayerDeck.noSpot(sport.id, newest.claim.id))
                    },
                    label = {
                        Text(
                            pluralStringResource(
                                R.plurals.map_no_spot_chip,
                                counted.noSpotCount,
                                counted.noSpotCount,
                            ),
                        )
                    },
                )
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val url = styleUrl
            if (url == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                }
            } else {
                SkativeMap(
                    styleUrl = url,
                    pins = pins,
                    frame = frame,
                    // The frame is computed from the pins, so the camera is
                    // asked to fit them again whenever they change -- which is
                    // what a rider ticking Fails & Bails means by it.
                    reframeKey = frame,
                    onPick = { id ->
                        // A filmed spot opens today's sheet, in place; a
                        // "not yet" one has nothing of the rider's to show,
                        // so it goes straight to the Spots map's own screen
                        // and its "Add clip here" (§39).
                        if (counted.pins.any { it.spotId == id }) picked = id else onOpenSpot(id)
                    },
                    onStyleLoaded = { styleFailed = false },
                    onStyleFailed = { styleFailed = true },
                    modifier = Modifier.fillMaxSize(),
                    pinStyle = MapPinStyle(
                        radius = PIN_RADIUS,
                        colourProperty = PROPERTY_COLOUR,
                        labelProperty = PROPERTY_CLIPS,
                        clusterSumProperty = PROPERTY_CLIPS,
                        radiusProperty = PROPERTY_RADIUS,
                    ),
                    locateMe = true,
                )
            }
            if (counted.pins.isEmpty() && notYet.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.align(Alignment.TopCenter).padding(12.dp),
                ) {
                    Text(
                        // §1 of the fix (bug sweep 2026-09-15, "the map of your
                        // tricks is empty"): a rider-created spot with no
                        // coordinate is not lost -- it is counted into
                        // `noSpotCount` -- but a screen that only ever says "tag
                        // a clip and it appears here" to a rider who *has*
                        // tagged clips reads as broken. This is the honest
                        // remainder: why nothing drew, and what fixes it next
                        // time (§1's back-fill, tagging at the spot again with
                        // location allowed).
                        if (counted.noSpotCount > 0) {
                            pluralStringResource(
                                R.plurals.map_no_spot_message,
                                counted.noSpotCount,
                                counted.noSpotCount,
                            )
                        } else {
                            stringResource(R.string.map_no_pins)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }

        if (styleFailed) MapTilesFailedRow()
    }

    val spot = picked?.let { id -> counted.pins.firstOrNull { it.spotId == id } }
    if (spot != null) {
        ModalBottomSheet(onDismissRequest = { picked = null }) {
            SpotTricksSheet(
                pin = spot,
                sportId = sport.id,
                clips = state.mapClips.filter { it.claim.spotId == spot.spotId },
                failsAndBailsOnly = failsAndBailsOnly,
                onOpenDeck = { deck ->
                    picked = null
                    onOpenDeck(deck)
                },
            )
        }
    }
}

/**
 * What is at a spot: the tricks, not the clips.
 *
 * Grouped by variant for the same reason the Bag's grids are -- three
 * kickflips at one park are one trick a rider has done there -- with the
 * clips themselves one tap further in, on the player's spot deck.
 */
@Composable
private fun SpotTricksSheet(
    pin: TricksMap.Pin,
    sportId: String,
    clips: List<MapClipUi>,
    failsAndBailsOnly: Boolean,
    onOpenDeck: (PlayerDeck) -> Unit,
) {
    val shown = remember(clips, failsAndBailsOnly) {
        // §30: sketchy keeps its own row, so this chip stays bail-or-fail.
        clips.filter { !failsAndBailsOnly || it.claim.outcome.isFailOrBail }
    }
    val tricks = remember(shown) {
        shown
            .groupBy { it.claim.variantKey }
            .map { (_, ofVariant) -> ofVariant.sortedByDescending { it.claim.performedAt } }
            .sortedByDescending { it.first().claim.performedAt }
    }
    val newest = shown.maxByOrNull { it.claim.performedAt }

    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        Text(
            pin.name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text(
            pluralStringResource(R.plurals.map_spot_clips, pin.clipCount, pin.clipCount) +
                " · " +
                pluralStringResource(R.plurals.map_spot_tricks, pin.trickCount, pin.trickCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
        if (newest != null) {
            TextButton(
                onClick = { onOpenDeck(PlayerDeck.mapSpot(pin.spotId, sportId, newest.claim.id, failsAndBailsOnly)) },
                modifier = Modifier.padding(horizontal = 8.dp),
            ) { Text(pluralStringResource(R.plurals.map_all_clips_here, pin.clipCount, pin.clipCount)) }
        }
        HorizontalDivider()
        LazyColumn(Modifier.fillMaxWidth().height(SHEET_LIST_HEIGHT)) {
            items(tricks, key = { it.first().claim.variantKey.storageKey() }) { ofVariant ->
                TrickAtSpotRow(
                    ofVariant = ofVariant,
                    onClick = {
                        onOpenDeck(PlayerDeck.mapSpot(pin.spotId, sportId, ofVariant.first().claim.id, failsAndBailsOnly))
                    },
                )
            }
        }
    }
}

/** One trick at a spot: its newest clip's sticker, its name, and how it has gone. */
@Composable
private fun TrickAtSpotRow(ofVariant: List<MapClipUi>, onClick: () -> Unit) {
    val newest = ofVariant.first()
    val landed = ofVariant.count { it.claim.outcome == Outcome.LANDED }
    val attempts = ofVariant.count { it.claim.outcome.isAttempt }
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.width(48.dp).aspectRatio(1f)) {
                AsyncImage(
                    model = File(newest.stickerPath),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)),
                )
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    newest.trickName,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    newest.variantLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Both numbers, and neither when it is zero: "0 fails &
                // bails" on every row a rider has never slammed is noise, and
                // §20a keeps the two not-landed outcomes as one word.
                Text(
                    listOfNotNull(
                        landed.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.map_landed_count, it, it) },
                        attempts.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.map_attempt_count, it, it) },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Where the camera opens: around the pins there are.
 *
 * One pin has no box -- a bounds of zero area is a camera update the renderer
 * cannot satisfy -- so it gets a zoom instead, close enough to see the park
 * and the streets round it. With nothing to show at all the answer is the
 * country, which is the same thing the events map opens on.
 *
 * Framed on the rider's **filmed** spots alone, [notYet] (§39) only when
 * there are none: the whole point of a rider's own map is to open on their
 * own scene, and a directory covering the whole country would otherwise pull
 * the camera out to fit parks three hundred miles away the moment one such
 * spot is in it. A rider with nothing filmed yet gets the nearest thing to
 * "their scene" the directory has: the parks around them, not yet visited.
 */
private fun frameFor(pins: List<TricksMap.Pin>, notYet: List<TricksMap.NotYetPin> = emptyList()): MapFrame {
    val points = pins.map { it.latitude to it.longitude }
        .ifEmpty { notYet.map { it.latitude to it.longitude } }
    return when {
        points.isEmpty() -> MapFrame.UNITED_KINGDOM
        points.size == 1 -> MapFrame.Centre(points.first().first, points.first().second, SINGLE_PIN_ZOOM)
        else -> MapFrame.Bounds(
            south = points.minOf { it.first },
            west = points.minOf { it.second },
            north = points.maxOf { it.first },
            east = points.maxOf { it.second },
        )
    }
}

/** The sport's own colour, as a style expression reads one. */
private fun hexColour(sport: Sport): String =
    String.format("#%06X", sportColour(sport.id).toArgb() and 0xFFFFFF)

/** [NotYetFilmedDot], as a style expression reads one (§39). */
private val NOT_YET_COLOUR = String.format("#%06X", NotYetFilmedDot.toArgb() and 0xFFFFFF)

private const val PROPERTY_CLIPS = "clips"
private const val PROPERTY_COLOUR = "colour"
private const val PROPERTY_RADIUS = "radius"

/** Bigger than the events map's pins, because these have a number written on them. */
private const val PIN_RADIUS = 14f

/** Smaller and muted: a spot the rider has not filmed at yet (§39). */
private const val NOT_YET_RADIUS = 6f

/** §20c: one pin has no bounds to fit, so it gets a zoom. */
private const val SINGLE_PIN_ZOOM = 13.0

private val SHEET_LIST_HEIGHT = 320.dp
