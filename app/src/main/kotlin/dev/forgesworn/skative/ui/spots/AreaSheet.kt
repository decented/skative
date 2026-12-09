@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.forgesworn.skative.ui.spots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedAssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.core.DirectoryPrecision
import dev.forgesworn.skative.core.Town

/**
 * The "Your area" sheet (§46): where the directory centres, by town or by how
 * precise a cell of the map the rider is happy to say.
 *
 * Follows [SpotFilterSheet]'s pattern: a scrolling column in a modal sheet,
 * driven by the view model's state. Everything it offers is about this phone;
 * the one line under the slider says what a relay is, and is not, told.
 */
@Composable
internal fun AreaSheet(
    state: SpotsUiState,
    viewModel: SpotsViewModel,
    onUseMyLocation: () -> Unit,
    onDone: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    var found by remember { mutableStateOf(emptyList<Town>()) }
    var explaining by remember { mutableStateOf(false) }
    LaunchedEffect(typed) { found = viewModel.searchTowns(typed) }

    val stops = DirectoryPrecision.stops(state.loggedIn)
    val area = state.area
    val current = area?.precision ?: DirectoryPrecision.DEFAULT
    val index = stops.indexOfFirst { it.precision == current }.coerceAtLeast(0)

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Your area", style = MaterialTheme.typography.titleMedium)
        Text(
            area?.describe() ?: "No area set. The map shows all of Great Britain.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            value = typed,
            onValueChange = { typed = it },
            label = { Text("Town or city") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = {
                if (typed.isNotEmpty()) {
                    IconButton(onClick = { typed = "" }) {
                        Icon(Icons.Filled.Close, contentDescription = "Clear the search")
                    }
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        found.forEach { town ->
            ListItem(
                headlineContent = { Text(town.name) },
                supportingContent = { Text(if (town.kind == "city") "City" else "Town") },
                modifier = Modifier.clickable {
                    viewModel.chooseTown(town)
                    onDone()
                },
            )
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AssistChip(
                onClick = onUseMyLocation,
                leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                label = { Text("Use my location") },
            )
            if (state.locating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        if (state.locationRefused) {
            Text(
                "No location, no problem. Choose a town instead.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text("How precise", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
        Slider(
            value = index.toFloat(),
            onValueChange = { raw ->
                val picked = stops[Math.round(raw).coerceIn(0, stops.lastIndex)].precision
                // A finer stop than the area knows is shown but does not take.
                if (picked != current && picked <= state.finestPrecision) viewModel.setAreaPrecision(picked)
            },
            valueRange = 0f..stops.lastIndex.toFloat(),
            steps = (stops.size - 2).coerceAtLeast(0),
            enabled = area != null,
        )
        Row(Modifier.fillMaxWidth()) {
            stops.forEach { stop ->
                val reachable = stop.precision <= state.finestPrecision
                Column(
                    Modifier.weight(1f).alpha(if (reachable) 1f else 0.4f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        stop.name,
                        style = MaterialTheme.typography.labelMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stop.size,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        if (area != null && stops.any { it.precision > state.finestPrecision }) {
            Text(
                "Use my location to go finer",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            "This stays on your phone. Skative asks relays for the area around it, never your spot.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!state.loggedIn) {
            Text(
                "Log in with My Signet to go finer than City.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // The only place the word is used (brand §24: nothing technical up front).
        Row(
            Modifier.fillMaxWidth().clickable { explaining = !explaining }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("What is this?", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Icon(
                if (explaining) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (explaining) "Hide" else "Show",
            )
        }
        if (explaining) {
            Text(
                "Skative describes an area as a geohash: a short code for a square of the map. " +
                    "The longer the code, the smaller the square. " +
                    DirectoryPrecision.STOPS.joinToString(" ") {
                        "${it.name} is ${it.precision} characters, ${it.size}."
                    } +
                    " Only the first four characters ever go to a relay, so District and Neighbourhood " +
                    "sharpen what this phone sorts and shows, and tell nobody more.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (area != null) {
            TextButton(
                onClick = {
                    viewModel.clearArea()
                    onDone()
                },
            ) { Text("Clear") }
        }
    }
}

/** "Near Sheffield · City" under the search bar, once an area is set; tapping it opens the sheet. */
@Composable
internal fun AreaChip(label: String, onClick: () -> Unit) {
    Row(Modifier.padding(horizontal = 12.dp)) {
        ElevatedAssistChip(
            onClick = onClick,
            leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
            label = { Text(label) },
        )
    }
}
