@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.tricks

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Difficulty
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickListFilter
import dev.forgesworn.skative.core.TrickStatus
import dev.forgesworn.skative.core.TrickStatusRow
import dev.forgesworn.skative.share.rememberBagShare
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.common.SportLabel
import dev.forgesworn.skative.ui.home.StateBadge

/** Every trick of a sport and where the rider is at on it (§41). Tapping one opens its page. */
@Composable
fun TricksScreen(
    sport: Sport,
    enabledSports: List<Sport>,
    onBack: () -> Unit,
    onOpenTrick: (Sport, String) -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: TricksViewModel = viewModel(factory = TricksViewModel.factory(application, sport))
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Folded families are the rider's to keep while they scroll; a sport or a
    // filter change starts them open again.
    val bagShare = rememberBagShare()
    var collapsed by remember(state.sport, state.filter) { mutableStateOf(emptySet<String>()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tricks_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                actions = {
                    // §25f: the paper bag is this same list, for the sport on screen.
                    IconButton(onClick = { bagShare.printBag(state.sport) }, enabled = !bagShare.busy) {
                        Icon(Icons.Filled.Print, contentDescription = stringResource(R.string.bag_print))
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (enabledSports.size > 1) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    enabledSports.forEach { each ->
                        FilterChip(
                            selected = state.sport == each,
                            onClick = { viewModel.selectSport(each) },
                            label = { SportLabel(each) },
                        )
                    }
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TrickListFilter.entries.forEach { each ->
                    FilterChip(
                        selected = state.filter == each,
                        onClick = { viewModel.selectFilter(each) },
                        label = { Text(stringResource(each.labelRes())) },
                    )
                }
            }

            if (!state.loading && state.groups.isEmpty()) {
                Text(
                    text = stringResource(R.string.tricks_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
                return@Column
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                state.groups.forEach { group ->
                    item(key = "group-${group.familyId}") {
                        FamilyHeader(
                            title = stringResource(R.string.family_header, group.name, group.rows.size),
                            collapsed = group.familyId in collapsed,
                            onToggle = {
                                collapsed = if (group.familyId in collapsed) collapsed - group.familyId else collapsed + group.familyId
                            },
                        )
                    }
                    if (group.familyId !in collapsed) {
                        items(group.rows, key = { "trick-${it.trickId}" }) { row ->
                            TrickStatusRowItem(row, onClick = { onOpenTrick(state.sport, row.trickId) })
                        }
                    }
                }
            }
        }
    }
}

private fun TrickListFilter.labelRes(): Int = when (this) {
    TrickListFilter.ALL -> R.string.tricks_filter_all
    TrickListFilter.WORKING_ON -> R.string.tricks_filter_working_on
    TrickListFilter.NOT_TRIED -> R.string.tricks_filter_not_tried
    TrickListFilter.LANDED -> R.string.tricks_filter_landed
    TrickListFilter.IN_THE_BAG -> R.string.tricks_filter_in_the_bag
}

@Composable
private fun FamilyHeader(title: String, collapsed: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = if (collapsed) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
            contentDescription = null,
        )
    }
}

@Composable
private fun TrickStatusRowItem(row: TrickStatusRow, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = row.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
                Text(
                    text = Difficulty.marks(row.difficulty),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val obstacles = TricksRowText.obstacleCount(row)
            if (obstacles != null) {
                Text(
                    text = pluralStringResource(R.plurals.tricks_on_obstacles, obstacles, obstacles),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (TricksRowText.showWorkingOn(row)) {
            Text(
                text = stringResource(R.string.tricks_working_on_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.padding(end = 8.dp),
            )
        }
        StatusBadge(row.status)
    }
}

/** In the bag and Landed wear the Bag's own badges, the attempts the outcome badges, and not tried is just muted text. */
@Composable
private fun StatusBadge(status: TrickStatus) {
    when (status) {
        TrickStatus.IN_THE_BAG -> StateBadge(ProgressionState.IN_THE_BAG)
        TrickStatus.LANDED -> StateBadge(ProgressionState.LANDED)
        TrickStatus.SKETCHY -> OutcomeBadge(Outcome.SKETCHY)
        TrickStatus.FAIL -> OutcomeBadge(Outcome.FAIL)
        TrickStatus.BAIL -> OutcomeBadge(Outcome.BAIL)
        TrickStatus.NOT_TRIED -> Text(
            text = stringResource(R.string.tricks_not_tried),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
