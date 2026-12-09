@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.forgesworn.skative.ui.events

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.EventBusy
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import dev.forgesworn.skative.R
import dev.forgesworn.skative.core.EventLink
import dev.forgesworn.skative.core.EventTimes
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventWeather
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.ui.common.addToCalendar
import dev.forgesworn.skative.ui.spots.sportIcon
import java.time.ZoneId

/**
 * One event (decisions-v0.2 §13).
 *
 * Ordered by what a rider decides on, top to bottom: what it is, when, where,
 * what it costs, and then whether they are going. The "when" is rendered in
 * the reader's own zone for a time-based event and as a plain date for a
 * date-based one, which is the whole reason NIP-52 has two kinds.
 */
@Composable
fun EventDetailScreen(
    address: String,
    onBack: () -> Unit,
    onOpenSpot: (String) -> Unit,
    /** Opens the edit form. Only offered on the rider's own event. */
    onEdit: () -> Unit = {},
    /** Set when the edit form has just saved and popped back to here. */
    justEdited: Boolean = false,
    onEditedShown: () -> Unit = {},
) {
    val context = LocalContext.current
    val application = context.applicationContext as Application
    val container = remember { dev.forgesworn.skative.data.SkativeContainer.get(application) }
    val viewModel: EventDetailViewModel = viewModel(
        key = "event-$address",
        factory = EventDetailViewModel.factory(application, address),
    )
    val state by viewModel.state.collectAsStateWithLifecycle()
    val answerAfterLogin = dev.forgesworn.skative.ui.identity.rememberGatedAction<dev.forgesworn.skative.core.RsvpAnswer>(container.loginGate, "event:$address:rsvp", dev.forgesworn.skative.ui.nav.SkativeDestinations.event(address), viewModel::answer)
    val zone = ZoneId.systemDefault()

    LaunchedEffect(justEdited) {
        if (justEdited) {
            viewModel.showEdited()
            onEditedShown()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.event?.title ?: "Event") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        val event = state.event
        if (event == null) {
            Text(
                if (state.loading) "Loading…" else "That event is not on this device.",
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
            event.image?.takeIf { it.isNotBlank() }?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = "Picture for ${event.title}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp)),
                )
            }

            // §18i: above everything else on the screen. The one thing a
            // rider opening this needs to know is whether it is still on.
            CancelledNotice(event)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    event.title,
                    style = MaterialTheme.typography.headlineSmall,
                    textDecoration = if (event.cancelled) TextDecoration.LineThrough else null,
                    color = if (event.cancelled) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        Color.Unspecified
                    },
                    modifier = Modifier.weight(1f),
                )
                if (event.official) OfficialMark()
            }

            // §21c: a lesson or a coach-education workshop is a coach's actual
            // booking route (§21b), and a dependant whose guardian's stage
            // does not allow contact must not reach it here either (review
            // round 6, P2), even though the spot page already gates its own
            // "Coaching here" list. [EventDetailUiState.contactGated] is the
            // decision; everything below just reads it.
            val contactGated = state.contactGated

            // §18a/§18b: an aggregated listing is a fact read off someone
            // else's page, not the app's own word, so every one of them gets
            // pointed straight back at the source, right under the title.
            if (event.source != null || event.fromCalendar) DoubleCheckNotice(event, showLink = !contactGated)

            Text(EventTimes.render(event.whenIs, zone), style = MaterialTheme.typography.titleMedium)
            if (!event.dateBased) {
                Text(
                    "Shown in your own time zone (${zone.id}).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                event.type?.let { SuggestionChip(onClick = {}, label = { Text(EventVocabulary.label(it)) }) }
                event.sports.forEach {
                    SuggestionChip(onClick = {}, label = { Text("${sportIcon(it)} ${SpotVocabulary.label(it)}") })
                }
                // Who it is for, and -- for an aggregated listing -- whose
                // page it was read off (§18a). The source sits with the other
                // chips rather than at the bottom because it is the thing a
                // rider checks before they believe any of the rest.
                // §22: what a workshop is about, beside who it is for.
                event.topic?.let { topic ->
                    SuggestionChip(onClick = {}, label = { Text(EventVocabulary.topicLabel(topic)) })
                }
                AudienceChips(event)
                if (!contactGated && event.source?.let { EventTrust.isOpenable(it) } == true) SourceChip(event)
            }
            if (contactGated) {
                Text(
                    EventVocabulary.CONTACT_GATED_BY_SIGNET,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // §21b. On the detail it gets the full sentence rather than the
            // card's short one, because this is the screen a rider reads
            // before they decide, and "may be cancelled at short notice" is
            // the part that changes what they do.
            EventWeather.line(event, zone)?.let { weather ->
                Text(
                    if (weather == EventWeather.WARNING) weather else "$weather — ${EventWeather.WARNING}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Where. The spot link is the useful half; the free-text location
            // is what an event with no spot record has instead.
            state.spot?.let { spot ->
                Row(
                    Modifier.fillMaxWidth().clickable { onOpenSpot(spot.id) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Filled.Place,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        " ${spot.name}",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            event.location?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
            if (state.spot == null && event.spotId != null) {
                Text(
                    "At a spot this device does not hold a record for yet (${event.spotId}).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            eventPriceLine(event)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }

            event.summary?.takeIf { it.isNotBlank() && !state.descriptionHidden }?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
            // Review M16: a stranger's free text is not put in front of a dependant.
            if (!state.descriptionHidden) {
                event.description.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
            }

            // The sentence for a gated event is already said once, by the
            // chips row above; a link that would only repeat it is simply
            // not shown, the same way the spot page shows nothing where
            // "Contact this coach" would be.
            if (!contactGated) {
                event.urls.filter { EventTrust.isOpenable(it) }.forEach { url ->
                    Text(
                        url,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { openLink(context, url) },
                    )
                }
            }

            Text(
                "Hosted by ${state.hostName}" + if (event.pending) " · not sent yet" else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text("Are you going?", style = MaterialTheme.typography.titleSmall)
            RsvpButtons(state.myAnswer) { answer ->
                answerAfterLogin(answer)
            }
            Text(
                attendanceLine(state),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // §35 session 3 (review): which friends specifically, not only
            // the head count above.
            if (state.friendsGoing.isNotEmpty()) {
                Text(
                    "Going: " + state.friendsGoing.joinToString(", ") { it.displayName },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedButton(
                onClick = {
                    addToCalendar(
                        context = context,
                        title = event.title,
                        description = event.summary ?: event.description,
                        location = state.spot?.name ?: event.location,
                        insert = EventTimes.calendarInsert(event.whenIs),
                    )
                },
            ) { Text(stringResource(R.string.event_add_to_calendar)) }

            // Gated on `isMine`, never `mayCancel`: a verified owner may call
            // off somebody else's event, but nobody can republish it.
            if (state.isMine) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!state.confirmingCallOff) {
                        OutlinedButton(onClick = onEdit) {
                            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(" Edit")
                        }
                    }
                    CallItOff(
                        confirming = state.confirmingCallOff,
                        onAsk = viewModel::askCallOff,
                        onDismiss = viewModel::dismissCallOff,
                        onCallOff = viewModel::callOff,
                    )
                }
            }

            // §18i.3: a rider never sees this on somebody else's event. The
            // condition is [EventCancellations.mayCancel]'s, computed in the
            // repository against the spot's verified owners, so the screen
            // asks the question rather than deciding it.
            if (state.mayCancel && !event.cancelled) CancelThisEvent(state, viewModel::cancel)
            // §35 review: cancelling had no way back. Same gate as above --
            // the organiser who could call it off is the one who can put it
            // back on -- and no second confirmation: putting an event back on
            // is not the destructive half of this pair.
            if (state.mayCancel && event.cancelled) UncancelThisEvent(viewModel::uncancel)

            state.message?.let { message ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = viewModel::dismissMessage) { Text("OK") }
                }
            }
        }
    }
}

/**
 * The notice every aggregated event carries (§18a/§18b): a listing the app
 * read off somebody else's page, or off the pinned calendar key, is not the
 * app's own word about whether it is still on.
 *
 * A full-width button rather than a text link, because this is the one thing
 * a rider reading an aggregated event is meant to do next -- go and check --
 * and a card is how the app says "before you rely on any of this" without
 * making the rest of the screen look untrustworthy too.
 */
@Composable
private fun DoubleCheckNotice(event: SpotEvent, showLink: Boolean) {
    val context = LocalContext.current
    val link = EventLink.primary(event)?.takeIf { EventTrust.isOpenable(it) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.event_double_check), style = MaterialTheme.typography.bodyMedium)
            when {
                // §21c (review round 6, P2): the sentence is said once, by
                // the chips row below this card; the button that would open
                // the coach's own booking page is simply not offered.
                !showLink -> Unit
                link != null -> {
                    Button(onClick = { openLink(context, link) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.event_open_host, sourceHost(link)))
                    }
                }
                else -> {
                    Text(
                        stringResource(R.string.event_no_link_published),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * "Call it off" -- the rider deleting their own event outright.
 *
 * Two clicks, the same gate [CancelThisEvent] below it uses: this is the
 * *more* destructive of the two actions on the screen (it deletes the row,
 * every RSVP and every cancellation record, with no undo and no local copy
 * left), so it does not get to be the one single tap goes straight through
 * on (review round 6, P2).
 */
@Composable
private fun CallItOff(confirming: Boolean, onAsk: () -> Unit, onDismiss: () -> Unit, onCallOff: () -> Unit) {
    if (!confirming) {
        OutlinedButton(onClick = onAsk) {
            Icon(Icons.Filled.Undo, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(" Call it off")
        }
        return
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "This deletes the event completely -- title, RSVPs, everything -- and asks the relays " +
                    "to drop it. There is no undo.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) { Text("Keep it") }
                Button(onClick = onCallOff) { Text("Call it off") }
            }
        }
    }
}

/**
 * "Cancel this event" (decisions-v0.2 §18i.2).
 *
 * Two clicks, because the venue's own listing and the crawler's copy are the
 * two things a park's phone-in-the-office key can reach and neither should go
 * on a stray tap. The reason is optional, exactly as §18i has it, and is the
 * sentence a rider reads under the strike-through.
 *
 * The screen does not care which of §18i's two paths this takes -- the host's
 * own republish with `status` = `cancelled`, or a verified owner's kind 31000
 * beside somebody else's listing. `EventsRepository.cancelEvent` picks, and
 * refuses outright if this rider is entitled to neither.
 */
@Composable
private fun CancelThisEvent(state: EventDetailUiState, onCancel: (String) -> Unit) {
    // rememberSaveable (small opportunities, review round 6): the reason a
    // host is mid-typing should not vanish on a dark-mode or font-size
    // change, and neither should the fact that the card is even open.
    var asking by rememberSaveable { mutableStateOf(false) }
    var reason by rememberSaveable { mutableStateOf("") }

    if (!asking) {
        OutlinedButton(onClick = { asking = true }) {
            Icon(Icons.Filled.EventBusy, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(" Cancel this event")
        }
        return
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (state.isMine) {
                    "This marks your event cancelled and republishes it, so anybody who has already " +
                        "seen it is told rather than left wondering."
                } else {
                    "This publishes your word, as a verified owner of this spot, that the event is off. " +
                        "The listing stays where it is with a line through it."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = reason,
                onValueChange = { reason = it },
                singleLine = true,
                label = { Text("Why (optional)") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { asking = false }) { Text("Not now") }
                Button(onClick = { asking = false; onCancel(reason) }) { Text("Cancel the event") }
            }
        }
    }
}

/**
 * "Put it back on" (decisions-v0.2 §35 review): the organiser's missing other
 * half of [CancelThisEvent].
 *
 * One tap, not two: unlike cancelling or "Call it off", putting an event back
 * on adds nothing irreversible -- it is itself the undo, and the organiser
 * can cancel it again if they tap it by mistake.
 * `EventsRepository.uncancelEvent` picks the same two paths `cancelEvent`
 * does, in reverse, and refuses if this rider undid nothing.
 */
@Composable
private fun UncancelThisEvent(onUncancel: () -> Unit) {
    OutlinedButton(onClick = onUncancel) {
        Icon(Icons.Filled.EventBusy, contentDescription = null, modifier = Modifier.size(18.dp))
        Text(" Put it back on")
    }
}

/**
 * The head count, in words.
 *
 * "Nobody has answered yet" rather than "0 going", because a jam with no
 * answers is a jam nobody has heard about, not a jam nobody is going to.
 */
private fun attendanceLine(state: EventDetailUiState): String {
    val counts = state.attendance
    if (counts.going == 0 && counts.maybe == 0 && counts.notGoing == 0) {
        return "Nobody has answered yet."
    }
    return listOfNotNull(
        "${counts.going} going".takeIf { counts.going > 0 },
        "${counts.maybe} maybe".takeIf { counts.maybe > 0 },
        "${counts.notGoing} not going".takeIf { counts.notGoing > 0 },
    ).joinToString(" · ") + " — from the answers this device has seen."
}
