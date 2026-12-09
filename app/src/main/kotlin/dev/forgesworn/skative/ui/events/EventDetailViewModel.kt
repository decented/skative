package dev.forgesworn.skative.ui.events

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.RsvpAnswer
import dev.forgesworn.skative.data.RsvpOutcome
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.data.EventAttendance
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.data.db.RsvpEntity
import dev.forgesworn.skative.protocol.SkativeCalendar
import dev.forgesworn.skative.social.Friend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EventDetailUiState(
    val loading: Boolean = true,
    val event: SpotEvent? = null,
    /** The spot it happens at, when this device holds a record for it. */
    val spot: Spot? = null,
    val attendance: EventAttendance = EventAttendance(),
    val myAnswer: RsvpAnswer? = null,
    /** The host's display name where the rider knows them, else a short key. */
    val hostName: String = "",
    val me: String = "",
    /**
     * Whether this rider may call it off (decisions-v0.2 §18i.3).
     *
     * Their own event, or an event at a spot they are a verified owner of.
     * Derived in the repository against `spot_owners`, not here: "riders never
     * cancel" is a rule about the wire, and a screen that decided it for
     * itself would be a rule that only holds on this build.
     */
    val mayCancel: Boolean = false,
    val message: String? = null,
    /**
     * Whether "Call it off" is showing its confirmation card rather than
     * having already deleted the event (review round 6, P2).
     *
     * "Call it off" is the more destructive of the two actions on this screen
     * -- it deletes the row, every RSVP and every cancellation record, with no
     * undo -- so it gets the same two-step gate [CancelThisEvent] already
     * has, one tap below it. The state lives here rather than as `remember`
     * in the composable so the gate is something a plain view-model test can
     * assert on without a Compose test rule.
     */
    val confirmingCallOff: Boolean = false,
    /**
     * Whether a coach's contact link may be put in front of this identity
     * (§21c), read from [dev.forgesworn.skative.data.FeedGateway.coachContact].
     *
     * The spot page already honours this for "Coaching here"; this screen is
     * the coach's actual booking route -- §21b's "a coach publishes a lesson
     * as a NIP-52 event" -- and used to carry an ungated link straight
     * through it (review round 6, P2). Defaults true so a screen that has not
     * loaded yet does not flash a refusal it has not actually decided.
     */
    val contactAllowed: Boolean = true,
    /** Which of the rider's friends have RSVP'd "going" (§35 session 3, review). */
    val friendsGoing: List<Friend> = emptyList(),
    /**
     * Whether the host is somebody this device has a reason to trust
     * ([EventTrust.trustedAuthor]). Defaults true, like [contactAllowed], so
     * a screen that has not loaded yet does not flash a refusal.
     */
    val authorTrusted: Boolean = true,
) {
    /** Whether this is the rider's own event, which is what unlocks calling it off. */
    val isMine: Boolean get() = event?.authorPubkey?.equals(me, ignoreCase = true) == true

    /**
     * Whether this event's outbound links -- `urls`, the "Open <host>"
     * button, and the source chip -- are gated by §21c (review round 6, P2).
     *
     * Under an identity [contactAllowed] has closed: a lesson or a
     * coach-education workshop (§21b, §22) whoever hosts it, and any event at
     * all from a host this device has no reason to trust (review M16). The
     * type is the publisher's own choice, so it cannot be what lets a
     * stranger's link through.
     */
    val contactGated: Boolean
        get() = event?.let { EventTrust.gated(it, contactAllowed, authorTrusted) } == true

    /** Whether the description is held back: a stranger's words, to a dependant (review M16). */
    val descriptionHidden: Boolean
        get() = event != null && EventTrust.textHidden(contactAllowed, authorTrusted)
}

/**
 * One event: when, where, what it costs, who is coming (decisions-v0.2 §13).
 *
 * The host's name is whatever this device can honestly put to the key -- a
 * friend's display name, "you", or a short key. It is not fetched from a
 * profile the app has not asked for: an event screen is not the place to open
 * a new subscription to a stranger's kind 0.
 */
class EventDetailViewModel(
    application: Application,
    private val address: String,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val _state = MutableStateFlow(EventDetailUiState())
    val state: StateFlow<EventDetailUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                container.events.observeEvent(address),
                container.events.observeAttendance(address),
                container.events.observeMyAnswer(address),
                container.spots.observeSpots(),
                container.events.observeMayCancel(address),
            ) { event, attendance, answer, spots, mayCancel ->
                EventDetailUiState(
                    loading = false,
                    event = event,
                    spot = event?.spotId?.let { id -> spots.firstOrNull { it.id == id } },
                    attendance = attendance,
                    myAnswer = answer,
                    mayCancel = mayCancel,
                )
            }.combine(container.feedGate.coachContact) { built, contactAllowed ->
                built.copy(contactAllowed = contactAllowed)
            }.combine(container.mutes.observeMuted()) { built, muted ->
                // A muted host's event is not shown here either (NIP-51): the
                // mute list used to stop at clips.
                val event = built.event
                if (event != null && EventTrust.withoutMuted(listOf(event), muted).isEmpty()) built.copy(event = null) else built
            }.combine(container.events.observeRsvps(address)) { built, rsvps -> built to rsvps }
                .combine(container.friends.observeFriends()) { (built, rsvps), friends ->
                    built.copy(friendsGoing = friendsGoing(friends, rsvps))
                }.collect { built ->
                val me = container.signers.activePubkey.value.orEmpty().lowercase()
                val friends = runCatching { container.friends.friends() }.getOrDefault(emptyList())
                _state.update { current ->
                    built.copy(
                        me = me,
                        authorTrusted = built.event?.let { event ->
                            EventTrust.trustedAuthor(event, me, friends.mapTo(HashSet()) { it.pubkey.lowercase() })
                        } ?: true,
                        hostName = built.event?.authorPubkey?.let { host ->
                            when {
                                host.equals(me, ignoreCase = true) -> "you"
                                // §18b: the aggregator has a name, and it is
                                // the honest answer to "who says so". An npub
                                // is not an answer at all.
                                SkativeCalendar.isCalendarKey(host) -> SkativeCalendar.DISPLAY_NAME
                                else -> friends.firstOrNull { it.pubkey.equals(host, ignoreCase = true) }
                                    ?.displayName
                                    ?: shortKey(host)
                            }
                        }.orEmpty(),
                        message = current.message,
                        confirmingCallOff = current.confirmingCallOff,
                    )
                }
            }
        }
    }

    fun answer(answer: RsvpAnswer) {
        viewModelScope.launch {
            val outcome = runCatching { container.events.rsvp(address, answer) }
            _state.update {
                it.copy(
                    message = when (outcome.getOrNull()) {
                        RsvpOutcome.QUEUED -> "Answer saved. It goes out to the relays next time you have signal."
                        // §21c: it is kept, and the rider is told plainly that
                        // it stays here. An app that said "it goes out next
                        // time you have signal" to somebody whose answer never
                        // will be would be lying to a child about a thing
                        // their guardian decided.
                        RsvpOutcome.KEPT_ON_THIS_PHONE ->
                            "Answer saved on this phone. It is not sent to anyone: your guardian's settings keep it here."
                        null -> outcome.exceptionOrNull()?.message ?: "That answer could not be saved."
                    },
                )
            }
        }
    }

    /** First tap on "Call it off": shows the confirmation, deletes nothing yet. */
    fun askCallOff() = _state.update(::askCallOffState)

    /** "Not now" on the confirmation card. */
    fun dismissCallOff() = _state.update(::dismissCallOffState)

    /**
     * Calls off the rider's own event: the row goes and the relays are asked
     * to drop it. Only reachable from the confirmation card -- see
     * [confirmingCallOff] -- since there is no undo once this runs.
     */
    fun callOff() {
        viewModelScope.launch {
            val outcome = runCatching { container.events.withdrawEvent(address) }
            _state.update {
                it.copy(
                    confirmingCallOff = false,
                    message = if (outcome.isSuccess) {
                        "Called off. The relays have been asked to drop it."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That could not be called off."
                    },
                )
            }
        }
    }

    /**
     * Calls the event off (decisions-v0.2 §18i.2).
     *
     * Which of §18i's two paths that takes -- the host republishing their own
     * event with `status` = `cancelled`, or a verified owner publishing a kind
     * 31000 beside somebody else's listing -- is the repository's to pick, and
     * it refuses outright if this rider is entitled to neither. The screen
     * reports whatever comes back rather than deciding anything itself.
     */
    fun cancel(reason: String) {
        viewModelScope.launch {
            val outcome = runCatching { container.events.cancelEvent(address, reason) }
            _state.update {
                it.copy(
                    message = if (outcome.isSuccess) {
                        "Marked cancelled. It goes out to the relays next time you have signal."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That could not be cancelled."
                    },
                )
            }
        }
    }

    /**
     * Puts a cancelled event back on (decisions-v0.2 §35 review): the
     * organiser's missing other half of [cancel]. Same entitlement
     * ([mayCancel]), refused by [EventsRepository.uncancelEvent] on the same
     * terms `cancel` is.
     */
    fun uncancel() {
        viewModelScope.launch {
            val outcome = runCatching { container.events.uncancelEvent(address) }
            _state.update {
                it.copy(
                    message = if (outcome.isSuccess) {
                        "Put back on. It goes out to the relays next time you have signal."
                    } else {
                        outcome.exceptionOrNull()?.message ?: "That could not be put back on."
                    },
                )
            }
        }
    }

    /** The edit form saved and popped back here. */
    fun showEdited() = _state.update {
        it.copy(message = "Saved. It goes out to the relays next time you have signal.")
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    companion object {
        fun factory(application: Application, address: String): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    EventDetailViewModel(application, address) as T
            }
    }
}

internal fun shortKey(pubkey: String): String =
    if (pubkey.length <= 12) pubkey else pubkey.take(6) + "…" + pubkey.takeLast(4)

/**
 * The pure half of "Call it off"'s two-tap gate (review round 6, P2).
 *
 * Split out from [EventDetailViewModel.askCallOff] so the gate -- one tap
 * shows the card, a second tap is the one that deletes anything -- is a
 * decision a plain unit test can assert on, the same way [EventDetailViewModel]
 * leaves `callOff`'s network call as the only part that needs a running app.
 */
internal fun askCallOffState(state: EventDetailUiState): EventDetailUiState = state.copy(confirmingCallOff = true)

/** "Not now" on the confirmation card: back to one tap, nothing deleted. */
internal fun dismissCallOffState(state: EventDetailUiState): EventDetailUiState =
    state.copy(confirmingCallOff = false)

/**
 * Which friends are going, not a head count (§35 session 3, review).
 *
 * An RSVP carries no audience of its own (§18a) -- any pubkey may have
 * answered, friend or stranger -- so this is the friend list matched
 * against whoever answered "going", rather than a query of its own.
 */
internal fun friendsGoing(friends: List<Friend>, rsvps: List<RsvpEntity>): List<Friend> {
    val going = rsvps.filter { RsvpAnswer.fromTag(it.status) == RsvpAnswer.GOING }
        .map { it.authorPubkey.lowercase() }
        .toSet()
    return friends.filter { it.pubkey.lowercase() in going }
}
