package dev.forgesworn.skative.data

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KProperty

/** Fixed for the lifetime of a rider's repositories, including work already in flight at logout. */
internal class RiderStorage(base: Context, pubkey: String?) : ContextWrapper(base.applicationContext) {
    val owner = pubkey?.lowercase()?.also { require(validOwner(it)) { "Invalid rider public key" } }
    val directory = owner ?: "guest"
    val databaseName = "skative-$directory.db"

    private fun riderDirectory(root: File): File = File(root, "riders/$directory").also { it.mkdirs() }
    override fun getFilesDir(): File = riderDirectory(baseContext.filesDir)
    override fun getCacheDir(): File = riderDirectory(baseContext.cacheDir)
    override fun getExternalFilesDir(type: String?): File? = baseContext.getExternalFilesDir(type)?.let(::riderDirectory)
    fun privateMediaDir(type: String): File = riderDirectory(File(baseContext.filesDir, type))
    fun cacheForSharing(type: String): File = riderDirectory(File(baseContext.cacheDir, type))

    /**
     * Seeds this rider's preference files from the phone-wide ones builds
     * before 0.5.2 kept, once per phone: the first rider to open a container
     * after the upgrade is the one who was logged in on the old build, and
     * used to find onboarding, the roll window and automatic backup all
     * quietly back at their defaults. Only files this rider has never
     * written are seeded, the old files are left as they were, and a guest
     * never adopts them.
     */
    fun adoptLegacyPreferences() {
        if (owner == null) return
        val marker = baseContext.getSharedPreferences(LEGACY_MARKER_FILE, MODE_PRIVATE)
        if (marker.getBoolean(LEGACY_MARKER_KEY, false)) return
        copyLegacyPreferences(File(baseContext.filesDir, "datastore"), directory)
        marker.edit().putBoolean(LEGACY_MARKER_KEY, true).commit()
    }

    companion object {
        private val pubkeyPattern = Regex("[0-9a-fA-F]{64}")
        fun validOwner(value: String): Boolean = pubkeyPattern.matches(value)

        private const val LEGACY_MARKER_FILE = "skative_rider_storage"
        private const val LEGACY_MARKER_KEY = "legacy_preferences_settled"

        /** Every [riderPreferencesDataStore] name that was phone-wide before 0.5.2. */
        internal val LEGACY_PREFERENCE_FILES = listOf(
            "skative_prefs",
            "skative_feed",
            "skative_progression",
            "skative_roll",
            "skative_spots",
            "skative_suggestions",
            "skative_support",
            "skative_tutorials",
            "skative_auto_backup_prefs",
            "skative_export_prefs",
            "skative_notifications",
            "skative_opened_wraps",
        )

        /** Copies each legacy file in [datastoreDir] to [directory]'s name for it, where that does not exist yet. */
        internal fun copyLegacyPreferences(datastoreDir: File, directory: String): List<String> =
            LEGACY_PREFERENCE_FILES.filter { name ->
                val legacy = File(datastoreDir, "$name.preferences_pb")
                val mine = File(datastoreDir, "${name}_$directory.preferences_pb")
                legacy.isFile && !mine.exists() && runCatching { legacy.copyTo(mine) }.isSuccess
            }
    }
}

/** One Jetpack DataStore delegate per file, including when an account is reopened in this process. */
internal fun riderPreferencesDataStore(name: String): ReadOnlyProperty<Context, DataStore<Preferences>> =
    object : ReadOnlyProperty<Context, DataStore<Preferences>> {
        private val stores = mutableMapOf<String, ReadOnlyProperty<Context, DataStore<Preferences>>>()
        override fun getValue(thisRef: Context, property: KProperty<*>): DataStore<Preferences> {
            val fileName = (thisRef as? RiderStorage)?.let { "${name}_${it.directory}" } ?: name
            val store = synchronized(stores) { stores.getOrPut(fileName) { preferencesDataStore(name = fileName) } }
            return store.getValue(thisRef.applicationContext, property)
        }
    }
