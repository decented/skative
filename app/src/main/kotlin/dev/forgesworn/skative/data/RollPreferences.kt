package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.media.roll.RollQuality
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.rollDataStore by riderPreferencesDataStore(name = "skative_roll")

/**
 * What the roll recorder opens with (decisions-v0.2 §16): the window the rider
 * last used and the resolution they last chose. Both are remembered because a
 * rider who films at 720p with a 45 s window does it every time, and setting
 * it again at the top of every session is a tax on the feature working at all.
 */
class RollPreferences(private val context: Context) {

    private object Keys {
        val WINDOW_SECONDS = intPreferencesKey("roll_window_seconds")
        val CUSTOM_WINDOW_SECONDS = intPreferencesKey("roll_custom_window_seconds")
        val QUALITY = stringPreferencesKey("roll_quality")
        val KEEP_TAKE = booleanPreferencesKey("roll_keep_take_in_gallery")
        val CAMERA_ASKED = booleanPreferencesKey("roll_camera_asked")
        val MIC_ASKED = booleanPreferencesKey("roll_mic_asked")
    }

    /**
     * The window the roll opens with. A range check, not membership in
     * [WINDOWS] (§25k): a custom length is a valid, non-preset value on
     * purpose, and a stored 60 from a build before the presets changed is
     * still in range and stays valid rather than snapping to the default.
     */
    val windowSeconds: Flow<Int> = context.rollDataStore.data.map { preferences ->
        preferences[Keys.WINDOW_SECONDS]?.takeIf { it in MIN_WINDOW_SECONDS..MAX_WINDOW_SECONDS }
            ?: DEFAULT_WINDOW_SECONDS
    }

    /**
     * The rider's last custom length (§25k), kept apart from [windowSeconds]
     * so the Custom chip can still show and re-offer it after the rider has
     * since tapped back to a preset. `null` until a custom length has ever
     * been set.
     */
    val customWindowSeconds: Flow<Int?> = context.rollDataStore.data.map { preferences ->
        preferences[Keys.CUSTOM_WINDOW_SECONDS]?.takeIf { it in MIN_WINDOW_SECONDS..MAX_WINDOW_SECONDS }
    }

    val quality: Flow<RollQuality> = context.rollDataStore.data.map { preferences ->
        preferences[Keys.QUALITY]?.let { name -> RollQuality.entries.firstOrNull { it.name == name } }
            ?: RollQuality.P1080
    }

    suspend fun setWindowSeconds(seconds: Int) {
        context.rollDataStore.edit { it[Keys.WINDOW_SECONDS] = seconds }
    }

    /**
     * Remembers a custom length (§25k), in range only -- a value outside
     * 5..120 is a caller bug, not a rider input to be clamped and forgotten.
     */
    suspend fun setCustomWindowSeconds(seconds: Int) {
        require(seconds in MIN_WINDOW_SECONDS..MAX_WINDOW_SECONDS) {
            "custom window seconds out of range: $seconds"
        }
        context.rollDataStore.edit { it[Keys.CUSTOM_WINDOW_SECONDS] = seconds }
    }

    suspend fun setQuality(quality: RollQuality) {
        context.rollDataStore.edit { it[Keys.QUALITY] = quality.name }
    }

    /**
     * Whether a take is copied into the rider's gallery when the clip cut out
     * of it is saved (decisions-v0.2 §25m).
     *
     * False by default, which is §25m's whole point: the roll's window and the
     * clip trimmed out of it are the same footage twice, and the rider who
     * wants both says so. Remembered, because a filmer who keeps their takes
     * keeps all of them and a rider who does not never thinks about it again.
     */
    val keepTakeInGallery: Flow<Boolean> = context.rollDataStore.data.map { preferences ->
        preferences[Keys.KEEP_TAKE] ?: false
    }

    suspend fun setKeepTakeInGallery(keep: Boolean) {
        context.rollDataStore.edit { it[Keys.KEEP_TAKE] = keep }
    }

    /**
     * Whether the roll screen has already put the camera dialog in front of
     * this rider, ever (bug sweep 2026-09-15, review round 6, "the roll
     * screen's permission ask is once per screen entry, not once ever").
     *
     * Kept apart from [micAsked] (review round 6 follow-up): the two
     * permissions are not always asked together -- a rider who granted the
     * camera on install and only ever saw the mic dialog would, under one
     * shared flag, have the camera's ask silently marked "done" too. Then a
     * later camera revocation in Settings would never be re-asked for,
     * because the shared flag was already true. Mirrors
     * [dev.forgesworn.skative.data.SpotPreferences]'s "location asked"
     * flags: a denied grant reads the same as one never asked for, so this
     * is what stops a refusal from being re-attempted on every visit once
     * Android has already stopped showing the dialog for it.
     */
    suspend fun cameraAsked(): Boolean =
        context.rollDataStore.data.first()[Keys.CAMERA_ASKED] ?: false

    suspend fun setCameraAsked() {
        context.rollDataStore.edit { it[Keys.CAMERA_ASKED] = true }
    }

    /** [cameraAsked]'s counterpart for the mic, tracked and set independently. */
    suspend fun micAsked(): Boolean =
        context.rollDataStore.data.first()[Keys.MIC_ASKED] ?: false

    suspend fun setMicAsked() {
        context.rollDataStore.edit { it[Keys.MIC_ASKED] = true }
    }

    companion object {
        /**
         * §16's presets, in the order the chips are drawn. §25k dropped the
         * longest (60) and put a new shortest (10) at the front: 10 is the
         * length of a trick and its run-up, and the row only has room for so
         * many chips.
         */
        val WINDOWS = listOf(10, 15, 20, 30, 45)

        const val DEFAULT_WINDOW_SECONDS = 20

        /** §25k's custom chip: the range a hand-entered window is clamped to. */
        const val MIN_WINDOW_SECONDS = 5
        const val MAX_WINDOW_SECONDS = 120
    }
}
