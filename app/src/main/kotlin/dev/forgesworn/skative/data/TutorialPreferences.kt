package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.core.TutorialSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.tutorialDataStore by riderPreferencesDataStore(name = "skative_tutorials")

/**
 * Settings > "Play tutorials inside Skative" (§32c): whether a tutorial opens
 * in Skative's own player rather than in YouTube. **Off until the rider turns
 * it on.** A light preference, not in the backup.
 */
class TutorialPreferences(private val context: Context) {

    private val playInAppKey = booleanPreferencesKey("play_in_app")

    val settings: Flow<TutorialSettings> = context.tutorialDataStore.data.map {
        TutorialSettings(playInApp = it[playInAppKey] ?: false)
    }

    suspend fun setPlayInApp(on: Boolean) {
        context.tutorialDataStore.edit { it[playInAppKey] = on }
    }
}
