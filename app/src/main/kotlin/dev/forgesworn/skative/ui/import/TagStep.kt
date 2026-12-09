@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.import

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.Difficulty
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.Trick
import dev.forgesworn.skative.ui.common.labelRes
import dev.forgesworn.skative.ui.spots.SpotPickerField

/**
 * The tagging step: trick, context, modifiers, outcome, spot and date. The
 * sport is whichever tab the rider came from, so it is never asked for.
 */
@Composable
internal fun TagStep(state: AddClipUiState, viewModel: AddClipViewModel) {
    var showAllContexts by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {

        OutlinedTextField(
            value = state.trickQuery,
            onValueChange = viewModel::onTrickQueryChanged,
            label = { Text(stringResource(R.string.trick)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        if (state.trick == null || state.trickQuery != state.trick.name) {
            TrickBrowser(state, viewModel)
        }

        state.trick?.let { trick ->
            Text(
                text = trick.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            SectionLabel(stringResource(R.string.context_label))
            val preferred = state.contexts.take(state.preferredContextCount)
            val rest = state.contexts.drop(state.preferredContextCount)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val shown = if (showAllContexts) state.contexts else preferred
                shown.forEach { context ->
                    FilterChip(
                        selected = state.contextId == context.id,
                        onClick = { viewModel.onContextSelected(context.id) },
                        label = { Text(context.name) },
                    )
                }
                if (rest.isNotEmpty() && !showAllContexts) {
                    AssistChip(
                        onClick = { showAllContexts = true },
                        label = { Text(stringResource(R.string.more_contexts, rest.size)) },
                    )
                }
            }

            SectionLabel(stringResource(R.string.modifiers_label))
            state.modifierGroups.forEach { (group, modifiers) ->
                Text(
                    text = group.name.lowercase().replaceFirstChar { it.uppercase() },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    modifiers.forEach { modifier ->
                        FilterChip(
                            selected = modifier.id in state.modifierIds,
                            onClick = { viewModel.onModifierToggled(modifier.id) },
                            label = { Text(modifier.name) },
                        )
                    }
                }
            }
        }

        SectionLabel(stringResource(R.string.outcome_label))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Outcome.entries.forEachIndexed { index, outcome ->
                SegmentedButton(
                    selected = state.outcome == outcome,
                    onClick = { viewModel.onOutcomeChanged(outcome) },
                    shape = SegmentedButtonDefaults.itemShape(index, Outcome.entries.size),
                ) {
                    Text(stringResource(outcome.labelRes()))
                }
            }
        }
        // §14 and §20a: a slam is not a failed clip, it is a clip -- and
        // "bail" and "fail" are the rider's own two words for not landing it.
        // Said here, at the moment they are deciding whether to keep it.
        Text(
            stringResource(R.string.bails_are_worth_keeping),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // §31: an optional note on the trick, beyond what the tags already say.
        SectionLabel(stringResource(R.string.note_label))
        OutlinedTextField(
            value = state.caption,
            onValueChange = viewModel::onCaptionChanged,
            placeholder = { Text(stringResource(R.string.note_hint)) },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )

        SpotPicker(state, viewModel)

        FilmedByPicker(state, viewModel)

        BrandPicker(state, viewModel)

        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                stringResource(R.string.performed_on, SessionGrouper.localDate(state.performedAt)),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = { showDatePicker = true }) { Text(stringResource(R.string.change)) }
        }

        // §25m: one row, and only for a take the app is still holding. The
        // rider's answer is remembered, so this is a thing they read once and
        // then stop seeing.
        if (state.takeInHand) {
            SectionLabel(stringResource(R.string.take_choice_label))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = !state.keepTakeInGallery,
                    onClick = { viewModel.onKeepTakeChanged(false) },
                    shape = SegmentedButtonDefaults.itemShape(0, TAKE_CHOICES),
                ) {
                    Text(stringResource(R.string.take_discard))
                }
                SegmentedButton(
                    selected = state.keepTakeInGallery,
                    onClick = { viewModel.onKeepTakeChanged(true) },
                    shape = SegmentedButtonDefaults.itemShape(1, TAKE_CHOICES),
                ) {
                    Text(stringResource(R.string.take_keep))
                }
            }
        }

        Button(
            onClick = viewModel::save,
            enabled = state.canSave && !state.saving,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.save_clip))
        }
        Spacer(Modifier.height(4.dp))
    }

    if (showDatePicker) {
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = state.performedAt)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let(viewModel::onPerformedAtChanged)
                        showDatePicker = false
                    },
                ) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text(stringResource(R.string.cancel)) }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }
}

/** Discard or keep: §25m's two answers, and the shapes of the row that asks. */
private const val TAKE_CHOICES = 2

/**
 * The trick field's results, in the two shapes the dogfood report needed:
 * "there are only twelve tricks" -- a `take(12)` chip row that could show a
 * fraction of the catalogue and no way to reach the rest of it.
 *
 * With a query typed, [state.trickResults] is already the ranked matches
 * (the view model raised `SEARCH_LIMIT` to cover a whole catalogue), shown
 * flat, most relevant first. With the query empty it is the whole catalogue,
 * easiest first, and this groups it by family instead: the rider's own
 * landed-or-attempted tricks first under "Yours" when there are any, then
 * every family as its own collapsible section, ordered easy-to-hard by the
 * family's own easiest trick. Both shapes are a bounded [LazyColumn] rather
 * than the [FlowRow] the rest of the step uses, because the step's screen is
 * already one long scroll (`AddClipScreen`) and an unbounded lazy list inside
 * that crashes -- this one caps its own height and scrolls internally.
 */
@Composable
private fun TrickBrowser(state: AddClipUiState, viewModel: AddClipViewModel) {
    if (state.trickQuery.isNotBlank()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
            if (state.trickResults.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.no_trick_matches),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            }
            items(state.trickResults, key = { it.id }) { trick ->
                TrickRow(trick = trick, onClick = { viewModel.onTrickSelected(trick) })
            }
        }
        return
    }

    var collapsedFamilies by remember { mutableStateOf(emptySet<String>()) }
    val yours = state.trickResults.filter { it.id in state.yourTrickIds }
    val families = state.trickResults
        .groupBy { it.family }
        .toList()
        .sortedBy { (_, tricks) -> tricks.minOf { it.difficulty } }

    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
        if (yours.isNotEmpty()) {
            item(key = "group-yours") {
                FamilyHeader(
                    title = stringResource(R.string.yours_group, yours.size),
                    collapsed = YOURS_GROUP_KEY in collapsedFamilies,
                    onToggle = { collapsedFamilies = collapsedFamilies.toggled(YOURS_GROUP_KEY) },
                )
            }
            if (YOURS_GROUP_KEY !in collapsedFamilies) {
                items(yours, key = { "yours-${it.id}" }) { trick ->
                    TrickRow(trick = trick, onClick = { viewModel.onTrickSelected(trick) })
                }
            }
        }
        families.forEach { (family, tricks) ->
            item(key = "group-$family") {
                FamilyHeader(
                    title = stringResource(
                        R.string.family_header,
                        family.replaceFirstChar { it.uppercase() },
                        tricks.size,
                    ),
                    collapsed = family in collapsedFamilies,
                    onToggle = { collapsedFamilies = collapsedFamilies.toggled(family) },
                )
            }
            if (family !in collapsedFamilies) {
                items(tricks, key = { it.id }) { trick ->
                    TrickRow(trick = trick, onClick = { viewModel.onTrickSelected(trick) })
                }
            }
        }
    }
}

/** Not a legal `family` string in the catalogue, so it cannot collide with one. */
private const val YOURS_GROUP_KEY = "\u0000yours"

private fun Set<String>.toggled(value: String): Set<String> = if (value in this) this - value else this + value

/** One family section's header: name, count, and whether it is expanded. */
@Composable
private fun FamilyHeader(title: String, collapsed: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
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

/** One trick in the browse or search list: its name, and a star read of its difficulty. */
@Composable
internal fun TrickRow(trick: Trick, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = trick.name,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = Difficulty.marks(trick.difficulty),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The spot field, which is [dev.forgesworn.skative.ui.spots.SpotPickerField]
 * (decisions-v0.2 §12).
 *
 * No "none" chip: this screen starts with an empty field, so clearing it is
 * emptying the text. The clip sheet's edit, where a clip already has a spot,
 * is the one that needs an answer for taking it off again.
 */
@Composable
private fun SpotPicker(state: AddClipUiState, viewModel: AddClipViewModel) {
    SpotPickerField(
        name = state.spotName,
        pickedId = state.spotId,
        suggestions = state.spotSuggestions,
        hasLocation = state.spotHasLocation,
        onNameChanged = viewModel::onSpotNameChanged,
        onPicked = viewModel::onSpotPicked,
        onKeepAsNew = viewModel::onKeepSpotAsNew,
        onLocationPermission = viewModel::onSpotLocationPermission,
    )
}

/**
 * The brands field: whose board, whose wheels (decisions-v0.2 §17).
 *
 * Optional, and last of the tag step's fields, because it is the only one
 * nobody has to answer -- a clip with no brand on it is the normal case.
 *
 * It works like the spot field above it and for the same reason: pick from the
 * directory where there is a listing, type where there is not. A typed name
 * mints an unclaimed brand listing whose id is a slug of the name, so two
 * riders who type the same thing land on the same page rather than on two half
 * pages.
 *
 * What this is not is "rides for". A tag is the rider saying whose board is in
 * the clip, which nobody has to corroborate; riding for a brand needs the
 * brand's own word, and the two are drawn differently everywhere they meet.
 */
@Composable
private fun BrandPicker(state: AddClipUiState, viewModel: AddClipViewModel) {
    SectionLabel(stringResource(R.string.brands_label))

    if (state.taggedBrands.isNotEmpty() || state.brandIds.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            state.taggedBrands.forEach { brand ->
                InputChip(
                    selected = true,
                    onClick = { viewModel.removeBrand(brand.id) },
                    label = { Text(brand.name) },
                    trailingIcon = { Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.remove)) },
                )
            }
        }
    }

    OutlinedTextField(
        value = state.brandQuery,
        onValueChange = viewModel::onBrandQuery,
        label = { Text(stringResource(R.string.brands_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        state.brandSuggestions.forEach { brand ->
            AssistChip(onClick = { viewModel.addBrand(brand.id) }, label = { Text(brand.name) })
        }
        if (state.canAddTypedBrand) {
            AssistChip(
                onClick = viewModel::addTypedBrand,
                leadingIcon = { Icon(Icons.Filled.Add, contentDescription = null) },
                label = { Text(stringResource(R.string.add_brand_named, state.brandQuery.trim())) },
            )
        }
    }
}

/**
 * Who held the camera (GOAL Phase 1's optional "filmed by").
 *
 * One row of the rider's friends and a "Nobody" chip, and nothing at all when
 * this device knows no friends yet -- an empty picker is a question with no
 * answers. Tapping the friend who is already credited clears the credit.
 *
 * It writes a name onto the claim and does nothing else: no vouch is queued,
 * nothing is offered and nothing is published. §15's automatic
 * witnessed-in-person vouch belongs to a train, where the app watched the
 * filmer tag the run; this is one rider's word about somebody who is not here.
 */
@Composable
private fun FilmedByPicker(state: AddClipUiState, viewModel: AddClipViewModel) {
    if (state.friends.isEmpty()) return

    SectionLabel(stringResource(R.string.filmed_by_label))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = state.filmedByPubkey == null,
            onClick = { viewModel.onFilmedByChosen(null) },
            label = { Text(stringResource(R.string.filmed_by_nobody)) },
        )
        state.friends.forEach { friend ->
            FilterChip(
                selected = state.filmedByPubkey == friend.pubkey,
                onClick = { viewModel.onFilmedByChosen(friend.pubkey) },
                label = { Text(friend.displayName) },
            )
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 4.dp),
    )
}
