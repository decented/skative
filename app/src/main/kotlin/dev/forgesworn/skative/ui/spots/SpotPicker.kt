@file:OptIn(ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.spots

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotSearch

/** One row of the spot picker: a spot in the directory, and why it is being offered. */
data class SpotSuggestion(
    val id: String,
    val name: String,
    val subtitle: String?,
    val kind: SuggestionKind,
)

enum class SuggestionKind { RECENT, NEARBY, MATCH }

/**
 * What the spot picker offers, given the directory and what the rider typed.
 *
 * Pure, and in one place, because three screens ask the same question -- the
 * add-clip tag step, the add-train form and the clip sheet's edit -- and three
 * copies of the rule would be three chances for the same park to be offered
 * differently depending on which screen the rider happened to be on.
 *
 * With nothing typed the answer is the spots the rider has used lately and,
 * once they have said where they are, the ones nearby: at the end of a session
 * the spot is almost always one of four places. Typing searches the whole
 * directory instead.
 */
object SpotSuggestions {

    const val RECENT: Int = 4
    const val NEARBY: Int = 4
    const val MATCHES: Int = 6

    fun of(
        spots: List<Spot>,
        typed: String,
        here: String?,
        recentSpotIds: List<String>,
        /**
         * Whether a suggestion says how far away it is. The add-clip picker
         * does, because the rider is standing somewhere; the train form does
         * not, because its own subtitle is already the town.
         */
        withDistance: Boolean = true,
    ): List<SpotSuggestion> {
        val query = typed.trim()
        val byId = spots.associateBy { it.id }
        if (query.isNotEmpty()) {
            return SpotSearch.search(spots, query, near = here, limit = MATCHES)
                .map { it.toSuggestion(SuggestionKind.MATCH, here, withDistance) }
        }
        val recent = recentSpotIds.mapNotNull { byId[it] }
            .take(RECENT)
            .map { it.toSuggestion(SuggestionKind.RECENT, here, withDistance) }
        val nearby = here?.let { location ->
            SpotSearch.nearest(spots, location, limit = NEARBY)
                .filter { spot -> recent.none { it.id == spot.id } }
                .map { it.toSuggestion(SuggestionKind.NEARBY, here, withDistance) }
        }.orEmpty()
        return recent + nearby
    }

    private fun Spot.toSuggestion(
        kind: SuggestionKind,
        here: String?,
        withDistance: Boolean,
    ) = SpotSuggestion(
        id = id,
        name = name,
        subtitle = listOfNotNull(
            SpotSearch.town(this),
            here.takeIf { withDistance }?.let { location ->
                SpotSearch.distanceMetres(this, location)?.let { metres -> formatDistance(metres) }
            },
        ).joinToString(" · ").takeIf { it.isNotBlank() },
        kind = kind,
    )
}

/**
 * The spot field: a picker over the directory, with free text as its fallback
 * (decisions-v0.2 §12).
 *
 * Drawn once and used wherever a spot is chosen, so that assigning a spot on
 * the way in and changing it afterwards are the same three affordances rather
 * than two screens that happen to look alike. Whatever is left in the field
 * when nothing is picked still becomes a spot of the rider's own, which is the
 * only thing that works for the bank behind the shops.
 *
 * [onCleared] is what makes "none" possible: where a clip already has a spot,
 * taking it off again is a real answer and not the same as leaving the field
 * empty because there is nothing to clear. Screens that start from nothing
 * pass null and get no chip.
 */
@Composable
fun SpotPickerField(
    name: String,
    pickedId: String?,
    suggestions: List<SpotSuggestion>,
    hasLocation: Boolean,
    onNameChanged: (String) -> Unit,
    onPicked: (SpotSuggestion) -> Unit,
    onKeepAsNew: () -> Unit,
    onLocationPermission: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onCleared: (() -> Unit)? = null,
    /**
     * Whether a name nobody has a listing for can become a spot of the
     * rider's own.
     *
     * True everywhere a clip is being tagged: the bank behind the shops has no
     * entry in any directory and never will. False where the point of picking
     * a spot is its *coordinate* -- the add-event form (§18d) wants an event
     * on the map, and a new spot with no location would put it nowhere.
     */
    allowNew: Boolean = true,
) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> onLocationPermission(granted) }

    OutlinedTextField(
        value = name,
        onValueChange = onNameChanged,
        label = { Text(stringResource(R.string.spot_label)) },
        leadingIcon = { Icon(Icons.Filled.Place, contentDescription = null) },
        supportingText = {
            when {
                pickedId != null -> Text(stringResource(R.string.spot_from_directory))
                // Only where a typed name can actually become one. Saying it
                // on the add-event form promised a spot that would never be
                // made, on a form whose whole point is the coordinate.
                name.isNotBlank() && allowNew -> Text(stringResource(R.string.spot_new_hint))
                name.isNotBlank() -> Text(stringResource(R.string.spot_pick_one))
            }
        },
        singleLine = true,
        modifier = modifier.fillMaxWidth(),
    )

    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!hasLocation) {
            AssistChip(
                onClick = {
                    if (CoarseLocation.granted(context)) {
                        onLocationPermission(true)
                    } else {
                        permission.launch(CoarseLocation.PERMISSION)
                    }
                },
                leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                label = { Text(stringResource(R.string.use_my_location)) },
            )
        }
        if (onCleared != null && (pickedId != null || name.isNotBlank())) {
            AssistChip(
                onClick = onCleared,
                leadingIcon = { Icon(Icons.Filled.Clear, contentDescription = null) },
                label = { Text(stringResource(R.string.spot_none)) },
            )
        }
        suggestions.forEach { suggestion ->
            AssistChip(
                onClick = { onPicked(suggestion) },
                label = {
                    Text(suggestion.subtitle?.let { "${suggestion.name} · $it" } ?: suggestion.name)
                },
            )
        }
        if (allowNew && name.isNotBlank() && pickedId == null &&
            suggestions.none { it.name.equals(name.trim(), ignoreCase = true) }
        ) {
            AssistChip(
                onClick = onKeepAsNew,
                leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                label = { Text(stringResource(R.string.add_spot_named, name.trim())) },
            )
        }
    }
}
