@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.friends

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSearch
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.import.TrickRow

/**
 * "Suggest a trick": a sport, a trick found in the catalogue, where, any
 * add-ons, and a short note (§36b). Sending is refused, and says why, at the
 * limit; the repository enforces it again, in case two taps race.
 */
@Composable
internal fun SuggestSheet(
    friendName: String,
    enabledSports: List<Sport>,
    waiting: Int,
    onSend: (SuggestDraft) -> Unit,
    onDismiss: () -> Unit,
) {
    val application = LocalContext.current.applicationContext as Application
    val container = remember { SkativeContainer.get(application) }
    var draft by remember { mutableStateOf(SuggestDraft(enabledSports.firstOrNull() ?: Sport.entries.first())) }
    var showAllContexts by remember { mutableStateOf(false) }
    val catalogue: Catalogue? by produceState<Catalogue?>(initialValue = null, draft.sport) {
        value = null
        value = container.catalogue.catalogue(draft.sport)
    }
    val gate = draft.gate(waiting)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.suggest_title, friendName), style = MaterialTheme.typography.titleLarge)

            if (enabledSports.size > 1) {
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    enabledSports.forEachIndexed { index, sport ->
                        SegmentedButton(
                            selected = draft.sport == sport,
                            onClick = { draft = draft.withSport(sport); showAllContexts = false },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = enabledSports.size),
                        ) { Text("${sport.emoji} ${sport.displayName}") }
                    }
                }
            }

            val loaded = catalogue
            val chosen = draft.trickId?.let { loaded?.trick(it) }
            OutlinedTextField(
                value = draft.query,
                onValueChange = { draft = draft.withQuery(it, chosen?.name) },
                label = { Text(stringResource(R.string.suggest_trick_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (loaded != null && chosen == null) {
                CatalogueSearch.tricks(loaded, draft.query, limit = RESULT_LIMIT).forEach { trick ->
                    TrickRow(trick) { draft = draft.withTrick(trick, loaded); showAllContexts = false }
                }
            }

            if (loaded != null && chosen != null) {
                Text(stringResource(R.string.suggest_context_label), style = MaterialTheme.typography.titleSmall)
                val own = chosen.contexts.mapNotNull { loaded.context(it) }
                val rest = loaded.contexts.filter { context -> own.none { it.id == context.id } }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (if (showAllContexts || own.isEmpty()) own + rest else own).forEach { context ->
                        FilterChip(
                            selected = draft.contextId == context.id,
                            onClick = { draft = draft.withContext(context.id) },
                            label = { Text(context.name) },
                        )
                    }
                    if (rest.isNotEmpty() && own.isNotEmpty() && !showAllContexts) {
                        AssistChip(
                            onClick = { showAllContexts = true },
                            label = { Text(stringResource(R.string.suggest_more_contexts, rest.size)) },
                        )
                    }
                }

                Text(stringResource(R.string.suggest_modifiers_label), style = MaterialTheme.typography.titleSmall)
                CatalogueSearch.modifiersByGroup(loaded).forEach { (group, modifiers) ->
                    Text(
                        group.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        modifiers.forEach { modifier ->
                            FilterChip(
                                selected = modifier.id in draft.modifierIds,
                                onClick = { draft = draft.withModifierToggled(modifier.id) },
                                label = { Text(modifier.name) },
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = draft.note,
                onValueChange = { draft = draft.withNote(it) },
                label = { Text(stringResource(R.string.suggest_note_label)) },
                supportingText = { Text(stringResource(R.string.suggest_note_left, draft.noteLeft)) },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )

            when (gate) {
                is SendGate.AtLimit -> {
                    Text(
                        stringResource(R.string.suggest_limit, gate.waiting, friendName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        stringResource(R.string.suggest_limit_hint, friendName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SendGate.NeedsTrick -> Text(
                    stringResource(R.string.suggest_pick_a_trick),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SendGate.Ready -> Unit
            }
            Button(
                onClick = { onSend(draft) },
                enabled = gate == SendGate.Ready,
                modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            ) { Text(stringResource(R.string.suggest_send)) }
        }
    }
}

private const val RESULT_LIMIT = 8
