@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.trick

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.ui.common.ClipCard
import dev.forgesworn.skative.ui.common.ClipCardWidth
import dev.forgesworn.skative.ui.common.ClipPicture
import dev.forgesworn.skative.ui.common.OutcomeBadge
import dev.forgesworn.skative.ui.home.StateBadge
import dev.forgesworn.skative.ui.player.PlayerDeck
import java.io.File

/** The trick discovery screen (spec §35): route `trick/{sport}/{trickId}`. */
@Composable
fun TrickScreen(
    sport: Sport,
    trickId: String,
    onBack: () -> Unit,
    /** §20b, navigation overhaul §3: a variant, a clip in its row or in the history opens the player on the page's rows. */
    onOpenDeck: (PlayerDeck) -> Unit,
    onOpenTrick: (String) -> Unit,
    /**
     * Opens import/tagging with this trick pre-filled (§35 review): a
     * specific context from a "next variant" chip, or `null` from the
     * general "add a clip of this" action, which leaves the tag step to its
     * own default context for the trick.
     */
    onAddClip: (contextId: String?) -> Unit,
    /** §21f: a coach's listing is a spot, so "Get coached" opens the spot detail. */
    onOpenSpot: (String) -> Unit = {},
    /** §29a: "Upload a video" in the Tutorials section opens the upload flow for this trick. */
    onUploadTutorial: () -> Unit = {},
) {
    val application = LocalContext.current.applicationContext as Application
    val viewModel: TrickViewModel = viewModel(
        key = "trick-${sport.id}-$trickId",
        factory = TrickViewModel.factory(application, sport, trickId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val tutorials by viewModel.tutorials.collectAsStateWithLifecycle()
    val loggedIn by viewModel.loggedIn.collectAsStateWithLifecycle()
    val openTutorial = LocalOpenTutorial.current
    val openUploadedTutorial = LocalOpenUploadedTutorial.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.name.ifBlank { trickId }) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        if (state.loading) return@Scaffold
        if (!state.found) {
            Text(
                text = trickId,
                modifier = Modifier.padding(padding).padding(16.dp),
            )
            return@Scaffold
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            if (state.aliases.isNotEmpty()) {
                Text(
                    text = "aka ${state.aliases.joinToString(", ")}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val difficultyLabel = state.difficultyLabel
            val difficultySpoken = state.difficultyDescription
            if (difficultyLabel != null && difficultySpoken != null) {
                Text(
                    text = difficultyLabel,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .semantics { contentDescription = difficultySpoken },
                )
            }
            if (state.description.isNotBlank()) {
                Text(
                    text = state.description,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.working_on_this), style = MaterialTheme.typography.titleSmall)
                Switch(checked = state.workingOnThis, onCheckedChange = { viewModel.toggleWorkingOnThis() })
            }

            // §21f. Only for a trick the rider is working on, and only when a
            // coach's own listing covers a park they have actually landed
            // something at -- which is what makes it an answer rather than an
            // advert. The list is not ranked and nothing is recommended: it is
            // who is nearby, in name order, and their listing says the rest.
            if (state.coaches.isNotEmpty()) {
                SectionTitle(stringResource(R.string.get_coached))
                state.coaches.forEach { coach ->
                    ListItem(
                        modifier = Modifier.clickable { onOpenSpot(coach.spotId) },
                        headlineContent = { Text(coach.name) },
                        supportingContent = {
                            Text(listOfNotNull("Covers ${coach.at}", coach.formats).joinToString(" · "))
                        },
                    )
                }
            }

            SectionTitle(stringResource(R.string.your_variants))
            if (state.yourVariants.isEmpty()) {
                Text(
                    text = stringResource(R.string.no_variants_yet),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // The rows come from the one function the player pages them
                // with ([TrickShelves]): a variant's row is a header and its
                // clips, newest first; a tap on either opens the player there.
                val variantsByRow = state.yourVariants.associateBy { it.rowId }
                state.shelves.filter { it.id != TrickShelves.HISTORY }.forEach { shelf ->
                    val variant = variantsByRow[shelf.id] ?: return@forEach
                    ListItem(
                        modifier = Modifier.clickable {
                            onOpenDeck(PlayerDeck.trick(sport, trickId, shelf.id, variant.mostRecentClaimId))
                        },
                        headlineContent = { Text(shelf.title) },
                        supportingContent = { Text(pluralClipsLabel(variant.clipCount)) },
                        trailingContent = { StateBadge(state = variant.state) },
                    )
                    TrickClipRow(
                        clips = shelf.items.mapNotNull { state.clips[it] },
                        showContext = false,
                        onOpen = { claimId -> onOpenDeck(PlayerDeck.trick(sport, trickId, shelf.id, claimId)) },
                    )
                }
            }

            if (state.nextVariants.isNotEmpty()) {
                SectionTitle(stringResource(R.string.realistic_next_variants))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.nextVariants.forEach { next ->
                        // §35 review: used to do nothing. Straight into the
                        // tag step with this trick and this specific context
                        // already chosen, so the rider can go film it.
                        AssistChip(
                            onClick = { onAddClip(next.contextId) },
                            label = { Text(next.contextName) },
                        )
                    }
                }
            }

            // §35 review: a way to log a clip of this trick that isn't tied
            // to the "working on this" goal or to any one next variant.
            AssistChip(
                onClick = { onAddClip(null) },
                leadingIcon = { Icon(Icons.Filled.Videocam, contentDescription = null) },
                label = { Text(stringResource(R.string.add_clip_of_this)) },
                modifier = Modifier.padding(top = 12.dp),
            )

            // §41, §32: the rider's own saved YouTube links, then friends'.
            if (loggedIn) TutorialsSection(
                state = tutorials,
                onOpen = openTutorial,
                onOpenUpload = openUploadedTutorial,
                onUpload = onUploadTutorial,
                onSave = { link, title, contextId, modifierIds, share ->
                    viewModel.saveTutorial(link, title, contextId, modifierIds, share)
                },
                onEdit = viewModel::editTutorial,
                onDelete = viewModel::deleteTutorial,
                fetchTitle = viewModel::fetchTutorialTitle,
            )

            if (state.relatedTricks.isNotEmpty()) {
                SectionTitle(stringResource(R.string.related_tricks))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.relatedTricks.forEach { related ->
                        AssistChip(onClick = { onOpenTrick(related.trickId) }, label = { Text(related.name) })
                    }
                }
            }

            if (state.prerequisites.isNotEmpty()) {
                SectionTitle(stringResource(R.string.prerequisites))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.prerequisites.forEach { prerequisite ->
                        AssistChip(onClick = { onOpenTrick(prerequisite.trickId) }, label = { Text(prerequisite.name) })
                    }
                }
            }

            state.shelves.firstOrNull { it.id == TrickShelves.HISTORY }?.let { history ->
                SectionTitle(history.title)
                TrickClipRow(
                    clips = history.items.mapNotNull { state.clips[it] },
                    showContext = true,
                    onOpen = { claimId -> onOpenDeck(PlayerDeck.trick(sport, trickId, history.id, claimId)) },
                )
            }
        }
    }
}

/** A row of the trick page: its clips as compact cards, in the order the player pages them. */
@Composable
private fun TrickClipRow(clips: List<TrickClipUi>, showContext: Boolean, onOpen: (String) -> Unit) {
    val dates = remember { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM) }
    LazyRow(
        modifier = Modifier.padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(clips, key = { it.claimId }) { clip ->
            ClipCard(
                title = dates.format(java.util.Date(clip.performedAt)),
                subtitle = clip.contextName.takeIf { showContext },
                width = ClipCardWidth.COMPACT,
                onClick = { onOpen(clip.claimId) },
                badge = { OutcomeBadge(clip.outcome) },
            ) {
                // Described only where the caption does not already say the place.
                ClipPicture(File(clip.stickerPath), clip.contextName.takeUnless { showContext })
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
}

private fun pluralClipsLabel(count: Int): String = if (count == 1) "1 clip" else "$count clips"
