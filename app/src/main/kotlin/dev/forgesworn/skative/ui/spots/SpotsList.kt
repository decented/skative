package dev.forgesworn.skative.ui.spots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.core.SpotBuilders
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.ui.support.SupporterBadge
import dev.forgesworn.skative.ui.support.rememberSupporters

/**
 * The directory as a list (decisions-v0.2 §12), which since §25n is what the
 * map's bottom sheet holds.
 *
 * Exactly the list the tab used to *be* -- the same sections in the same
 * order, the same empty lines -- lifted out of [SpotsScreen] unchanged so the
 * sheet is the list rather than a second, thinner one that drifts from it.
 * At the sheet's resting height a rider sees the first few of these, which
 * with a location is "Nearby", nearest first; dragging it up is the whole
 * thing.
 */
@Composable
fun SpotsList(
    state: SpotsUiState,
    onOpenSpot: (String) -> Unit,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
) {
    LazyColumn(modifier.fillMaxSize()) {
        if (header != null) item(key = "area-prompt") { header() }
        if (state.searching) {
            section("Results", state.results, onOpenSpot)
            if (state.results.isEmpty() && !state.loading) {
                item {
                    EmptyLine("Nothing matched \"${state.query}\". Add it as a new spot?")
                }
            }
        } else {
            section("Matching", state.matches, onOpenSpot)
            if (state.filter.isActive && state.matches.isEmpty() && !state.loading) {
                item {
                    EmptyLine(
                        "Nothing in the directory matches those filters. " +
                            "Untick one, or add the spot yourself.",
                    )
                }
            }
            section("Nearby", state.nearby, onOpenSpot)
            section("Recent", state.recent, onOpenSpot)
            section("Flagged near you", state.flagged, onOpenSpot)
            if (!state.filter.isActive &&
                state.nearby.isEmpty() &&
                state.recent.isEmpty() &&
                state.flagged.isEmpty()
            ) {
                item {
                    EmptyLine(
                        if (state.total == 0) {
                            "The spot directory is still loading."
                        } else {
                            "${state.total} spots loaded. Search for a spot by name."
                        },
                    )
                }
            }
        }
    }
}

private fun LazyListScope.section(
    title: String,
    rows: List<SpotRowUi>,
    onOpenSpot: (String) -> Unit,
) {
    if (rows.isEmpty()) return
    item(key = "header-$title") {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        )
    }
    items(rows, key = { "$title-${it.spot.id}" }) { row ->
        SpotRow(row, onClick = { onOpenSpot(row.spot.id) })
        HorizontalDivider()
    }
}

@Composable
fun SpotRow(row: SpotRowUi, onClick: () -> Unit) {
    // §13: the badge belongs on a business listing, next to its name. A park
    // has no owner to badge; a shop or a builder that has claimed and chipped
    // in does.
    val supporters = rememberSupporters()
    val badge = row.ownerPubkeys.firstNotNullOfOrNull { supporters[it.lowercase()] }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.Place, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.spot.name, style = MaterialTheme.typography.titleSmall)
                SupporterBadge(badge)
            }
            // A shop row answers the two questions a shop is asked -- what do
            // you sell for, and what is your number -- rather than the town and
            // the distance a park row leads with.
            val isShop = row.spot.kind == SpotVocabulary.KIND_SHOP
            // A business with no premises has no distance to give, so the row
            // says so rather than leaving a gap where a rider expects one.
            val isBusiness = SpotBuilders.isBusiness(row.spot.kind)
            val named = isShop || isBusiness
            val subtitle = listOfNotNull(
                SpotVocabulary.label(row.spot.kind),
                row.town,
                if (isBusiness && row.spot.onlineOnly == true) "no fixed address" else formatDistance(row.distanceMetres),
                row.spot.sports.takeIf { it.isNotEmpty() }
                    ?.joinToString(if (named) ", " else " ") {
                        if (named) "${sportIcon(it)} ${SpotVocabulary.label(it)}" else sportIcon(it)
                    },
                row.spot.phone?.takeIf { isShop && it.isNotBlank() },
                "closed".takeIf { row.spot.status == "closed" },
            ).joinToString(" · ")
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (row.flagCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Flag,
                    contentDescription = "Flagged",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    row.flagCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
internal fun EmptyLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(24.dp),
    )
}
