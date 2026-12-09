@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.events

import android.app.Application
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.ui.spots.SpotPickerField
import dev.forgesworn.skative.ui.spots.sportIcon
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * Announcing an event (decisions-v0.2 §13).
 *
 * Available to anybody, from any spot: a rider who runs the Saturday scooter
 * session should not have to wait for the park to claim its listing. What a
 * verified owner gets is the "Official" mark, and the form says so rather than
 * offering it as a tick box -- it is computed from the ownership claims, so
 * nobody can award it to themselves.
 */
@Composable
fun AddEventScreen(
    spotId: String?,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
    /** Set to edit the rider's own event at this address instead of announcing a new one. */
    editAddress: String? = null,
) {
    val application = androidx.compose.ui.platform.LocalContext.current.applicationContext as Application
    val viewModel: AddEventViewModel = viewModel(
        // Its own key: an edit must not be handed the view model of a new
        // event that is half typed, nor the other way round.
        key = if (editAddress != null) "edit-event-$editAddress" else "add-event-${spotId.orEmpty()}",
        factory = AddEventViewModel.factory(application, spotId, editAddress),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? -> uri?.let(viewModel::onImagePicked) }

    var showDatePicker by remember { mutableStateOf<DateField?>(null) }
    var showTimePicker by remember { mutableStateOf<TimeField?>(null) }

    LaunchedEffect(state.savedAddress) {
        state.savedAddress?.let(onSaved)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (editAddress != null) "Edit event" else "Add an event") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        // An edit opens once the event has been read; if it is not the
        // rider's to edit, the form never appears.
        if (editAddress != null && !state.isEditing) {
            Text(
                state.error ?: "Loading…",
                modifier = Modifier.padding(padding).padding(24.dp),
            )
            return@Scaffold
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // §18f door 1: paste the event's own page and let the form fill
            // itself in. Only on the tap, never on paste, and it fills what is
            // empty -- the rider checks the result and saves as usual.
            OutlinedTextField(
                value = state.pasteLink,
                onValueChange = viewModel::onPasteLink,
                label = { Text(stringResource(R.string.event_paste_label)) },
                supportingText = { Text(stringResource(R.string.event_paste_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = viewModel::fillFromLink,
                    enabled = state.pasteLink.isNotBlank() && !state.pasteBusy,
                ) {
                    Text(stringResource(R.string.event_paste_button))
                }
                if (state.pasteBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.event_paste_working), style = MaterialTheme.typography.bodySmall)
                }
            }
            state.pasteResult?.let { result ->
                Text(
                    stringResource(
                        when (result) {
                            PasteResult.FILLED -> R.string.event_paste_filled
                            PasteResult.TITLE_ONLY -> R.string.event_paste_title_only
                            PasteResult.TITLE_AND_DESCRIPTION_ONLY -> R.string.event_paste_title_description_only
                            PasteResult.FAILED -> R.string.event_paste_failed
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (result == PasteResult.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            state.spot?.let { spot ->
                Text("At ${spot.name}", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (state.official) {
                        "You are the verified owner here, so this will show as Official."
                    } else {
                        "Anyone can put an event on. An event from the verified owner is marked Official."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Where it is (§18d's gap). Only asked when the screen that opened
            // this form did not already answer it: an event announced from the
            // Events tab carried no spot, so it had no cell and never reached
            // the map -- in the diary on its proper day, and nowhere else.
            if (!state.spotPreselected) {
                Text("Where is it?", style = MaterialTheme.typography.titleSmall)
                SpotPickerField(
                    name = state.spotQuery,
                    pickedId = state.spot?.id,
                    suggestions = state.spotSuggestions,
                    hasLocation = state.spotHasLocation,
                    onNameChanged = viewModel::onSpotQuery,
                    onPicked = viewModel::onSpotPicked,
                    // A name nobody has a listing for would become a spot with
                    // no location, which puts the event nowhere. The honest
                    // fallback is the cell below.
                    onKeepAsNew = {},
                    onLocationPermission = viewModel::onLocationPermission,
                    onCleared = viewModel::clearSpot,
                    allowNew = false,
                )
                // The pasted page's venue, matched to a spot the directory
                // knows. A chip to tap, not a pick made for the rider.
                state.suggestedSpot?.takeIf { state.spot == null }?.let { suggestion ->
                    AssistChip(
                        onClick = { viewModel.onSpotPicked(suggestion) },
                        label = { Text(stringResource(R.string.event_paste_spot_suggestion, suggestion.name)) },
                    )
                }
                if (state.spot == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AssistChip(
                            onClick = viewModel::useHereAsPlace,
                            leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                            label = { Text("Somewhere near here") },
                        )
                    }
                }
                Text(
                    when {
                        state.spot != null -> "It will show on the map at that spot."
                        state.coarseGeohash != null && Filled.COARSE in state.filled ->
                            stringResource(R.string.event_paste_cell_caption)
                        state.coarseGeohash != null -> "It will show on the map roughly where you are now."
                        else -> "Without a place it stays in the diary and never reaches the map."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.hasPlace) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }

            OutlinedTextField(
                value = state.title,
                onValueChange = viewModel::onTitle,
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Text("What kind of thing is it?", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EventVocabulary.types.forEach { type ->
                    FilterChip(
                        selected = state.type == type,
                        onClick = { viewModel.onType(type) },
                        label = { Text(EventVocabulary.label(type)) },
                    )
                }
            }

            Text("Sports", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SpotVocabulary.sports.forEach { sport ->
                    FilterChip(
                        selected = sport in state.sports,
                        onClick = { viewModel.toggleSport(sport) },
                        label = { Text("${sportIcon(sport)} ${SpotVocabulary.label(sport)}") },
                    )
                }
            }

            // §18a. Optional, and the line under it says so: an event that
            // names nobody is read as mixed, which is the honest default for
            // a session that is for whoever turns up. It is here, under the
            // sports, because "who is it for" is the question a beginners'
            // night exists to answer and nothing else on this form asks it.
            Text("Who is it for?", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                EventVocabulary.audiences.forEach { audience ->
                    FilterChip(
                        selected = audience in state.audiences,
                        onClick = { viewModel.toggleAudience(audience) },
                        label = { Text(EventVocabulary.audienceLabel(audience)) },
                    )
                }
            }
            Text(
                "Optional. Leave it blank and riders see it as open to everyone; tick one and it turns up " +
                    "when somebody filters for it.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // §22. Only for a workshop, because a topic is a property of one
            // -- and optional even then: §22 leaves an uncertain topic absent
            // rather than guessing, so tapping the chosen chip again clears it.
            if (state.isWorkshop) {
                Text("What is it about?", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EventVocabulary.topics.forEach { topic ->
                        FilterChip(
                            selected = state.topic == topic,
                            onClick = { viewModel.onTopic(topic) },
                            label = { Text(EventVocabulary.topicLabel(topic)) },
                        )
                    }
                }
                Text(
                    "Optional, and one at most. Leave it blank rather than picking the nearest — a workshop " +
                        "filed under the wrong topic is harder to find than one filed under none.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // §22: funding is not a topic. It is the separate fact that
            // somebody else is paying, and it turns the price line into
            // "Free · funded by <name>".
            OutlinedTextField(
                value = state.fundedBy,
                onValueChange = viewModel::onFundedBy,
                label = { Text("Funded by") },
                placeholder = { Text("Hertfordshire County Council") },
                supportingText = { Text("Optional. With no price, riders see \"Free · funded by …\".") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            // §21b. Under the audience and above the date, because it belongs
            // with what the event *is* rather than with when it is. Defaulted
            // on for a lesson at an outdoor spot and off otherwise, and the
            // moment the rider touches it their answer is the answer -- a
            // switch that keeps re-deciding for itself after somebody has set
            // it is a switch nobody trusts.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = state.weather, onCheckedChange = viewModel::onWeatherDependent)
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Weather dependent", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (state.weather) {
                            "Riders see \"may be cancelled at short notice\". Call it off the usual way if it rains."
                        } else {
                            "On for an outdoor lesson unless you say otherwise."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // A date typed on a QWERTY keyboard is a date typed wrong: the old
            // field took "2026-13-45" as far as Save and then surfaced the
            // Java parse exception's text at the rider. The picker cannot
            // produce a day that does not exist, and the field beside it is
            // a read-only display of what was picked.
            PickedField(
                value = state.date,
                label = "Date",
                placeholder = "Pick a day",
                onClick = { showDatePicker = DateField.START },
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                // Locked in edit mode: all-day and timed are different kinds, and
                // the kind is part of the address that RSVPs point at.
                Switch(checked = state.timed, onCheckedChange = viewModel::onTimed, enabled = !state.isEditing)
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Give it a time", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (state.isEditing) {
                            "To switch between all-day and timed, call this one off and add it again."
                        } else if (state.timed) {
                            "Published as a timed event, so a rider abroad sees their own clock."
                        } else {
                            "Published as a whole-day event: the day means the day, everywhere."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (state.timed) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PickedField(
                        value = state.startTime,
                        label = "From",
                        placeholder = "Pick a time",
                        onClick = { showTimePicker = TimeField.START },
                        modifier = Modifier.weight(1f),
                    )
                    PickedField(
                        value = state.endTime,
                        label = "To",
                        placeholder = "Optional",
                        onClick = { showTimePicker = TimeField.END },
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                PickedField(
                    value = state.lastDate,
                    label = "Last day, if it runs over several",
                    placeholder = "Optional",
                    onClick = { showDatePicker = DateField.LAST },
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.priceLabel,
                    onValueChange = viewModel::onPriceLabel,
                    label = { Text("Price label") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = state.priceAmount,
                    onValueChange = viewModel::onPriceAmount,
                    label = { Text("Amount") },
                    // The page's currency, beside its number: not editable in
                    // this cut, and back to pounds when the amount is cleared.
                    suffix = { Text(state.priceCurrency) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
            }

            OutlinedTextField(
                value = state.url,
                onValueChange = viewModel::onUrl,
                label = { Text("Link (entry form, results, a stream)") },
                singleLine = true,
                isError = !state.urlOk,
                supportingText = if (state.urlOk) {
                    null
                } else {
                    { Text("A link starts https:// and has a domain in it.") }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = state.description,
                onValueChange = viewModel::onDescription,
                label = { Text("Description") },
                modifier = Modifier.fillMaxWidth(),
            )

            if (state.isEditing) {
                // Keep (do nothing), Replace (the picker) or Remove.
                val shown: Any? = state.imagePath?.let { java.io.File(it) }
                    ?: state.existingImage.takeIf { !state.imageRemoved }
                if (shown != null) {
                    AsyncImage(
                        model = shown,
                        contentDescription = "Picture for this event",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    ) {
                        Icon(Icons.Filled.AddAPhoto, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(if (shown == null) " Add a picture" else " Replace")
                    }
                    if (shown != null) {
                        TextButton(onClick = viewModel::removeExistingImage) { Text("Remove") }
                    } else if (state.imageRemoved) {
                        TextButton(onClick = viewModel::keepExistingImage) { Text("Keep the old one") }
                    }
                }
            } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                ) {
                    Icon(Icons.Filled.AddAPhoto, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(if (state.imagePath == null) " Add a picture" else " Change picture")
                }
                if (state.imagePath != null) {
                    TextButton(onClick = viewModel::clearImage) { Text("Remove") }
                }
            }
            if (state.imagePath != null) {
                Text(
                    "The picture uploads in the clear after the event goes out — a jam poster is a poster.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            state.error?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::dismissError) { Text("OK") }
                }
            }

            Button(
                onClick = viewModel::save,
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.saving) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(if (state.isEditing) "Save" else "Announce it")
                }
            }
            Text(
                "An event is public: it exists so somebody else can turn up.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    showDatePicker?.let { field ->
        val existing = asDate(if (field == DateField.START) state.date else state.lastDate)
        val pickerState = rememberDatePickerState(
            // The picker counts in UTC millis, so the day is anchored at UTC
            // midnight both ways. Nothing here is an instant -- it is the day
            // written on the poster -- and going through the phone's zone
            // would move it by one on either side of the date line.
            initialSelectedDateMillis = existing?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = null },
            confirmButton = {
                TextButton(
                    enabled = pickerState.selectedDateMillis != null,
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            val picked = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()
                            when (field) {
                                DateField.START -> viewModel.onDate(picked)
                                DateField.LAST -> viewModel.onLastDate(picked)
                            }
                        }
                        showDatePicker = null
                    },
                ) { Text("OK") }
            },
            dismissButton = {
                Row {
                    // The last day is optional, so there has to be a way back
                    // out of having picked one.
                    if (field == DateField.LAST && state.lastDate.isNotBlank()) {
                        TextButton(
                            onClick = {
                                viewModel.onLastDate("")
                                showDatePicker = null
                            },
                        ) { Text("Clear") }
                    }
                    TextButton(onClick = { showDatePicker = null }) { Text("Cancel") }
                }
            },
        ) {
            DatePicker(state = pickerState)
        }
    }

    showTimePicker?.let { field ->
        val existing = asTime(if (field == TimeField.START) state.startTime else state.endTime)
        val pickerState = rememberTimePickerState(
            initialHour = existing?.hour ?: 10,
            initialMinute = existing?.minute ?: 0,
            // Shown the way the rider's phone shows a clock; stored as HH:MM
            // either way, because that is what goes out on the event.
            is24Hour = android.text.format.DateFormat.is24HourFormat(
                androidx.compose.ui.platform.LocalContext.current,
            ),
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = null },
            title = { Text(if (field == TimeField.START) "Starts at" else "Ends at") },
            text = { TimePicker(state = pickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        val picked = "%02d:%02d".format(pickerState.hour, pickerState.minute)
                        when (field) {
                            TimeField.START -> viewModel.onStartTime(picked)
                            TimeField.END -> viewModel.onEndTime(picked)
                        }
                        showTimePicker = null
                    },
                ) { Text("OK") }
            },
            dismissButton = {
                Row {
                    if (field == TimeField.END && state.endTime.isNotBlank()) {
                        TextButton(
                            onClick = {
                                viewModel.onEndTime("")
                                showTimePicker = null
                            },
                        ) { Text("Clear") }
                    }
                    TextButton(onClick = { showTimePicker = null }) { Text("Cancel") }
                }
            },
        )
    }
}

/** Which of the two dates on the form a picker was opened for. */
private enum class DateField { START, LAST }

/** Which of the two times on the form a picker was opened for. */
private enum class TimeField { START, END }

private fun asDate(value: String): LocalDate? =
    runCatching { LocalDate.parse(value.trim()) }.getOrNull()

private fun asTime(value: String): LocalTime? =
    runCatching { LocalTime.parse(value.trim()) }.getOrNull()

/**
 * A field the rider taps instead of typing into.
 *
 * It keeps the outline, the label and the height of every other field on the
 * form, so a date does not read as a different kind of thing from a title --
 * but the keyboard never opens and the only values it can hold are ones a
 * picker produced. The transparent box on top is what makes the whole row one
 * tap: `readOnly` alone still takes focus and puts a cursor in an empty field,
 * and `enabled = false` would grey out a field the rider is meant to use.
 */
@Composable
private fun PickedField(
    value: String,
    label: String,
    placeholder: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            placeholder = { Text(placeholder) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            Modifier
                .matchParentSize()
                .clickable(onClick = onClick),
        )
    }
}
