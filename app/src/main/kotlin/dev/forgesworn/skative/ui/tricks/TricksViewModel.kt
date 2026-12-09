package dev.forgesworn.skative.ui.tricks

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.forgesworn.skative.core.GoalFact
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickListFilter
import dev.forgesworn.skative.core.TrickListGrouping
import dev.forgesworn.skative.core.TrickStatuses
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn

/**
 * Every trick of a sport with where the rider is at on it (§41): the claims,
 * the goals and the in-the-bag rule from the stores the Bag already reads,
 * run through [TrickStatuses] and grouped by [TrickListGrouping]. No new data.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TricksViewModel(
    application: Application,
    initialSport: Sport,
) : AndroidViewModel(application) {

    private val container = SkativeContainer.get(application)

    private val sport = MutableStateFlow(initialSport)
    private val filter = MutableStateFlow(TrickListFilter.ALL)

    val state: StateFlow<TricksUiState> = sport
        .flatMapLatest { current ->
            combine(
                container.scrapbook.observeClaims(current),
                container.scrapbook.observeGoals(current),
                container.progressionPreferences.settings,
                filter,
            ) { claims, goals, settings, selected ->
                val catalogue = container.catalogue.catalogue(current)
                val rows = TrickStatuses.forSport(
                    catalogue,
                    claims.map { it.toFact() },
                    goals.map { GoalFact(it.trickId, it.contextId, it.createdAt) },
                    settings,
                )
                TricksUiState(
                    sport = current,
                    filter = selected,
                    groups = TrickListGrouping.group(rows, selected),
                    loading = false,
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TricksUiState(sport = initialSport))

    fun selectSport(next: Sport) {
        sport.value = next
    }

    fun selectFilter(next: TrickListFilter) {
        filter.value = next
    }

    companion object {
        fun factory(application: Application, sport: Sport): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    TricksViewModel(application, sport) as T
            }
    }
}
