package dev.forgesworn.skative.ui.spots

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import dev.forgesworn.skative.core.Geohash
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotBrands
import dev.forgesworn.skative.core.SpotBuilders
import dev.forgesworn.skative.core.SpotCoaches
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.core.SpotSession
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.data.DeviceCell
import dev.forgesworn.skative.data.SkativeContainer
import dev.forgesworn.skative.ui.FormDraft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class SpotEditUiState(
    val loading: Boolean = true,
    val isNew: Boolean = false,
    val id: String = "",
    val name: String = "",
    val kind: String = SpotVocabulary.KIND_PARK,
    val sports: Set<String> = emptySet(),
    val features: Set<String> = emptySet(),
    val surface: String? = null,
    val access: String? = null,
    val status: String = SpotVocabulary.STATUS_UNKNOWN,
    val indoor: Boolean = false,
    val lit: Boolean = false,
    val areaM2: String = "",
    val hours: String = "",
    val website: String = "",
    /** §12's indoor-park fields: what it costs and what is on when. */
    val prices: List<SpotPrice> = emptyList(),
    val sessions: List<SpotSession> = emptyList(),
    val calendarUrl: String = "",
    val phone: String = "",
    val brands: String = "",
    /** The brand listings this shop stocks: spot ids, in the order shown (§17). */
    val carries: List<String> = emptyList(),
    /** What the brand picker's search box currently holds. Not part of the record. */
    val brandQuery: String = "",
    /** Every brand listing the device knows, for that picker. */
    val brandListings: List<Spot> = emptyList(),
    /** How a coach teaches: `1to1`, `group` (§21a). */
    val formats: Set<String> = emptySet(),
    /** How many riders a group session needs before it runs (§21a). Digits only. */
    val minRiders: String = "",
    /**
     * The ages a coach takes, comma-separated as they word it (§21a).
     *
     * Free text rather than chips, because coaches say "school years 3-6" and
     * "4-7" and a closed list would make half of them lie about who they take.
     */
    val ages: String = "",
    /** The spots a coach covers: spot ids, in the order shown (§21a). */
    val covers: List<String> = emptyList(),
    /** What the covered-spot picker's search box holds. Not part of the record. */
    val coverQuery: String = "",
    /** Every place on the device, for that picker. */
    val places: List<Spot> = emptyList(),
    /** The businesses that built this park: spot ids, in the order shown (§13). */
    val builtBy: List<String> = emptyList(),
    val builtYear: String = "",
    /** What the builder picker's search box currently holds. Not part of the record. */
    val builderQuery: String = "",
    /** Every builder and supplier the device knows, for that picker. */
    val businesses: List<Spot> = emptyList(),
    val description: String = "",
    val latitude: String = "",
    val longitude: String = "",
    val source: String = SpotVocabulary.SOURCE_USER,
    val sourceRef: String? = null,
    val locating: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val savedId: String? = null,
) {
    val canSave: Boolean get() = name.isNotBlank() && !saving

    /** A seeded spot has an upstream to send the correction to as well (§12). */
    val isSeeded: Boolean
        get() = source == SpotVocabulary.SOURCE_OSM || source == SpotVocabulary.SOURCE_CLASSIC

    /** Whether this listing is itself a business, which cannot have been built by one (§13). */
    val isBusiness: Boolean get() = SpotBuilders.isBusiness(kind)

    /** Whether the coach fields of §21a belong on this form at all. */
    val isCoach: Boolean get() = SpotCoaches.isCoach(kind)

    /** The spots already covered, resolved to listings so the row has a name. */
    val coversRows: List<Spot>
        get() = covers.mapNotNull { id -> places.firstOrNull { it.id == id } }

    /**
     * What the covered-spot picker offers: places matching the query, minus
     * the ones already ticked and minus this listing itself.
     *
     * Places only. A coach covering a brand or another coach is not a sentence
     * anybody meant, and offering it would be the form inviting the mistake.
     */
    val coverSuggestions: List<Spot>
        get() {
            val needle = coverQuery.trim()
            if (needle.isEmpty()) return emptyList()
            return places
                .filter {
                    it.id !in covers && it.id != id &&
                        it.name.contains(needle, ignoreCase = true) &&
                        !SpotBuilders.isBusiness(it.kind) &&
                        !SpotCoaches.isCoach(it.kind) &&
                        !SpotBrands.isBrand(it.kind)
                }
                .sortedBy { it.name.lowercase() }
                .take(COVER_SUGGESTIONS)
        }

    /** The brands already ticked, resolved to listings so the row has a name. */
    val carriesRows: List<Spot>
        get() = carries.mapNotNull { id -> brandListings.firstOrNull { it.id == id } }

    /**
     * What the brand picker offers: brands matching the query, minus the ones
     * already ticked, capped so a long list cannot push Save off the screen.
     */
    val brandSuggestions: List<Spot>
        get() {
            val needle = brandQuery.trim()
            if (needle.isEmpty()) return emptyList()
            return brandListings
                .filter { it.id !in carries && it.name.contains(needle, ignoreCase = true) }
                .sortedBy { it.name.lowercase() }
                .take(BRAND_SUGGESTIONS)
        }

    /** The businesses already credited, resolved to records so the row has a name. */
    val builtByRows: List<Spot>
        get() = builtBy.mapNotNull { id -> businesses.firstOrNull { it.id == id } }

    /**
     * What the picker offers: businesses matching the query, minus the ones
     * already credited, capped so a long list cannot push Save off the screen.
     */
    val builderSuggestions: List<Spot>
        get() {
            val needle = builderQuery.trim()
            if (needle.isEmpty()) return emptyList()
            return businesses
                .filter { it.id !in builtBy && it.name.contains(needle, ignoreCase = true) }
                .sortedBy { it.name.lowercase() }
                .take(BUILDER_SUGGESTIONS)
        }

    /** The OpenStreetMap "new note" URL, pre-aimed at this spot. */
    fun osmNoteUrl(): String? {
        val lat = latitude.trim().toDoubleOrNull() ?: return null
        val lon = longitude.trim().toDoubleOrNull() ?: return null
        return "https://www.openstreetmap.org/note/new#map=18/$lat/$lon"
    }

    private companion object {
        /** As many rows as a picker should put between the rider and the Save button. */
        const val BUILDER_SUGGESTIONS = 8

        /** The same cap for §17's brand picker, for the same reason. */
        const val BRAND_SUGGESTIONS = 8

        /** And for §21a's covered-spot picker. */
        const val COVER_SUGGESTIONS = 8
    }
}

/**
 * Editing a spot, and adding one (decisions-v0.2 §12).
 *
 * A save writes locally and queues a kind 30581. That record is public: there
 * is no visibility tier for a spot, because the point of a directory is that
 * somebody else can read it. What it never carries is where the *rider* is --
 * the geohash in it is the park's.
 *
 * On a seeded spot the screen also offers the OpenStreetMap note link.
 * Skative does not write to OSM: a note is a human asking a mapper, which is
 * how corrections are supposed to travel.
 */
class SpotEditViewModel(
    application: Application,
    private val spotId: String?,
    handle: SavedStateHandle,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)
    private val draft = FormDraft(handle)
    private val _state = MutableStateFlow(SpotEditUiState())
    val state: StateFlow<SpotEditUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val spot = spotId?.let { container.spots.spot(it) }
            // Merged rather than assigned: the businesses loader below runs in
            // its own coroutine and may have filled the picker's list already.
            val known = _state.value.businesses
            val knownBrands = _state.value.brandListings
            _state.value = if (spot == null) {
                SpotEditUiState(
                    loading = false,
                    isNew = true,
                    id = UUID.randomUUID().toString(),
                    businesses = known,
                    brandListings = knownBrands,
                    places = _state.value.places,
                )
            } else {
                SpotEditUiState(
                    businesses = known,
                    brandListings = knownBrands,
                    loading = false,
                    isNew = false,
                    id = spot.id,
                    name = spot.name,
                    kind = spot.kind,
                    sports = spot.sports.toSet(),
                    features = spot.features.toSet(),
                    surface = spot.surface,
                    access = spot.access,
                    status = spot.status,
                    indoor = spot.indoor == true,
                    lit = spot.lit == true,
                    areaM2 = spot.areaM2?.toString().orEmpty(),
                    hours = spot.hours.orEmpty(),
                    website = spot.website.orEmpty(),
                    prices = spot.prices,
                    sessions = spot.sessions,
                    calendarUrl = spot.calendarUrl.orEmpty(),
                    phone = spot.phone.orEmpty(),
                    brands = spot.brands.orEmpty(),
                    carries = spot.carries,
                    formats = spot.formats.toSet(),
                    minRiders = spot.minRiders?.toString().orEmpty(),
                    ages = spot.ages.joinToString(", "),
                    covers = spot.covers,
                    places = _state.value.places,
                    builtBy = spot.builtBy,
                    builtYear = spot.builtYear?.toString().orEmpty(),
                    description = spot.description.orEmpty(),
                    latitude = spot.coordinates()?.first?.toString().orEmpty(),
                    longitude = spot.coordinates()?.second?.toString().orEmpty(),
                    source = spot.source,
                    sourceRef = spot.sourceRef,
                )
            }
            // The draft goes on *after* the record, and the writer starts
            // after both. On a form that has never been left the draft is
            // empty and every fallback is the loaded value, so an edit opens
            // on the spot as it is; on one coming back from process death the
            // rider's half-typed correction is what wins.
            _state.update(::restore)
            _state.collect(::remember)
        }
        // The picker searches what is already on the device; the builders seed
        // may not have landed in this APK, and an empty list is then the
        // honest answer rather than an error.
        viewModelScope.launch {
            container.spots.observeBusinesses().collect { businesses ->
                _state.update { it.copy(businesses = businesses) }
            }
        }
        // The same for §17's brands. The brands seed may not have landed in
        // this APK either, and an empty picker is then the honest answer --
        // the free-text field below it still takes any name.
        viewModelScope.launch {
            container.spots.observeBrands().collect { brands ->
                _state.update { it.copy(brandListings = brands) }
            }
        }
        // And the whole directory, for §21a's "spots covered" picker. The
        // coach names the parks they actually turn up at, so the picker has to
        // offer parks -- there is no narrower query that would.
        viewModelScope.launch {
            container.spots.observeSpots().collect { spots ->
                _state.update { it.copy(places = spots) }
            }
        }
    }

    fun onName(value: String) = _state.update { it.copy(name = value) }
    fun onKind(value: String) = _state.update { it.copy(kind = value) }
    fun onSurface(value: String?) = _state.update { it.copy(surface = value) }
    fun onAccess(value: String?) = _state.update { it.copy(access = value) }
    fun onStatus(value: String) = _state.update { it.copy(status = value) }
    fun onIndoor(value: Boolean) = _state.update { it.copy(indoor = value) }
    fun onLit(value: Boolean) = _state.update { it.copy(lit = value) }
    fun onArea(value: String) = _state.update { it.copy(areaM2 = value.filter { c -> c.isDigit() }) }
    fun onHours(value: String) = _state.update { it.copy(hours = value) }
    fun onWebsite(value: String) = _state.update { it.copy(website = value) }
    fun onCalendarUrl(value: String) = _state.update { it.copy(calendarUrl = value) }
    fun onPhone(value: String) = _state.update { it.copy(phone = value) }
    fun onBrands(value: String) = _state.update { it.copy(brands = value) }

    // ---- what a shop stocks (§17) ---------------------------------------

    fun onBrandQuery(value: String) = _state.update { it.copy(brandQuery = value) }

    /** Ticks a brand. Ticking the same one twice is a no-op, not a duplicate row. */
    fun addCarriedBrand(brandId: String) = _state.update {
        if (brandId in it.carries) it else it.copy(carries = it.carries + brandId, brandQuery = "")
    }

    fun removeCarriedBrand(brandId: String) = _state.update { it.copy(carries = it.carries - brandId) }

    // ---- how a coach teaches (§21a) --------------------------------------

    fun toggleFormat(format: String) = _state.update {
        it.copy(formats = if (format in it.formats) it.formats - format else it.formats + format)
    }

    fun onMinRiders(value: String) = _state.update {
        it.copy(minRiders = value.filter { c -> c.isDigit() }.take(2))
    }

    fun onAges(value: String) = _state.update { it.copy(ages = value) }

    fun onCoverQuery(value: String) = _state.update { it.copy(coverQuery = value) }

    /** Adds a covered spot. Adding the same one twice is a no-op, not a duplicate row. */
    fun addCoveredSpot(id: String) = _state.update {
        if (id in it.covers) it else it.copy(covers = it.covers + id, coverQuery = "")
    }

    fun removeCoveredSpot(id: String) = _state.update { it.copy(covers = it.covers - id) }

    // ---- who built it (§13) ---------------------------------------------

    fun onBuilderQuery(value: String) = _state.update { it.copy(builderQuery = value) }

    /** Credits a business. Adding the same one twice is a no-op, not a duplicate row. */
    fun addBuilder(spotId: String) = _state.update {
        if (spotId in it.builtBy) it else it.copy(builtBy = it.builtBy + spotId, builderQuery = "")
    }

    fun removeBuilder(spotId: String) = _state.update { it.copy(builtBy = it.builtBy - spotId) }

    /** Digits only: a year is typed on a phone keyboard and a stray letter is a typo. */
    fun onBuiltYear(value: String) = _state.update {
        it.copy(builtYear = value.filter { c -> c.isDigit() }.take(4))
    }

    // ---- prices and sessions (§12) ---------------------------------------

    fun addPrice() = _state.update {
        it.copy(prices = it.prices + SpotPrice(label = "", amount = "", currency = "GBP"))
    }

    fun onPrice(index: Int, price: SpotPrice) = _state.update {
        it.copy(prices = it.prices.mapIndexed { at, existing -> if (at == index) price else existing })
    }

    fun removePrice(index: Int) = _state.update {
        it.copy(prices = it.prices.filterIndexed { at, _ -> at != index })
    }

    /** A new row starts on Saturday morning, which is when a park runs a session. */
    fun addSession() = _state.update {
        it.copy(sessions = it.sessions + SpotSession(weekday = 6, start = "10:00", end = "12:00"))
    }

    fun onSession(index: Int, session: SpotSession) = _state.update {
        it.copy(sessions = it.sessions.mapIndexed { at, existing -> if (at == index) session else existing })
    }

    fun removeSession(index: Int) = _state.update {
        it.copy(sessions = it.sessions.filterIndexed { at, _ -> at != index })
    }

    fun toggleSessionSport(index: Int, sport: String) = _state.update { state ->
        state.copy(
            sessions = state.sessions.mapIndexed { at, session ->
                if (at != index) {
                    session
                } else {
                    session.copy(
                        sports = if (sport in session.sports) session.sports - sport else session.sports + sport,
                    )
                }
            },
        )
    }
    fun onDescription(value: String) = _state.update { it.copy(description = value) }
    fun onLatitude(value: String) = _state.update { it.copy(latitude = value) }
    fun onLongitude(value: String) = _state.update { it.copy(longitude = value) }

    fun toggleSport(sport: String) = _state.update {
        it.copy(sports = if (sport in it.sports) it.sports - sport else it.sports + sport)
    }

    fun toggleFeature(feature: String) = _state.update {
        it.copy(features = if (feature in it.features) it.features - feature else it.features + feature)
    }

    /**
     * Pastes a "51.5063, -0.1156" from a maps app into the two fields.
     *
     * Typing coordinates by hand on a phone is miserable and getting one digit
     * wrong puts a spot in a field two counties away, so the pair is accepted
     * whole in whatever punctuation the source used.
     */
    fun onPastedCoordinates(text: String): Boolean {
        val parts = text.trim().split(',', ' ', ';').filter { it.isNotBlank() }
        if (parts.size < 2) return false
        val lat = parts[0].toDoubleOrNull() ?: return false
        val lon = parts[1].toDoubleOrNull() ?: return false
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
        _state.update { it.copy(latitude = lat.toString(), longitude = lon.toString()) }
        return true
    }

    fun useMyLocation(granted: Boolean) {
        if (!granted) {
            _state.update { it.copy(error = "Without location, paste the coordinates instead.") }
            return
        }
        _state.update { it.copy(locating = true) }
        viewModelScope.launch {
            // The record is published, so the phone's fix goes in no finer
            // than a district (§4); the rider can drag or type the exact spot.
            val geohash = DeviceCell.storable(CoarseLocation.geohash(getApplication()))
            val decoded = geohash?.let { Geohash.decode(it) }
            _state.update {
                if (decoded == null) {
                    it.copy(locating = false, error = "No location fix yet. Try again, or paste the coordinates.")
                } else {
                    it.copy(
                        locating = false,
                        latitude = decoded.latitude.toString(),
                        longitude = decoded.longitude.toString(),
                    )
                }
            }
        }
    }

    fun save() {
        val snapshot = _state.value
        if (!snapshot.canSave) return
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            val outcome = runCatching { container.spots.saveEdit(snapshot.toSpot()) }
            _state.update {
                outcome.fold(
                    onSuccess = { id -> it.copy(saving = false, savedId = id) },
                    onFailure = { failure ->
                        it.copy(saving = false, error = failure.message ?: "That spot could not be saved.")
                    },
                )
            }
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    private fun SpotEditUiState.toSpot(): Spot {
        val lat = latitude.trim().toDoubleOrNull()
        val lon = longitude.trim().toDoubleOrNull()
        val geohash = if (lat != null && lon != null) {
            Geohash.encode(lat, lon, Geohash.SPOT_PRECISION)
        } else {
            null
        }
        return Spot(
            id = id,
            name = name.trim(),
            geohash = geohash,
            precision = geohash?.length ?: 0,
            kind = kind,
            latitude = lat,
            longitude = lon,
            sports = SpotVocabulary.sports.filter { it in sports },
            features = SpotVocabulary.features.filter { it in features },
            surface = surface,
            areaM2 = areaM2.toIntOrNull()?.takeIf { it > 0 },
            indoor = indoor,
            lit = lit,
            access = access,
            hours = hours.trim().takeIf { it.isNotEmpty() },
            website = website.trim().takeIf { it.isNotEmpty() },
            // A price with no label or no amount is a half-typed row, not a
            // price, and publishing it would put an empty line on a stranger's
            // screen.
            prices = prices.filter { it.label.isNotBlank() && it.amount.isNotBlank() },
            sessions = sessions.filter { TIME.matches(it.start) && TIME.matches(it.end) && it.weekday in 1..7 },
            calendarUrl = calendarUrl.trim().takeIf { it.isNotEmpty() },
            phone = phone.trim().takeIf { it.isNotEmpty() },
            brands = brands.trim().takeIf { it.isNotEmpty() },
            // Only a shop stocks brands. If the kind was changed after
            // ticking, the stock is dropped rather than published: a park
            // that "carries" a deck company is a record nobody meant.
            carries = if (kind == SpotVocabulary.KIND_SHOP) carries else emptyList(),
            // A business is not built by a business, so the credit is dropped
            // rather than published if the kind was changed after tagging.
            builtBy = if (SpotBuilders.isBusiness(kind)) emptyList() else builtBy,
            builtYear = builtYear.toIntOrNull()?.takeIf { it in PLAUSIBLE_YEARS },
            // Only a coach teaches. Dropped rather than published if the kind
            // was changed after the fields were filled in, exactly as a shop's
            // stock is: a park with a minimum group size is a record nobody
            // meant, and it would filter as a coach on somebody else's screen.
            formats = if (isCoach) SpotVocabulary.formats.filter { it in formats } else emptyList(),
            minRiders = if (isCoach) minRiders.toIntOrNull()?.takeIf { it > 0 } else null,
            ages = if (isCoach) ages.split(',').map { it.trim() }.filter { it.isNotEmpty() } else emptyList(),
            covers = if (isCoach) covers else emptyList(),
            description = description.trim().takeIf { it.isNotEmpty() },
            status = status,
            source = source,
            sourceRef = sourceRef,
        )
    }

    /** What a rebuilt view model puts back over the record it just loaded. */
    private fun restore(state: SpotEditUiState): SpotEditUiState = state.copy(
        name = draft.text(NAME, state.name),
        kind = draft.text(KIND, state.kind),
        sports = draft.chips(SPORTS, state.sports),
        features = draft.chips(FEATURES, state.features),
        surface = draft.choice(SURFACE, state.surface),
        access = draft.choice(ACCESS, state.access),
        status = draft.text(STATUS, state.status),
        indoor = draft.flag(INDOOR, state.indoor),
        lit = draft.flag(LIT, state.lit),
        areaM2 = draft.text(AREA, state.areaM2),
        hours = draft.text(HOURS, state.hours),
        website = draft.text(WEBSITE, state.website),
        calendarUrl = draft.text(CALENDAR, state.calendarUrl),
        phone = draft.text(PHONE, state.phone),
        brands = draft.text(BRANDS, state.brands),
        formats = draft.chips(FORMATS, state.formats),
        minRiders = draft.text(MIN_RIDERS, state.minRiders),
        ages = draft.text(AGES, state.ages),
        builtYear = draft.text(BUILT_YEAR, state.builtYear),
        description = draft.text(DESCRIPTION, state.description),
        latitude = draft.text(LATITUDE, state.latitude),
        longitude = draft.text(LONGITUDE, state.longitude),
    )

    private fun remember(state: SpotEditUiState) {
        draft.put(NAME, state.name)
        draft.put(KIND, state.kind)
        draft.put(SPORTS, state.sports)
        draft.put(FEATURES, state.features)
        draft.putChoice(SURFACE, state.surface)
        draft.putChoice(ACCESS, state.access)
        draft.put(STATUS, state.status)
        draft.put(INDOOR, state.indoor)
        draft.put(LIT, state.lit)
        draft.put(AREA, state.areaM2)
        draft.put(HOURS, state.hours)
        draft.put(WEBSITE, state.website)
        draft.put(CALENDAR, state.calendarUrl)
        draft.put(PHONE, state.phone)
        draft.put(BRANDS, state.brands)
        draft.put(FORMATS, state.formats)
        draft.put(MIN_RIDERS, state.minRiders)
        draft.put(AGES, state.ages)
        draft.put(BUILT_YEAR, state.builtYear)
        draft.put(DESCRIPTION, state.description)
        draft.put(LATITUDE, state.latitude)
        draft.put(LONGITUDE, state.longitude)
    }

    companion object {
        private const val NAME = "spot.name"
        private const val KIND = "spot.kind"
        private const val SPORTS = "spot.sports"
        private const val FEATURES = "spot.features"
        private const val SURFACE = "spot.surface"
        private const val ACCESS = "spot.access"
        private const val STATUS = "spot.status"
        private const val INDOOR = "spot.indoor"
        private const val LIT = "spot.lit"
        private const val AREA = "spot.areaM2"
        private const val HOURS = "spot.hours"
        private const val WEBSITE = "spot.website"
        private const val CALENDAR = "spot.calendarUrl"
        private const val PHONE = "spot.phone"
        private const val BRANDS = "spot.brands"
        private const val FORMATS = "spot.formats"
        private const val MIN_RIDERS = "spot.minRiders"
        private const val AGES = "spot.ages"
        private const val BUILT_YEAR = "spot.builtYear"
        private const val DESCRIPTION = "spot.description"
        private const val LATITUDE = "spot.latitude"
        private const val LONGITUDE = "spot.longitude"

        /** `HH:MM`, which is the only spelling a session tag carries (§12). */
        private val TIME = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$")

        /**
         * The years a park may plausibly have opened in, matching
         * [dev.forgesworn.skative.protocol.BuiltBy.PLAUSIBLE_YEARS].
         *
         * A half-typed "19" is dropped rather than saved: publishing a park
         * built in the year 19 is worse than publishing one with no year.
         */
        private val PLAUSIBLE_YEARS: IntRange = 1900..2100

        fun factory(application: Application, spotId: String?): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
                    SpotEditViewModel(application, spotId, extras.createSavedStateHandle()) as T
            }
    }
}
