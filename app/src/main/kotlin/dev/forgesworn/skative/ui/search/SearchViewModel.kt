package dev.forgesworn.skative.ui.search

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.SearchIndex
import dev.forgesworn.skative.core.SearchResults
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SearchableSpot
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** One of the rider's clips in Search's row of cards. */
/** What the screen shows: [results], and the [query] they were found by. */
data class SearchShown(val query: String, val results: SearchResults)

data class SearchClipUi(
    val claimId: String,
    val title: String,
    val subtitle: String,
    val stickerPath: String,
    val outcome: Outcome,
)

/**
 * Full-screen search across every sport's catalogue, spots and the rider's
 * own claims (spec §34).
 */
class SearchViewModel(
    application: Application,
    private val enabledSports: List<Sport>,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow(SearchShown("", SearchResults.EMPTY))

    /**
     * The results on screen, with the query they answer (B2 review P3-1).
     * One value, so a card tapped in the frame a new character was typed
     * opens the player on the query its row was found by, not the newer one.
     */
    val results: StateFlow<SearchShown> = _results.asStateFlow()

    private val _clips = MutableStateFlow<Map<String, SearchClipUi>>(emptyMap())

    /** What the "Your clips" cards show, by claim id. */
    val clips: StateFlow<Map<String, SearchClipUi>> = _clips.asStateFlow()

    init {
        viewModelScope.launch {
            val catalogues: Map<Sport, Catalogue> = enabledSports.associateWith { container.catalogue.catalogue(it) }
            combine(
                _query,
                container.scrapbook.observeSpots(),
                container.scrapbook.observeAllClaims(),
            ) { query, spots, claims -> Triple(query, spots, claims) }
                .collect { (query, spots, claims) ->
                    val searchableSpots = spots.map { SearchableSpot(id = it.id, name = it.name) }
                    // The player finds the same clips from the same claims ([SearchShelves]).
                    val searchableClaims = SearchShelves.searchable(claims)
                    _results.value = SearchShown(query, SearchIndex.search(catalogues, searchableSpots, searchableClaims, query))
                    _clips.value = claims.associate { detail ->
                        detail.claim.id to SearchClipUi(
                            claimId = detail.claim.id,
                            title = detail.claim.label,
                            subtitle = detail.claim.sport.displayName,
                            stickerPath = container.mediaStorage.stickerFile(detail.claim.clipId).absolutePath,
                            outcome = detail.claim.outcome,
                        )
                    }
                }
        }
    }

    fun setQuery(query: String) {
        _query.value = query
    }

    companion object {
        fun factory(application: Application, enabledSports: List<Sport>): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    SearchViewModel(application, enabledSports) as T
            }
    }
}
