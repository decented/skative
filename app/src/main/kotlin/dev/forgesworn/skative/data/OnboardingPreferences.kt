package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.core.Sport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by riderPreferencesDataStore(name = "skative_prefs")

/**
 * The rider's onboarding choice: which sports are enabled. Persisted with
 * Preferences DataStore so it survives process death without a database.
 */
class OnboardingPreferences(private val context: Context) {

    private object Keys {
        val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val ENABLED_SPORTS = stringSetPreferencesKey("enabled_sports")
        val VISIBILITY_EXPLAINER_SHOWN = booleanPreferencesKey("visibility_explainer_shown")
    }

    val onboardingComplete: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.ONBOARDING_COMPLETE] ?: false
    }

    val enabledSports: Flow<Set<Sport>> = context.dataStore.data.map { prefs ->
        val ids = prefs[Keys.ENABLED_SPORTS] ?: emptySet()
        ids.mapNotNull { id -> Sport.entries.firstOrNull { it.id == id } }.toSet()
    }

    /**
     * Whether the one-screen "Private / Friends / Public" explainer (spec §32,
     * decisions-v0.2 §4) has been shown. Its own key rather than a second
     * meaning read off [onboardingComplete], so it runs exactly once, right
     * after sports are chosen, whatever else happens to that flag later.
     */
    val visibilityExplainerShown: Flow<Boolean> = context.dataStore.data.map { prefs ->
        prefs[Keys.VISIBILITY_EXPLAINER_SHOWN] ?: false
    }

    /**
     * Changes which sports are on, from Settings.
     *
     * Deliberately does **not** touch [onboardingComplete]. It used to be
     * written as `sports.isNotEmpty()`, so a rider turning their last sport
     * off in Settings was thrown back into first-run onboarding with no way
     * out but to pick one -- Settings could ask a question the rider was not
     * allowed to answer "none" to. Zero sports is a legitimate state, and the
     * Bag's empty state is what handles it.
     */
    suspend fun setEnabledSports(sports: Set<Sport>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ENABLED_SPORTS] = sports.map { it.id }.toSet()
        }
    }

    /**
     * The end of onboarding, and the only thing that sets [onboardingComplete].
     *
     * Onboarding is a thing that happened once, not a description of the
     * current sports list.
     */
    suspend fun completeOnboarding(sports: Set<Sport>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ENABLED_SPORTS] = sports.map { it.id }.toSet()
            prefs[Keys.ONBOARDING_COMPLETE] = true
        }
    }

    suspend fun setVisibilityExplainerShown() {
        context.dataStore.edit { prefs -> prefs[Keys.VISIBILITY_EXPLAINER_SHOWN] = true }
    }
}
