package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.core.DirectoryLocation
import dev.forgesworn.skative.core.DirectorySource
import kotlinx.coroutines.flow.first

private val Context.spotDataStore by riderPreferencesDataStore(name = "skative_spots")

/**
 * What the spots directory remembers between launches: which install's seed
 * files have already been loaded, whether each tab has already made its one
 * automatic ask for coarse location, and the area the rider chose (§46).
 *
 * Keyed on the package's `lastUpdateTime` rather than a version code, because
 * during dogfooding the version code does not move and the seed files do -- a
 * fresh `adb install -r` has to reload them, and nothing else should.
 */
class SpotPreferences(private val context: Context) {

    private object Keys {
        val SEEDED_INSTALL = longPreferencesKey("spots_seeded_install")
        val EVENTS_LOCATION_ASKED = booleanPreferencesKey("events_location_asked")
        val SPOTS_LOCATION_ASKED = booleanPreferencesKey("spots_location_asked")
        val DIRECTORY_GEOHASH = stringPreferencesKey("directory_geohash")
        val DIRECTORY_LABEL = stringPreferencesKey("directory_label")
        val DIRECTORY_SOURCE = stringPreferencesKey("directory_source")
    }

    suspend fun seededInstall(): Long =
        context.spotDataStore.data.first()[Keys.SEEDED_INSTALL] ?: 0

    suspend fun setSeededInstall(stamp: Long) {
        context.spotDataStore.edit { it[Keys.SEEDED_INSTALL] = stamp }
    }

    /**
     * Whether the Events tab has already made its one automatic request for
     * coarse location (bug sweep 2026-09-15, "the Events tab is empty").
     *
     * `CoarseLocation.granted` alone cannot tell "never asked" from "asked
     * and refused" -- both read as not-granted -- so this is what stops a
     * refusal from being asked again on every open.
     */
    suspend fun eventsLocationAsked(): Boolean =
        context.spotDataStore.data.first()[Keys.EVENTS_LOCATION_ASKED] ?: false

    suspend fun setEventsLocationAsked() {
        context.spotDataStore.edit { it[Keys.EVENTS_LOCATION_ASKED] = true }
    }

    /** The Spots tab's own flag, for the same reason and kept separate: the two tabs ask independently. */
    suspend fun spotsLocationAsked(): Boolean =
        context.spotDataStore.data.first()[Keys.SPOTS_LOCATION_ASKED] ?: false

    suspend fun setSpotsLocationAsked() {
        context.spotDataStore.edit { it[Keys.SPOTS_LOCATION_ASKED] = true }
    }

    /**
     * The area the rider chose, or null when there is none.
     *
     * Only the truncated geohash is ever stored. A phone's own fix is finer
     * than any area the rider can choose, and stays in memory (see
     * [DirectoryArea]); what is read back here is the cell.
     */
    suspend fun directoryLocation(): DirectoryLocation? {
        val prefs = context.spotDataStore.data.first()
        val geohash = prefs[Keys.DIRECTORY_GEOHASH] ?: return null
        val source = prefs[Keys.DIRECTORY_SOURCE]
            ?.let { name -> DirectorySource.entries.firstOrNull { it.name == name } }
            ?: DirectorySource.DEVICE
        return DirectoryLocation.of(geohash, geohash.length, prefs[Keys.DIRECTORY_LABEL], source)
    }

    /**
     * Remembers [location], cut to the coarsest precision the rider can
     * choose if it is somehow finer, or forgets the area for null. A town
     * name is kept; a device fix has none.
     */
    suspend fun setDirectoryLocation(location: DirectoryLocation?) {
        val cell = location?.let {
            // A cell cut from the phone's own fix is kept no finer than a
            // district (§4); a town the rider picked is their choice.
            val precision = if (it.source == DirectorySource.DEVICE) minOf(it.precision, DeviceCell.MAX_PRECISION) else it.precision
            DirectoryLocation.of(it.geohash, precision, it.label, it.source)
        }
        context.spotDataStore.edit {
            if (cell == null) {
                it.remove(Keys.DIRECTORY_GEOHASH)
                it.remove(Keys.DIRECTORY_LABEL)
                it.remove(Keys.DIRECTORY_SOURCE)
            } else {
                it[Keys.DIRECTORY_GEOHASH] = cell.geohash
                val label = cell.label
                if (label != null) it[Keys.DIRECTORY_LABEL] = label else it.remove(Keys.DIRECTORY_LABEL)
                it[Keys.DIRECTORY_SOURCE] = cell.source.name
            }
        }
    }

    companion object {
        /**
         * Whether a tab's own first-open nudge should still fire (bug sweep
         * 2026-09-15, "two location asks on one tab"): Events is a segment of
         * the Spots tab, not a separate screen, so a rider who refuses on one
         * and then opens the other was being asked twice -- and two refusals
         * is a permanent deny from Android 11 on. `selfAsked` is the caller's
         * own flag ([eventsLocationAsked]/[spotsLocationAsked]); `otherAsked`
         * is the other segment's. Either one being set means the rider has
         * already answered this once for the tab, so neither segment asks
         * again.
         */
        fun shouldAutoAsk(selfAsked: Boolean, otherAsked: Boolean): Boolean = !selfAsked && !otherAsked
    }
}
