package dev.forgesworn.skative.ui.events

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.forgesworn.skative.core.EventVocabulary
import dev.forgesworn.skative.core.EventPageParser
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.DeviceCell
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.protocol.SkativeSpot
import dev.forgesworn.skative.ui.FormDraft
import dev.forgesworn.skative.ui.spots.CoarseLocation
import dev.forgesworn.skative.ui.spots.SpotSuggestion
import dev.forgesworn.skative.ui.spots.SpotSuggestions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import dev.forgesworn.skative.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

data class AddEventUiState(
    val loading: Boolean = true,
    val title: String = "",
    val type: String = EventVocabulary.TYPE_JAM,
    val sports: Set<String> = emptySet(),
    /**
     * Who it is for: §18a's `audience`, and empty means unstated.
     *
     * Optional on purpose. Most sessions are for whoever turns up, and a form
     * that made a host pick would have them picking something -- which is how
     * "mixed" stops meaning anything and a beginners' night stops being
     * findable.
     */
    val audiences: Set<String> = emptySet(),
    /**
     * §22: what a workshop is about, or null when the host would rather not
     * say.
     *
     * Optional, and it stays optional: §22 leaves an uncertain topic absent
     * rather than guessing, and a form that made a host pick would be the same
     * guess with somebody else's name on it.
     */
    val topic: String? = null,
    /** §22's `funded_by`: who paid for it. Free text -- funders are not a list we keep. */
    val fundedBy: String = "",
    /**
     * §21b: outdoors, so it may be called off at short notice.
     *
     * Defaulted rather than asked, because the answer is nearly always
     * knowable from the two things already on the form -- an outdoor spot and
     * a lesson -- and because a coach publishing their Tuesday group at a
     * public park should not have to remember. [weatherTouched] is what stops
     * the default moving under the rider once they have answered.
     */
    val weatherDependent: Boolean = false,
    /** Whether the rider has set the switch themselves, so the default stops guessing. */
    val weatherTouched: Boolean = false,
    /** `YYYY-MM-DD`. The one field with no sensible blank. */
    val date: String = "",
    /** A second date, for something that runs over a weekend. Inclusive as typed. */
    val lastDate: String = "",
    /** True when the rider has given times, which is what makes it a kind 31923. */
    val timed: Boolean = false,
    /** `HH:MM`. */
    val startTime: String = "",
    val endTime: String = "",
    val priceLabel: String = "",
    val priceAmount: String = "",
    /**
     * The currency of [priceAmount]: pounds unless a pasted page said otherwise.
     * The rider cannot change it in this cut; clearing the amount puts it back
     * to pounds, so a euro price never outlives the number it belonged to.
     */
    val priceCurrency: String = "GBP",
    val url: String = "",
    val description: String = "",
    /** A picked picture, copied into the cache and uploaded after the event publishes. */
    val imagePath: String? = null,
    val spot: Spot? = null,
    /**
     * Whether the spot was chosen for the rider by the screen they came from.
     *
     * A "Where" step is only asked when it was not: from a spot's own page the
     * question is already answered, and asking it again would be the form
     * doubting the screen that opened it.
     */
    val spotPreselected: Boolean = false,
    /** What is in the Where field, while the rider is looking for a spot. */
    val spotQuery: String = "",
    val spotSuggestions: List<SpotSuggestion> = emptyList(),
    val spotHasLocation: Boolean = false,
    /**
     * The rider's own coarse cell, when they offered it instead of a spot
     * (§18d, §12's [dev.forgesworn.skative.ui.spots.CoarseLocation]).
     *
     * Precision 8, the same cell a spot of the rider's own carries. It is the
     * fallback and not the preference: a spot puts the event on the map *and*
     * names the park, while a cell only puts it somewhere near here.
     */
    val coarseGeohash: String? = null,
    /** Whether the rider is a verified owner here, which is what makes it "Official". */
    val official: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val savedAddress: String? = null,
    /**
     * The event being edited, as it stood when the form opened; null when
     * this form is announcing a new one.
     *
     * What [toEdited] copies the form's fields onto, so what the form cannot
     * show (series, source, further links, a cancellation, the time zones)
     * goes back out as it came.
     */
    val editing: SpotEvent? = null,
    /** Edit mode: the picture the event has now, shown beside Replace and Remove. */
    val existingImage: String? = null,
    /** Edit mode: the rider tapped Remove on [existingImage]. */
    val imageRemoved: Boolean = false,
    /** Edit mode: the rider has touched the place, so the form's spot and cell replace the event's. */
    val spotChanged: Boolean = false,
    /** What is in the "Paste the event's link" field. Not part of the event, and not kept across process death. */
    val pasteLink: String = "",
    val pasteBusy: Boolean = false,
    /** What the last tap on "Fill in from the link" came to, or null before the first. */
    val pasteResult: PasteResult? = null,
    /**
     * The fields a pasted page filled and the rider has not touched since
     * ([Filled]'s names): the only ones a second paste may replace.
     */
    val filled: Set<String> = emptySet(),
    /** The directory's best guess at a pasted page's venue, offered as a chip and never picked silently. */
    val suggestedSpot: SpotSuggestion? = null,
    /** The rider has set the date themselves, so the default next Saturday is no longer theirs to replace. */
    val dateTouched: Boolean = false,
) {
    val isEditing: Boolean get() = editing != null

    val canSave: Boolean
        get() = title.isNotBlank() && !saving && isDate(date) && lastDateOk && timesOk && urlOk

    /**
     * The state after the rider types in the spot field.
     *
     * Typing over the name un-picks the spot, and the Official mark goes with
     * it: the mark is a fact about the *spot* -- that this rider is a verified
     * owner of it -- and is not the rider's to carry to the next park they
     * name. It was left standing before, so a rider who owns one park, picked
     * it, changed their mind and typed somewhere else announced an event at
     * that somewhere else marked Official.
     */
    fun typingSpot(query: String): AddEventUiState =
        copy(
            spotQuery = query,
            spot = null,
            official = false,
            spotChanged = true,
            suggestedSpot = null,
            filled = filled - Filled.COARSE,
        )

    /** The state after the rider types an amount; clearing it puts the currency back to pounds. */
    fun typingAmount(value: String): AddEventUiState = copy(
        priceAmount = value,
        priceCurrency = if (value.isBlank()) "GBP" else priceCurrency,
        filled = filled - Filled.PRICE_AMOUNT,
    )

    /**
     * The cell this event will carry, and therefore whether it reaches the map.
     *
     * The spot's own comes first: it is a park somebody surveyed, and it is
     * also what makes the event findable from that park's page. The rider's
     * coarse cell is the fallback, for an event announced from the Events tab
     * for somewhere the directory has never heard of.
     */
    val geohash: String? get() = spot?.geohash ?: coarseGeohash

    /**
     * What the "Weather dependent" switch should read while the rider has not
     * touched it (§21b).
     *
     * A lesson at a spot open to the sky. Narrow on purpose: §21b says
     * "outdoor spots default it on for anything a **coach** publishes there",
     * and a jam at the same park is a thing whose host has already thought
     * about the forecast. An unknown spot defaults off, because a warning
     * nobody meant to give is still a warning -- and so does a park under a
     * roof, whatever its kind says: `SpotVocabulary.isOutdoors` reads
     * `Spot.indoor` as well as the kind.
     */
    val suggestedWeatherDependent: Boolean
        get() = type.equals(EventVocabulary.TYPE_LESSON, ignoreCase = true) &&
            spot?.let { SpotVocabulary.isOutdoors(it) } == true

    /** The switch's position: the rider's answer if they gave one, else the suggestion. */
    val weather: Boolean get() = if (weatherTouched) weatherDependent else suggestedWeatherDependent

    /** Whether §22's topic chips belong on this form: only for a workshop. */
    val isWorkshop: Boolean get() = type.equals(EventVocabulary.TYPE_WORKSHOP, ignoreCase = true)

    /**
     * Whether the rider has answered "where", one way or the other.
     *
     * Not part of [canSave]: an event with no place is still an event, and
     * §13 lets anybody put one on. It is what the form says out loud, because
     * an event with no cell is one that never appears on the map and the rider
     * would have no way of knowing.
     */
    val hasPlace: Boolean get() = spot != null || coarseGeohash != null

    /** A second date is optional, so blank is fine -- gibberish is not. */
    private val lastDateOk: Boolean get() = lastDate.isBlank() || isDate(lastDate)

    /**
     * An end equal to the start is refused rather than published (P3, review
     * round 6): [toDraft]'s roll-to-next-day only triggers on `end <= start`,
     * so a host who types the same time twice -- an end they meant to leave
     * blank, or a typo -- used to publish a 24-hour event, Saturday 18:00 to
     * Sunday 18:00, which is what every NIP-52 client renders it as.
     */
    private val timesOk: Boolean
        get() = !timed || (
            isTime(startTime) &&
                (
                    endTime.isBlank() ||
                        (isTime(endTime) && LocalTime.parse(endTime.trim()) != LocalTime.parse(startTime.trim()))
                    )
            )

    /**
     * The link, if there is one, has to be one.
     *
     * Checked here rather than left to the relay: the url goes out on a public
     * event other people are meant to click, and "come to the jam" with a
     * broken link in it is worse than one with no link.
     */
    val urlOk: Boolean get() = url.isBlank() || isWebUrl(url)

    companion object {
        val DATE: Regex = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        val TIME: Regex = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

        /**
         * Shape *and* meaning. The regex alone accepts "2026-13-45", which
         * passes Save and then throws out of `LocalDate.parse` deep inside the
         * publish -- and the rider is shown the Java exception's text.
         */
        fun isDate(value: String): Boolean {
            val text = value.trim()
            return DATE.matches(text) && runCatching { LocalDate.parse(text) }.isSuccess
        }

        fun isTime(value: String): Boolean {
            val text = value.trim()
            return TIME.matches(text) && runCatching { LocalTime.parse(text) }.isSuccess
        }

        /** http(s) with a host. A `javascript:` or a bare word is not a link to a jam. */
        fun isWebUrl(value: String): Boolean {
            val text = value.trim()
            if (!text.startsWith("http://") && !text.startsWith("https://")) return false
            val host = runCatching { java.net.URI(text).host }.getOrNull()
            return !host.isNullOrBlank() && '.' in host
        }
    }
}

/**
 * Announcing an event (decisions-v0.2 §13).
 *
 * **Anyone may publish one.** That is the design, not an oversight: a rider
 * who organises the Saturday scooter session should not have to wait for the
 * park to claim its listing. What a verified owner gets is the "Official"
 * mark, and that is computed from the ownership claims rather than chosen
 * here -- a form that let a host tick "official" would be a form that let
 * anybody.
 *
 * A date on its own publishes kind 31922 and a date plus times publishes
 * 31923, which is exactly NIP-52's split: an event with no time of day means
 * the day, everywhere, and one with a time means an instant.
 */
class AddEventViewModel(
    application: Application,
    private val spotId: String?,
    handle: SavedStateHandle,
    /**
     * The event being edited (loose-ends plan, part B), or null for a new one.
     *
     * Edit mode never touches [draft]: the process-death draft is one half-typed
     * *new* event, and an edit that read it would open on somebody else's
     * words, while an edit that wrote it would leave them behind for the next
     * "Add an event".
     */
    private val editAddress: String? = null,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val draft = eventDraftFor(handle, editing = editAddress != null)
    private val fetcher = EventPageFetcher(userAgent = "Skative/${BuildConfig.VERSION_NAME} (Android)")

    // Declared before [init], and that is load-bearing: `viewModelScope` is
    // `Main.immediate`, so a launch made in init runs its body straight away
    // on the thread that built this -- and the shared spots flow replays its
    // last value into a collector at once. A field declared *after* init has
    // its initialiser run after that, which quietly wiped the directory the
    // collect had just handed over, and the picker offered nothing ever after.
    private var allSpots: List<Spot> = emptyList()
    private var here: String? = null
    private val _state = MutableStateFlow(
        if (editAddress == null) AddEventUiState().restoredFrom(draft) else AddEventUiState(),
    )
    val state: StateFlow<AddEventUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            if (editAddress != null) {
                openForEdit(editAddress)
                return@launch
            }
            val spot = spotId?.let { container.spots.spot(it) }
            val me = container.signers.activePubkey.value.orEmpty().lowercase()
            val owners = spotId?.let { runCatching { container.spots.owners(it) }.getOrNull() }.orEmpty()
            _state.update {
                it.copy(
                    loading = false,
                    spot = spot,
                    spotPreselected = spot != null,
                    spotQuery = spot?.name.orEmpty(),
                    // The sports the spot serves are the sports an event there
                    // is most likely for; the rider can untick. Both this and
                    // the date below are *suggestions*, so a form coming back
                    // from process death keeps the rider's answer instead.
                    sports = draft.chips(EventDraft.SPORTS, spot?.sports?.toSet().orEmpty()),
                    official = owners.any { owner -> owner.pubkey.equals(me, ignoreCase = true) },
                    date = draft.text(EventDraft.DATE, nextSaturday().toString()),
                )
            }
            // Started here and not above, because the two suggestions this
            // load makes -- the spot's sports and the next Saturday -- are
            // read out of the draft, and a writer running first would have
            // already overwritten them with the blanks it found.
            //
            // One writer rather than a line in each of a dozen setters: a
            // setter added later cannot forget to save what it changed.
            _state.collect { it.rememberIn(draft) }
        }
        // The directory, for the Where step. Collected rather than read once,
        // because a spots seed landing in a new APK should fill the picker in
        // while the form is open.
        viewModelScope.launch {
            container.spots.observeSpots().collect { spots ->
                allSpots = spots
                refreshSpotSuggestions()
            }
        }
    }

    /**
     * Opens the form on the rider's own event.
     *
     * The repository refuses anybody else's again on save; this only keeps the
     * form from opening on something it will never be allowed to send.
     */
    private suspend fun openForEdit(address: String) {
        val me = container.signers.activePubkey.value.orEmpty().lowercase()
        val event = container.events.event(address)
        if (event == null || !event.authorPubkey.equals(me, ignoreCase = true) || event.fromCalendar) {
            _state.update { it.copy(loading = false, error = "That event cannot be edited from here.") }
            return
        }
        val spot = event.spotId?.let { container.spots.spot(it) }
        val owners = event.spotId?.let { runCatching { container.spots.owners(it) }.getOrNull() }.orEmpty()
        _state.update {
            editFormOf(event).copy(
                spot = spot,
                spotQuery = spot?.name.orEmpty(),
                official = owners.any { owner -> owner.pubkey.equals(me, ignoreCase = true) },
            )
        }
    }

    // ---- where it is (§18d's gap) -----------------------------------------
    //
    // An event announced from the Events tab carried no spot, so it had no
    // cell and never reached the map -- the two events in §18's screenshots
    // only appeared as pins because they were put on at a spot. A spot from
    // the directory is the answer that works best: it puts the event on the
    // map *and* names the park. Where the directory has never heard of the
    // place, the rider's own coarse cell is enough to draw a pin.

    fun onSpotQuery(value: String) {
        _state.update { it.typingSpot(value) }
        refreshSpotSuggestions()
    }

    fun onSpotPicked(suggestion: SpotSuggestion) {
        viewModelScope.launch {
            val spot = container.spots.spot(suggestion.id) ?: return@launch
            val me = container.signers.activePubkey.value.orEmpty().lowercase()
            val owners = runCatching { container.spots.owners(spot.id) }.getOrNull().orEmpty()
            _state.update {
                it.copy(
                    spot = spot,
                    spotChanged = true,
                    spotQuery = spot.name,
                    spotSuggestions = emptyList(),
                    // The spot answers "where" on its own, so a cell taken
                    // from the phone would only be a worse copy of it.
                    coarseGeohash = null,
                    suggestedSpot = null,
                    filled = it.filled - Filled.COARSE,
                    // The Official mark follows the spot, exactly as it does
                    // when the form is opened from a park's own page.
                    official = owners.any { owner -> owner.pubkey.equals(me, ignoreCase = true) },
                    sports = if (it.sports.isEmpty()) spot.sports.toSet() else it.sports,
                )
            }
        }
    }

    fun clearSpot() {
        _state.update {
            it.copy(spot = null, spotQuery = "", official = false, spotChanged = true, filled = it.filled - Filled.COARSE)
        }
        refreshSpotSuggestions()
    }

    /**
     * "Somewhere near here": the coarse cell, and nothing more precise.
     *
     * The same affordance the add-clip form uses, and the same limits (§4,
     * §12): `ACCESS_COARSE_LOCATION`, asked for only on a tap, turned into a
     * geohash immediately with the location dropped.
     */
    fun onLocationPermission(granted: Boolean) {
        if (!granted) return
        viewModelScope.launch {
            here = CoarseLocation.geohash(getApplication())
            _state.update { it.copy(spotHasLocation = here != null) }
            refreshSpotSuggestions()
        }
    }

    /** Uses the rider's own cell as the event's place, where no spot fits. */
    fun useHereAsPlace() {
        // The event's `g` tag is public: the phone's fix goes out no finer than a district (§4).
        val cell = DeviceCell.storable(here)
        if (cell != null) {
            _state.update {
                it.copy(
                    coarseGeohash = cell,
                    spot = null,
                    spotQuery = "",
                    spotChanged = true,
                    filled = it.filled - Filled.COARSE,
                )
            }
            return
        }
        viewModelScope.launch {
            here = CoarseLocation.geohash(getApplication())
            _state.update {
                it.copy(
                    spotHasLocation = here != null,
                    spotChanged = it.spotChanged || here != null,
                    coarseGeohash = DeviceCell.storable(here),
                    filled = if (here != null) it.filled - Filled.COARSE else it.filled,
                    spot = if (here != null) null else it.spot,
                    spotQuery = if (here != null) "" else it.spotQuery,
                )
            }
        }
    }

    private fun refreshSpotSuggestions() {
        _state.update {
            it.copy(
                spotSuggestions = SpotSuggestions.of(
                    spots = allSpots,
                    typed = it.spotQuery,
                    here = here,
                    recentSpotIds = emptyList(),
                ),
            )
        }
    }

    // A field the rider changes is theirs: it leaves [AddEventUiState.filled],
    // so a later paste cannot take it back.
    fun onTitle(value: String) = _state.update { it.copy(title = value, filled = it.filled - Filled.TITLE) }
    fun onType(value: String) = _state.update { it.copy(type = value) }

    /** Ticking the chosen topic again clears it: §22 would rather have none than a guess. */
    fun onTopic(value: String) = _state.update { it.copy(topic = if (it.topic == value) null else value) }

    fun onFundedBy(value: String) = _state.update { it.copy(fundedBy = value) }

    /** The rider's own answer, which stops [AddEventUiState.suggestedWeatherDependent] guessing. */
    fun onWeatherDependent(value: Boolean) = _state.update {
        it.copy(weatherDependent = value, weatherTouched = true)
    }
    fun onDate(value: String) = _state.update {
        it.copy(date = value.take(10), filled = it.filled - Filled.DATE, dateTouched = true)
    }
    fun onLastDate(value: String) = _state.update { it.copy(lastDate = value.take(10), filled = it.filled - Filled.LAST_DATE) }
    fun onStartTime(value: String) = _state.update { it.copy(startTime = value.take(5), filled = it.filled - Filled.START_TIME) }
    fun onEndTime(value: String) = _state.update { it.copy(endTime = value.take(5), filled = it.filled - Filled.END_TIME) }
    fun onPriceLabel(value: String) = _state.update { it.copy(priceLabel = value, filled = it.filled - Filled.PRICE_LABEL) }
    fun onPriceAmount(value: String) = _state.update { it.typingAmount(value) }
    fun onUrl(value: String) = _state.update { it.copy(url = value, filled = it.filled - Filled.URL) }
    fun onDescription(value: String) = _state.update { it.copy(description = value, filled = it.filled - Filled.DESCRIPTION) }

    // ---- paste a link (§18f door 1) ---------------------------------------

    fun onPasteLink(value: String) = _state.update { it.copy(pasteLink = value, pasteResult = null) }

    /**
     * "Fill in from the link": fetches the page the rider pasted and fills in
     * the fields they have not filled in themselves. Only ever on a tap, never
     * on paste, and nothing is published until they save.
     */
    fun fillFromLink() {
        val typed = _state.value.pasteLink.trim()
        if (typed.isEmpty() || _state.value.pasteBusy) return
        _state.update { it.copy(pasteBusy = true, pasteResult = null) }
        viewModelScope.launch {
            val fetched = fetcher.fetch(typed)
            val parsed = (fetched as? PageFetch.Page)?.let { page ->
                // Off the main thread, and given up on after five seconds: the
                // scan is linear, but a stranger's page is a stranger's page.
                val work = async(Dispatchers.Default) {
                    runCatching { EventPageParser.parse(page.html, page.finalUrl, ZoneId.systemDefault()) }.getOrNull()
                }
                withTimeoutOrNull(PARSE_TIMEOUT_MS) { work.await() }.also { if (it == null) work.cancel() }
            }
            _state.update {
                if (parsed == null) {
                    it.copy(pasteBusy = false, pasteResult = PasteResult.FAILED)
                } else {
                    it.filledFrom(parsed, allSpots).copy(pasteBusy = false)
                }
            }
            refreshSpotSuggestions()
        }
    }

    fun toggleSport(sport: String) = _state.update {
        it.copy(sports = if (sport in it.sports) it.sports - sport else it.sports + sport)
    }

    fun toggleAudience(audience: String) = _state.update {
        it.copy(audiences = if (audience in it.audiences) it.audiences - audience else it.audiences + audience)
    }

    /** Turning times on makes it a kind 31923; turning them off makes it 31922 again. */
    fun onTimed(value: Boolean) = _state.update {
        // Locked in edit mode: the kind is part of the address.
        if (it.isEditing) return@update it
        val defaulted = value && it.startTime.isBlank()
        it.copy(
            timed = value,
            startTime = if (defaulted) "18:00" else it.startTime,
            // The 18:00 is a guess, so a pasted page's time may replace it.
            filled = (it.filled - Filled.TIMED).let { kept -> if (defaulted) kept + Filled.START_TIME else kept },
        )
    }

    /**
     * Copies the picked image into the app's cache.
     *
     * Copied rather than referenced for the reason spot photos are: a
     * photo-picker URI stops resolving once the picker session ends, and the
     * upload does not run until the event has published.
     */
    fun onImagePicked(uri: Uri) {
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    val dir = File(container.storage.cacheDir, "event-images").apply { mkdirs() }
                    val destination = dir.resolve("${UUID.randomUUID()}.jpg")
                    getApplication<Application>().contentResolver.openInputStream(uri).use { input ->
                        requireNotNull(input) { "that image could not be opened" }
                        destination.outputStream().use { output -> input.copyTo(output) }
                    }
                    destination.absolutePath
                }
            }
            _state.update {
                outcome.fold(
                    onSuccess = { path -> it.copy(imagePath = path, imageRemoved = false) },
                    onFailure = { failure -> it.copy(error = failure.message ?: "That picture could not be read.") },
                )
            }
        }
    }

    fun clearImage() = _state.update { it.copy(imagePath = null) }

    /** Edit mode: takes back a Remove, so the picture the event has stays. */
    fun keepExistingImage() = _state.update { it.copy(imageRemoved = false) }

    /** Edit mode's "Remove": the event goes out with no picture at all. */
    fun removeExistingImage() = _state.update { it.copy(imagePath = null, imageRemoved = true) }

    fun save() {
        val snapshot = _state.value
        if (!snapshot.canSave) return
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            val outcome = runCatching {
                val address = if (editAddress != null) {
                    container.events.editEvent(
                        editAddress,
                        snapshot.toEdited(),
                        removeImage = snapshot.imageRemoved && snapshot.imagePath == null,
                    )
                    editAddress
                } else {
                    container.events.createEvent(snapshot.toDraft())
                }
                // The picture goes after the event, so an event with a picture
                // that will not upload is still an event people can turn up to.
                snapshot.imagePath?.let { path ->
                    runCatching { container.publisher.uploadEventImage(address, path) }
                }
                address
            }
            _state.update {
                outcome.fold(
                    onSuccess = { address -> it.copy(saving = false, savedAddress = address) },
                    onFailure = { failure ->
                        it.copy(saving = false, error = failure.message ?: "That event could not be saved.")
                    },
                )
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    companion object {
        /** How long a pasted page may take to read before the form says it could not. */
        const val PARSE_TIMEOUT_MS: Long = 5_000

        fun factory(application: Application, spotId: String?, editAddress: String? = null): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    AddEventViewModel(application, spotId, extras.createSavedStateHandle(), editAddress) as T
            }
    }
}

/**
 * The form as the event it will publish (decisions-v0.2 §13, §18a).
 *
 * Out here rather than inside the view model for the reason [rememberIn] is:
 * what has to hold -- a date alone means kind 31922, a date with times means
 * 31923, an end before the start is a session that runs past midnight -- is a
 * property of these fields, and a test should not need a container behind it
 * to say so.
 */
internal fun AddEventUiState.toDraft(): SpotEvent {
    val schedule = schedule(ZoneId.systemDefault())
    val spot = spot
    return SpotEvent(
        address = "",
        id = UUID.randomUUID().toString(),
        authorPubkey = "",
        title = title.trim(),
        whenIs = schedule,
        type = type,
        sports = SpotVocabulary.sports.filter { it in sports },
        // The vocabulary's order rather than the order the chips were
        // tapped in, so two hosts announcing the same night publish the
        // same tags and a rerun of the same event is the same record.
        audiences = EventVocabulary.audiences.filter { it in audiences },
        // Only a workshop has a topic (§22). Dropped rather than published if
        // the type was changed after it was picked: a jam filed under
        // "engineering" is a record nobody meant and a chip that lies.
        topic = topic?.takeIf { isWorkshop && it in EventVocabulary.topics },
        fundedBy = fundedBy.trim().takeIf { it.isNotEmpty() },
        weatherDependent = weather,
        spotId = spot?.id,
        // The `a` tag only means anything when somebody has published a
        // record for the spot; a seeded park nobody has touched has none.
        spotAddress = spot?.updatedBy?.let { author -> "${SkativeSpot.KIND}:$author:${spot.id}" },
        // The spot's cell, or the rider's own coarse one when they gave that
        // instead: without a `g` the event is in the diary but never on the
        // map, which is exactly the gap §18d's list named.
        geohash = geohash,
        prices = listOfNotNull(
            SpotPrice(priceLabel.trim().ifBlank { "Entry" }, priceAmount.trim(), priceCurrency)
                .takeIf { priceAmount.isNotBlank() },
        ),
        urls = listOfNotNull(url.trim().takeIf { it.isNotEmpty() }),
        description = description.trim(),
    )
}

/**
 * A new event defaults to next Saturday, which is when a park runs a jam.
 *
 * Next Saturday, not today: somebody filling this in on a Saturday is
 * almost certainly announcing the following one, and a date already in the
 * past by the time they finish typing is the one default that is useless.
 */
internal fun nextSaturday(): LocalDate {
    val today = LocalDate.now()
    val ahead = (java.time.DayOfWeek.SATURDAY.value - today.dayOfWeek.value + 7) % 7
    return today.plusDays(if (ahead == 0) 7L else ahead.toLong())
}

/**
 * The draft the form reads and writes: the real one for a new event, and in
 * edit mode a scratch one that is thrown away, so an edit can neither open on
 * the half-typed new event nor leave itself behind for the next one.
 */
internal fun eventDraftFor(handle: SavedStateHandle, editing: Boolean): FormDraft =
    FormDraft(if (editing) SavedStateHandle() else handle)

/**
 * The keys the add-event form's draft is written under.
 *
 * Out here rather than inside the view model so the round trip can be tested
 * without a container behind it: what has to hold is that the pair of
 * functions below are each other's inverse, and that is a property of the
 * two functions, not of the screen that calls them.
 */
internal object EventDraft {
    const val TITLE = "event.title"
    const val TYPE = "event.type"
    const val SPORTS = "event.sports"
    const val AUDIENCES = "event.audiences"
    const val TOPIC = "event.topic"
    const val FUNDED_BY = "event.fundedBy"
    const val WEATHER = "event.weather"
    const val WEATHER_TOUCHED = "event.weatherTouched"
    const val DATE = "event.date"
    const val LAST_DATE = "event.lastDate"
    const val TIMED = "event.timed"
    const val START_TIME = "event.startTime"
    const val END_TIME = "event.endTime"
    const val PRICE_LABEL = "event.priceLabel"
    const val PRICE_AMOUNT = "event.priceAmount"
    const val PRICE_CURRENCY = "event.priceCurrency"
    const val URL = "event.url"
    const val DESCRIPTION = "event.description"
}

/** Everything the rider typed or tapped, written where process death cannot reach it. */
internal fun AddEventUiState.rememberIn(draft: FormDraft) {
    draft.put(EventDraft.TITLE, title)
    draft.put(EventDraft.TYPE, type)
    draft.put(EventDraft.SPORTS, sports)
    draft.put(EventDraft.AUDIENCES, audiences)
    draft.putChoice(EventDraft.TOPIC, topic)
    draft.put(EventDraft.FUNDED_BY, fundedBy)
    draft.put(EventDraft.WEATHER, weatherDependent)
    draft.put(EventDraft.WEATHER_TOUCHED, weatherTouched)
    draft.put(EventDraft.DATE, date)
    draft.put(EventDraft.LAST_DATE, lastDate)
    draft.put(EventDraft.TIMED, timed)
    draft.put(EventDraft.START_TIME, startTime)
    draft.put(EventDraft.END_TIME, endTime)
    draft.put(EventDraft.PRICE_LABEL, priceLabel)
    draft.put(EventDraft.PRICE_AMOUNT, priceAmount)
    draft.put(EventDraft.PRICE_CURRENCY, priceCurrency)
    draft.put(EventDraft.URL, url)
    draft.put(EventDraft.DESCRIPTION, description)
}

/**
 * What a rebuilt view model starts from.
 *
 * An overlay, not a replacement: a key the draft has never held leaves the
 * receiver's value alone, so a first visit keeps the form's own defaults and
 * the suggestions its load makes.
 */
internal fun AddEventUiState.restoredFrom(draft: FormDraft): AddEventUiState = copy(
    title = draft.text(EventDraft.TITLE, title),
    type = draft.text(EventDraft.TYPE, type),
    sports = draft.chips(EventDraft.SPORTS, sports),
    audiences = draft.chips(EventDraft.AUDIENCES, audiences),
    topic = draft.choice(EventDraft.TOPIC, topic),
    fundedBy = draft.text(EventDraft.FUNDED_BY, fundedBy),
    weatherDependent = draft.flag(EventDraft.WEATHER, weatherDependent),
    weatherTouched = draft.flag(EventDraft.WEATHER_TOUCHED, weatherTouched),
    date = draft.text(EventDraft.DATE, date),
    lastDate = draft.text(EventDraft.LAST_DATE, lastDate),
    timed = draft.flag(EventDraft.TIMED, timed),
    startTime = draft.text(EventDraft.START_TIME, startTime),
    endTime = draft.text(EventDraft.END_TIME, endTime),
    priceLabel = draft.text(EventDraft.PRICE_LABEL, priceLabel),
    priceAmount = draft.text(EventDraft.PRICE_AMOUNT, priceAmount),
    priceCurrency = draft.text(EventDraft.PRICE_CURRENCY, priceCurrency),
    url = draft.text(EventDraft.URL, url),
    description = draft.text(EventDraft.DESCRIPTION, description),
)
