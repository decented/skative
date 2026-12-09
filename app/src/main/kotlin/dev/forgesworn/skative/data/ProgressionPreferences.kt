package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.core.ProgressionSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.progressionDataStore by riderPreferencesDataStore(name = "skative_progression")

/**
 * How many distinct landed clips put a trick in the bag (decisions-v0.2 §3).
 *
 * Three is the default because it is the number the rule was written around,
 * but it is a matter of taste rather than of truth: a rider learning a trick
 * a week wants two, and one filming every night wants five. Kept out of range
 * on read as well as on write, so a hand-edited preferences file cannot put
 * the whole bag permanently out of reach.
 */
class ProgressionPreferences(private val context: Context) {

    private object Keys {
        val IN_THE_BAG_COUNT = intPreferencesKey("in_the_bag_count")
    }

    val inTheBagCount: Flow<Int> = context.progressionDataStore.data.map { preferences ->
        preferences[Keys.IN_THE_BAG_COUNT]?.takeIf { it in CHOICES } ?: ProgressionSettings.DEFAULT_IN_THE_BAG_COUNT
    }

    /** The whole rule, ready to hand to `ProgressionRules`, `Milestones` or `Recommendations`. */
    val settings: Flow<ProgressionSettings> = inTheBagCount.map { ProgressionSettings(inTheBagCount = it) }

    suspend fun setInTheBagCount(count: Int) {
        val clamped = count.coerceIn(CHOICES.first, CHOICES.last)
        context.progressionDataStore.edit { it[Keys.IN_THE_BAG_COUNT] = clamped }
    }

    companion object {
        /** §3's range, and the order the segmented choice is drawn in. */
        val CHOICES = 2..5
    }
}
