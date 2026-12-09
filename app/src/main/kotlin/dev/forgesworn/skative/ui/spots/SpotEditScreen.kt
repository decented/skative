@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.forgesworn.skative.core.OpeningHours
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.ui.common.toastNoAppCanOpen
import dev.forgesworn.skative.ui.events.openLink

/**
 * The whole of a spot's §12 record, editable.
 *
 * The same screen adds a new one: the only difference is that a new spot
 * starts blank with a fresh id, and a seeded one additionally offers the
 * OpenStreetMap note link, because a correction to an OSM-sourced fact is
 * worth more upstream than it is here.
 */
@Composable
fun SpotEditScreen(spotId: String?, onBack: () -> Unit, onSaved: (String) -> Unit) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val viewModel: SpotEditViewModel = viewModel(
        key = "spot-edit-${spotId ?: "new"}",
        factory = SpotEditViewModel.factory(application, spotId),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current

    val permission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.useMyLocation(granted) }

    LaunchedEffect(state.savedId) { state.savedId?.let(onSaved) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.isNew) "Add a spot" else "Edit spot") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = state.name,
                onValueChange = viewModel::onName,
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Label("Kind")
            ChipRow(SpotVocabulary.kinds, setOf(state.kind)) { viewModel.onKind(it) }

            Label("Sports")
            ChipRow(SpotVocabulary.sports, state.sports) { viewModel.toggleSport(it) }

            Label("Features")
            ChipRow(SpotVocabulary.features, state.features) { viewModel.toggleFeature(it) }

            Label("Surface")
            ChipRow(SpotVocabulary.surfaces, setOfNotNull(state.surface)) {
                viewModel.onSurface(if (state.surface == it) null else it)
            }

            Label("Access")
            ChipRow(SpotVocabulary.accesses, setOfNotNull(state.access)) {
                viewModel.onAccess(if (state.access == it) null else it)
            }

            Label("Status")
            ChipRow(SpotVocabulary.statuses, setOf(state.status)) { viewModel.onStatus(it) }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = state.indoor, onCheckedChange = viewModel::onIndoor)
                Text(" Indoor", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = state.lit,
                    onCheckedChange = viewModel::onLit,
                    modifier = Modifier.padding(start = 16.dp),
                )
                Text(" Floodlit", style = MaterialTheme.typography.bodyMedium)
            }

            OutlinedTextField(
                value = state.areaM2,
                onValueChange = viewModel::onArea,
                label = { Text("Area (m²)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.hours,
                onValueChange = viewModel::onHours,
                label = { Text("Hours") },
                placeholder = { Text("Mo-Fr 10:00-22:00; Sa,Su 09:00-18:00") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            // Said back immediately, because the syntax is OpenStreetMap's and
            // a rider typing it deserves to see whether "Open now" will work
            // before they publish it to everyone.
            if (state.hours.isNotBlank()) {
                val parsed = OpeningHours.parse(state.hours)
                Text(
                    if (parsed.understood) {
                        parsed.describe().joinToString(" · ")
                    } else {
                        "Skative cannot read that as opening hours, so it will show as you typed it and " +
                            "there will be no \"open now\"."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (parsed.understood) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }
            OutlinedTextField(
                value = state.website,
                onValueChange = viewModel::onWebsite,
                label = { Text("Website") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = state.phone,
                onValueChange = viewModel::onPhone,
                label = { Text("Phone") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth(),
            )
            // What a shop stocks (§17): the picker first, then the free-text
            // field for the names it could not match.
            if (state.kind == SpotVocabulary.KIND_SHOP) StocksSection(state, viewModel)
            // How a coach teaches, and where (§21a). Only on a coach's own
            // listing: a park with a minimum group size is a record nobody
            // meant, and the view model drops these if the kind is changed
            // after they are filled in.
            if (state.isCoach) CoachingSection(state, viewModel)
            OutlinedTextField(
                value = state.description,
                onValueChange = viewModel::onDescription,
                label = { Text("Description") },
                modifier = Modifier.fillMaxWidth(),
            )

            // Who built it (§13). Not offered on a builder's own listing: a
            // firm is not built by a firm, and the field would only invite a
            // loop nobody meant.
            if (!state.isBusiness) BuiltBySection(state, viewModel)

            Label("Prices")
            state.prices.forEachIndexed { index, price ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = price.label,
                        onValueChange = { viewModel.onPrice(index, price.copy(label = it)) },
                        label = { Text("What for") },
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                    OutlinedTextField(
                        value = price.amount,
                        onValueChange = { viewModel.onPrice(index, price.copy(amount = it.filter { c -> c.isDigit() || c == '.' })) },
                        label = { Text("£") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { viewModel.removePrice(index) }) {
                        Icon(Icons.Filled.Delete, contentDescription = "Remove this price")
                    }
                }
            }
            OutlinedButton(onClick = viewModel::addPrice, modifier = Modifier.fillMaxWidth()) {
                Text("Add a price")
            }

            Label("Weekly sessions")
            state.sessions.forEachIndexed { index, session ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = session.title,
                            onValueChange = { viewModel.onSession(index, session.copy(title = it)) },
                            label = { Text("Session") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { viewModel.removeSession(index) }) {
                            Icon(Icons.Filled.Delete, contentDescription = "Remove this session")
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        (1..7).forEach { weekday ->
                            FilterChip(
                                selected = session.weekday == weekday,
                                onClick = { viewModel.onSession(index, session.copy(weekday = weekday)) },
                                label = { Text(shortWeekday(weekday)) },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = session.start,
                            onValueChange = { viewModel.onSession(index, session.copy(start = it)) },
                            label = { Text("From") },
                            singleLine = true,
                            placeholder = { Text("18:00") },
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = session.end,
                            onValueChange = { viewModel.onSession(index, session.copy(end = it)) },
                            label = { Text("To") },
                            singleLine = true,
                            placeholder = { Text("20:00") },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SpotVocabulary.sports.forEach { sport ->
                            FilterChip(
                                selected = sport in session.sports,
                                onClick = { viewModel.toggleSessionSport(index, sport) },
                                label = { Text(SpotVocabulary.label(sport)) },
                            )
                        }
                    }
                }
            }
            Text(
                "A session with no sport is for everyone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = viewModel::addSession, modifier = Modifier.fillMaxWidth()) {
                Text("Add a session")
            }

            OutlinedTextField(
                value = state.calendarUrl,
                onValueChange = viewModel::onCalendarUrl,
                label = { Text("Calendar feed (.ics)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Label("Where it is")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = state.latitude,
                    onValueChange = viewModel::onLatitude,
                    label = { Text("Latitude") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = state.longitude,
                    onValueChange = viewModel::onLongitude,
                    label = { Text("Longitude") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = {
                        if (CoarseLocation.granted(context)) {
                            viewModel.useMyLocation(true)
                        } else {
                            permission.launch(CoarseLocation.PERMISSION)
                        }
                    },
                    leadingIcon = { Icon(Icons.Filled.MyLocation, contentDescription = null) },
                    label = { Text("Use my location") },
                )
                AssistChip(
                    onClick = { clipboard.getText()?.text?.let { viewModel.onPastedCoordinates(it) } },
                    leadingIcon = { Icon(Icons.Filled.ContentPaste, contentDescription = null) },
                    label = { Text("Paste coordinates") },
                )
                if (state.locating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            }

            if (state.isSeeded) {
                state.osmNoteUrl()?.let { url ->
                    OutlinedButton(
                        onClick = {
                            if (!openLink(context, url)) toastNoAppCanOpen(context)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(" Suggest this change to OpenStreetMap")
                    }
                }
                Text(
                    "This spot came from OpenStreetMap. Editing it here fixes it for Skative; " +
                        "a note fixes it for everyone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                "Saving publishes a public spot record. It says where the park is — never where you are.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )

            state.error?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = viewModel::dismissError) { Text("OK") }
                }
            }

            Button(
                onClick = viewModel::save,
                enabled = state.canSave,
                modifier = Modifier.fillMaxWidth().padding(bottom = 32.dp),
            ) {
                Text(if (state.isNew) "Add this spot" else "Save changes")
            }
        }
    }
}

/**
 * What a shop stocks (decisions-v0.2 §17, "Brands carried by shops").
 *
 * Two fields, because a shop stocks two kinds of thing: brands that have a
 * listing, which become `carries` and link both ways, and every other name on
 * the window, which stays the free-text `brands` it has always been. Dropping
 * the free text once a picker existed would have quietly deleted what forty
 * shops already say about themselves, so it is kept and labelled honestly.
 *
 * Anyone may edit this, owner or not, exactly as anyone may edit the rest of
 * the record: §12's merge decides whose version wins, and this form is not
 * where that is re-litigated.
 */
@Composable
private fun StocksSection(state: SpotEditUiState, viewModel: SpotEditViewModel) {
    Label("Stocks")
    if (state.brandListings.isEmpty()) {
        Text(
            "No brands on this device yet. Type the names below instead.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.carriesRows.forEach { brand ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(brand.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { viewModel.removeCarriedBrand(brand.id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove ${brand.name}")
            }
        }
    }
    // A ticked id whose listing this device does not hold still counts, for
    // BuiltBySection's reason: the brands seed may not have landed, and
    // silently dropping it on the next save would lose what somebody else
    // published.
    state.carries.filter { id -> state.carriesRows.none { it.id == id } }.forEach { id ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$id — not on this device",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { viewModel.removeCarriedBrand(id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove $id")
            }
        }
    }
    if (state.brandListings.isNotEmpty()) {
        OutlinedTextField(
            value = state.brandQuery,
            onValueChange = viewModel::onBrandQuery,
            label = { Text("Search brands") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        state.brandSuggestions.forEach { brand ->
            TextButton(onClick = { viewModel.addCarriedBrand(brand.id) }) { Text(brand.name) }
        }
    }
    OutlinedTextField(
        value = state.brands,
        onValueChange = viewModel::onBrands,
        label = { Text("Other brands stocked") },
        supportingText = { Text("Anything with no listing yet — free text, shown as written.") },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * How a coach teaches, who they take and where they turn up (§21a).
 *
 * Four fields and a picker, and the reason each is shaped the way it is:
 *
 * - **formats** are chips over a two-value vocabulary, because §21a names
 *   exactly two and a rider filtering for one-to-one wants a promise;
 * - **the minimum** is only asked for alongside "group", because a minimum on
 *   a one-to-one lesson is a number that means nothing. §21b's head count is
 *   what counts up to it -- "2 going, needs 3" on the lesson's card -- so this
 *   is the coach's side of that sentence;
 * - **ages** is free text, comma-separated. Coaches word this themselves
 *   ("school years 3-6", "4-7"), and a closed list would make half of them
 *   describe somebody else's business;
 * - **spots covered** is a picker over places already on the device, for
 *   [BuiltBySection]'s reason: the link is a spot id, and a typed name would
 *   point at nothing. A roaming coach who covers an area rather than a list
 *   of parks leaves it empty and gives coordinates instead.
 *
 * Nothing here is an attestation. A coach saying they cover Watford Oxhey is
 * a coach saying it; the venue's word for it is §21d's "coaches here", and it
 * is shown separately and worded differently.
 */
@Composable
private fun CoachingSection(state: SpotEditUiState, viewModel: SpotEditViewModel) {
    Label("Coaching")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SpotVocabulary.formats.forEach { format ->
            FilterChip(
                selected = format in state.formats,
                onClick = { viewModel.toggleFormat(format) },
                label = { Text(SpotVocabulary.formatLabel(format)) },
            )
        }
    }
    if (SpotVocabulary.FORMAT_GROUP in state.formats) {
        OutlinedTextField(
            value = state.minRiders,
            onValueChange = viewModel::onMinRiders,
            label = { Text("Riders a group needs") },
            supportingText = { Text("The card counts RSVPs up to this: \"2 going, needs 3\".") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    OutlinedTextField(
        value = state.ages,
        onValueChange = viewModel::onAges,
        label = { Text("Ages taken") },
        placeholder = { Text("5-8, 9-12, adults") },
        supportingText = { Text("Separate with commas, in your own words.") },
        modifier = Modifier.fillMaxWidth(),
    )
    Label("Spots covered")
    state.coversRows.forEach { spot ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(spot.name, modifier = Modifier.weight(1f))
            IconButton(onClick = { viewModel.removeCoveredSpot(spot.id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove ${spot.name}")
            }
        }
    }
    // A covered id whose listing this device does not hold still counts, for
    // StocksSection's reason: dropping it silently on the next save would
    // lose what the coach published from another device.
    state.covers.filter { id -> state.coversRows.none { it.id == id } }.forEach { id ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$id — not on this device",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { viewModel.removeCoveredSpot(id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove $id")
            }
        }
    }
    OutlinedTextField(
        value = state.coverQuery,
        onValueChange = viewModel::onCoverQuery,
        label = { Text("Search parks and spots") },
        supportingText = { Text("Roaming with no fixed list? Leave this empty and give the area's coordinates below.") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    state.coverSuggestions.forEach { spot ->
        TextButton(onClick = { viewModel.addCoveredSpot(spot.id) }) { Text(spot.name) }
    }
}

/**
 * Crediting the firm that built a park (decisions-v0.2 §13).
 *
 * A search box over the businesses already on the device rather than a
 * dropdown of all of them: the builders seed is a couple of dozen entries
 * today and will be hundreds, and a rider who knows the name should be able to
 * type three letters of it. What the picker cannot do is invent one -- a
 * builder has to exist as a spot before a park can point at it, because the
 * credit is a spot id and a free-text name would point at nothing.
 */
@Composable
private fun BuiltBySection(state: SpotEditUiState, viewModel: SpotEditViewModel) {
    Label("Built by")
    if (state.businesses.isEmpty()) {
        Text(
            "No builders or suppliers on this device yet. " +
                "Add one as a spot of kind Builder, then come back and credit it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.builtByRows.forEach { business ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${business.name} · ${SpotVocabulary.label(business.kind)}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { viewModel.removeBuilder(business.id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove ${business.name}")
            }
        }
    }
    // A credited id whose record this device does not hold still counts: the
    // builders seed may not have landed, and silently dropping the credit on
    // the next save would lose what somebody else published.
    val unresolved = state.builtBy.filter { id -> state.builtByRows.none { it.id == id } }
    unresolved.forEach { id ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$id — not on this device",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { viewModel.removeBuilder(id) }) {
                Icon(Icons.Filled.Delete, contentDescription = "Remove $id")
            }
        }
    }
    if (state.businesses.isNotEmpty()) {
        OutlinedTextField(
            value = state.builderQuery,
            onValueChange = viewModel::onBuilderQuery,
            label = { Text("Search builders and suppliers") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        state.builderSuggestions.forEach { business ->
            TextButton(onClick = { viewModel.addBuilder(business.id) }) {
                Text("${business.name} · ${SpotVocabulary.label(business.kind)}")
            }
        }
    }
    OutlinedTextField(
        value = state.builtYear,
        onValueChange = viewModel::onBuiltYear,
        label = { Text("Year built") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** "Mon" for 1: the seven chips of the session editor's weekday row. */
private fun shortWeekday(weekday: Int): String =
    listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun").getOrElse(weekday - 1) { "?" }

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun ChipRow(values: List<String>, selected: Set<String>, onToggle: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        values.forEach { value ->
            FilterChip(
                selected = value in selected,
                onClick = { onToggle(value) },
                label = { Text(SpotVocabulary.label(value)) },
            )
        }
    }
}
