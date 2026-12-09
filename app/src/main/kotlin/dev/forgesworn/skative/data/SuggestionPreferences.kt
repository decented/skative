package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.core.HiddenSuggestions
import dev.forgesworn.skative.social.SuggestionMutes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.suggestionDataStore by riderPreferencesDataStore(name = "skative_suggestions")

/**
 * What the rider said "not for me" to on the Bag's suggestions: tricks and
 * contexts (obstacles) that never come back as suggestions, per sport, and
 * the friends whose trick suggestions they have muted (§36b), per rider.
 *
 * Deliberately not in the backup: a light preference that is easy to set
 * again.
 */
class SuggestionPreferences(private val context: Context) : SuggestionMutes {

    private fun tricksKey(sportId: String) = stringSetPreferencesKey("hidden_tricks_$sportId")
    private fun contextsKey(sportId: String) = stringSetPreferencesKey("hidden_contexts_$sportId")

    fun hidden(sportId: String): Flow<HiddenSuggestions> = context.suggestionDataStore.data.map { it.hiddenFor(sportId) }

    /** How many tricks and contexts are hidden, across every sport, for Settings. */
    val hiddenCount: Flow<Int> = context.suggestionDataStore.data.map { preferences ->
        preferences.asMap().entries.sumOf { (key, value) ->
            if (key.name.startsWith(TRICKS_PREFIX) || key.name.startsWith(CONTEXTS_PREFIX)) (value as? Set<*>)?.size ?: 0 else 0
        }
    }

    // ---- friends muted for suggestions (§36b) -------------------------------

    private fun mutedKey(ownerPubkey: String) = stringSetPreferencesKey("muted_suggesters_${ownerPubkey.lowercase()}")

    /**
     * The friends [ownerPubkey] has muted for trick suggestions, as lower-case
     * pubkeys. Keyed by the logged-in rider, so a second login on the phone
     * has a mute list of its own.
     */
    override fun mutedSuggesters(ownerPubkey: String): Flow<Set<String>> =
        context.suggestionDataStore.data.map { it[mutedKey(ownerPubkey)].orEmpty() }

    override suspend fun muteSuggester(ownerPubkey: String, suggesterPubkey: String) =
        editSet(mutedKey(ownerPubkey)) { it + suggesterPubkey.lowercase() }

    override suspend fun unmuteSuggester(ownerPubkey: String, suggesterPubkey: String) =
        editSet(mutedKey(ownerPubkey)) { it - suggesterPubkey.lowercase() }

    suspend fun hideTrick(sportId: String, trickId: String) = editSet(tricksKey(sportId)) { it + trickId }

    suspend fun unhideTrick(sportId: String, trickId: String) = editSet(tricksKey(sportId)) { it - trickId }

    suspend fun hideContext(sportId: String, contextId: String) = editSet(contextsKey(sportId)) { it + contextId }

    suspend fun unhideContext(sportId: String, contextId: String) = editSet(contextsKey(sportId)) { it - contextId }

    /** Brings back everything hidden for one sport. */
    suspend fun clear(sportId: String) {
        context.suggestionDataStore.edit {
            it.remove(tricksKey(sportId))
            it.remove(contextsKey(sportId))
        }
    }

    /**
     * Brings back every hidden trick and context, for every sport.
     *
     * Leaves the friends muted for suggestions alone: a reset of tricks the
     * rider said "not for me" to should not quietly unmute a person.
     */
    suspend fun clearAll() {
        context.suggestionDataStore.edit { preferences ->
            preferences.asMap().keys
                .filter { it.name.startsWith(TRICKS_PREFIX) || it.name.startsWith(CONTEXTS_PREFIX) }
                .forEach { preferences.remove(it) }
        }
    }

    private suspend fun editSet(key: Preferences.Key<Set<String>>, change: (Set<String>) -> Set<String>) {
        context.suggestionDataStore.edit { preferences ->
            val next = change(preferences[key].orEmpty())
            if (next.isEmpty()) preferences.remove(key) else preferences[key] = next
        }
    }

    private fun Preferences.hiddenFor(sportId: String) = HiddenSuggestions(
        trickIds = this[tricksKey(sportId)].orEmpty(),
        contextIds = this[contextsKey(sportId)].orEmpty(),
    )

    private companion object {
        const val TRICKS_PREFIX = "hidden_tricks_"
        const val CONTEXTS_PREFIX = "hidden_contexts_"
    }
}
