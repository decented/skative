@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)

package dev.forgesworn.skative.ui.timeline

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.SportsScore
import androidx.compose.material.icons.filled.Stars
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.MilestoneKind
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipCardWidth
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.common.SportLabel
import dev.forgesworn.skative.ui.player.DeckKind
import dev.forgesworn.skative.ui.player.PlayerDeck
import dev.forgesworn.skative.ui.player.PlayerReturn
import java.io.File

/** The cross-sport progression history (spec §18). */
@Composable
fun TimelineScreen(
    enabledSports: List<Sport>,
    onOpenDeck: (PlayerDeck) -> Unit,
    onOpenLine: (String) -> Unit = {},
    /** The gear at the right end of the header (navigation overhaul §5, decisions §55). */
    onOpenSettings: () -> Unit = {},
    /** Where a Timeline player was left: the session row to scroll back to, at the clip it was left on (§5). */
    returnedTo: PlayerReturn? = null,
    onReturnHandled: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: TimelineViewModel = viewModel(
        key = "timeline-${enabledSports.joinToString(",") { it.id }}",
        factory = TimelineViewModel.factory(application, enabledSports),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Timeline") },
                actions = { dev.forgesworn.skative.ui.common.SettingsGear(onOpenSettings) },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // A FlowRow, not a Row: four sport chips plus Bails do not fit on
            // one line of a phone, and a Row squeezes the last one into a
            // column of single letters rather than wrapping it.
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (enabledSports.size > 1) {
                    FilterChip(
                        selected = state.selectedSport == null,
                        onClick = { viewModel.selectSport(null) },
                        label = { Text(stringResource(R.string.all_sports)) },
                    )
                    enabledSports.forEach { sport ->
                        FilterChip(
                            selected = state.selectedSport == sport,
                            onClick = { viewModel.selectSport(sport) },
                            label = { SportLabel(sport) },
                        )
                    }
                }
                // §14's Bails filter. Beside the sports rather than instead of
                // them: a rider looking for their slams may still want only one
                // sport's worth.
                FilterChip(
                    selected = state.bailsOnly,
                    onClick = { viewModel.showBailsOnly(!state.bailsOnly) },
                    label = { Text(stringResource(R.string.section_bails)) },
                )
            }

            if (state.isEmpty) {
                EmptyTimeline()
                return@Scaffold
            }

            // The rows the player pages are these session rows, under these filters.
            val scopeKey = TimelineShelves.Scope(enabledSports, state.selectedSport, state.bailsOnly).key()
            val listState = rememberLazyListState()
            val focus = returnedTo?.takeIf { back ->
                back.origin == DeckKind.TIMELINE && state.groups.any { group -> group.entries.any { it.shelfId == back.shelfId } }
            }
            LaunchedEffect(focus) {
                if (focus == null) return@LaunchedEffect
                // Back from the player: bring the session row into view, the row itself scrolls to the clip.
                var index = 0
                var target: Int? = null
                state.groups.forEach { group ->
                    index += 1
                    group.entries.forEach { entry ->
                        if (entry.shelfId == focus.shelfId) target = index
                        index += 1
                    }
                }
                val at = target ?: return@LaunchedEffect
                if (listState.layoutInfo.visibleItemsInfo.none { it.key == sessionKey(focus.shelfId) }) {
                    listState.scrollToItem(at)
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
            ) {
                state.groups.forEach { group ->
                    item(key = "header-${group.label}") {
                        Text(
                            text = group.label,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp),
                        )
                    }
                    // An entry has no id of its own -- it is a day's worth of
                    // claims, or a milestone worked out on the way past -- so
                    // its position in its group is what makes it itself. The
                    // fields that are in the key are separated: glued together,
                    // an `at` of 100 with a title of "0x" and an `at` of 1000
                    // with a title of "x" are the same string.
                    itemsIndexed(
                        group.entries,
                        key = { index, entry ->
                            entry.shelfId?.let(::sessionKey) ?: listOf(
                                group.label,
                                index,
                                entry.sport?.id ?: "rider",
                                entry.kind.name,
                                entry.at,
                            ).joinToString("|")
                        },
                    ) { _, entry ->
                        when (entry.kind) {
                            TimelineKind.SESSION -> SessionRow(
                                entry = entry,
                                scopeKey = scopeKey,
                                focusClipId = focus?.takeIf { it.shelfId == entry.shelfId }?.clipId,
                                onFocused = onReturnHandled,
                                onOpenDeck = onOpenDeck,
                            )
                            TimelineKind.LINE -> LineRow(entry, onOpenLine)
                            TimelineKind.MILESTONE -> MilestoneRow(entry)
                        }
                    }
                }
            }
        }
    }
}

/** What a lazy list keys a session row by: the id of the player row it is. */
private fun sessionKey(shelfId: String) = "session-$shelfId"

/**
 * One session: its heading, who was there, and its clips as a row of compact
 * cards (navigation overhaul §3). The player pages the same row under the same
 * heading. [focusClipId], on the way back from the player, scrolls the row to
 * the clip the rider left it on, if that card is not already in view.
 */
@Composable
private fun SessionRow(
    entry: TimelineEntryUi,
    scopeKey: String,
    focusClipId: String?,
    onFocused: () -> Unit,
    onOpenDeck: (PlayerDeck) -> Unit,
) {
    val rowState = rememberLazyListState()
    LaunchedEffect(focusClipId) {
        if (focusClipId == null) return@LaunchedEffect
        val index = entry.stickers.indexOfFirst { it.claimId == focusClipId }
        if (index >= 0 && rowState.layoutInfo.visibleItemsInfo.none { it.key == focusClipId }) {
            rowState.scrollToItem(index)
        }
        onFocused()
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            // A session can hold two sports' clips, so it wears the emoji of
            // each sport it actually contains rather than one it was filed under.
            text = entry.heading.ifBlank { sessionSports(entry) + entry.title.ifBlank { "Session" } },
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
        )
        // §5, review round 6 gap survey item 9: who a QR scan marked
        // present at this same session.
        entry.attendeeLine?.let { line ->
            Text(
                line,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
            )
        }
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
        ) {
            items(entry.stickers, key = { it.claimId }) { sticker ->
                ClipCard(
                    title = sticker.trickName,
                    width = ClipCardWidth.COMPACT,
                    // §20b: a Timeline row is a session, and the player pages
                    // the Timeline's session rows from this one.
                    onClick = {
                        entry.shelfId?.let { onOpenDeck(PlayerDeck.timeline(scopeKey, it, sticker.claimId)) }
                    },
                    badge = { OutcomeBadge(sticker.outcome) },
                ) {
                    // The caption names it: described again, TalkBack said it twice.
                    ClipPicture(File(sticker.stickerPath), null)
                }
            }
        }
    }
}

/** A line (§25o): one row, "Line · 3 tricks", whose tap opens the whole take. */
@Composable
private fun LineRow(entry: TimelineEntryUi, onOpenLine: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.lineId != null) { entry.lineId?.let(onOpenLine) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            text = sessionSports(entry) + entry.title,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entry.stickers, key = { it.claimId }) { sticker ->
                AsyncImage(
                    model = File(sticker.stickerPath),
                    contentDescription = sticker.trickName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.width(84.dp).aspectRatio(1f).clip(RoundedCornerShape(10.dp)),
                )
            }
        }
    }
}

/** The emoji of every sport the session's stickers came from, in chip order. */
private fun sessionSports(entry: TimelineEntryUi): String = entry.stickers
    .map { it.sport }
    .distinct()
    .sortedBy { it.ordinal }
    .joinToString("") { "${it.emoji} " }

@Composable
private fun MilestoneRow(entry: TimelineEntryUi) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primaryContainer) {
                Icon(
                    imageVector = iconFor(entry.milestoneKind),
                    contentDescription = null,
                    modifier = Modifier.padding(8.dp).size(20.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Column(Modifier.padding(start = 12.dp)) {
                Text(entry.title, style = MaterialTheme.typography.bodyLarge)
                entry.sport?.let { sport ->
                    Text(
                        "${sport.emoji} ${sport.displayName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

private fun iconFor(kind: MilestoneKind?): ImageVector = when (kind) {
    MilestoneKind.FIRST_CLIP_EVER -> Icons.Filled.Stars
    MilestoneKind.FIRST_LANDED -> Icons.Filled.Verified
    MilestoneKind.FIRST_ON_NEW_CONTEXT -> Icons.Filled.Explore
    MilestoneKind.IN_THE_BAG -> Icons.Filled.EmojiEvents
    MilestoneKind.NEW_SPOT -> Icons.Filled.Place
    MilestoneKind.FIRST_ON_RECORD -> Icons.Filled.SportsScore
    MilestoneKind.SESSION, null -> Icons.Filled.Timeline
}

@Composable
private fun EmptyTimeline() {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = Icons.Filled.Timeline,
            contentDescription = null,
            modifier = Modifier.padding(bottom = 16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.timeline_empty),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
    }
}
