package dev.forgesworn.skative.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.forgesworn.skative.data.riderPreferencesDataStore
import dev.forgesworn.skative.protocol.ReportTier
import dev.forgesworn.skative.protocol.SignetDependantStatus
import dev.forgesworn.skative.protocol.TierAction
import dev.forgesworn.skative.protocol.TierSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.feedDataStore by riderPreferencesDataStore(name = "skative_feed")

/**
 * The Everyone feed's switch, and the guardian's word about it (§14).
 *
 * Two quite different things live here on purpose.
 *
 * [feedEnabled] is the rider's own choice, and it is **false until they say
 * otherwise**: §14 is explicit that the open feed is off by default, and a
 * default that arrived from a merge of an empty preferences file must be off
 * for the same reason.
 *
 * [dependantStage] is a cache of what My Signet last published about this
 * device ([SignetDependantStatus]). It is cached rather than fetched on demand
 * because the Friends tab must decide whether to show a segment on its first
 * frame, offline, before any relay has answered -- and because a dependant
 * whose phone has no signal should get the last thing their guardian said and
 * not the absence of one.
 *
 * The stage is stored as its **token**, not as an ordinal: Signet may add a
 * stage, and an ordinal written by this build would silently become a
 * different stage under the next one. An unrecognised token reads back as
 * [SignetDependantStatus.Stage.UNKNOWN], which is not permission.
 */
class FeedPreferences(private val context: Context) :
    DependantStatusCache, dev.forgesworn.skative.social.ReportFilterPreferences, dev.forgesworn.skative.social.ReportQuota {

    private object Keys {
        val ARCHIVED_STATUS_CHECKED = booleanPreferencesKey("archived_status_checked")
        val DEPENDANT_STAGE = stringPreferencesKey("feed_dependant_stage")
        val GUARDIAN_NAME = stringPreferencesKey("feed_guardian_name")
        val STATUS_AT = longPreferencesKey("feed_dependant_status_at")
        val STATUS_BINDING = stringPreferencesKey("feed_dependant_status_binding")
        val STATUS_CREATED_AT = longPreferencesKey("feed_dependant_status_created_at")
        val STATUS_EVENT_ID = stringPreferencesKey("feed_dependant_status_event_id")
        val MUTED = stringSetPreferencesKey("feed_muted_pubkeys")
        val REPORT_SENDS = stringSetPreferencesKey("report_new_send_times")
    }

    /** The send times (ms) of this phone's new reports, for the daily limit. Capped, and old ones dropped. */
    override suspend fun count(sinceMs: Long): Int =
        context.feedDataStore.data.first()[Keys.REPORT_SENDS].orEmpty().count { (it.toLongOrNull() ?: 0L) >= sinceMs }

    override suspend fun record(atMs: Long) {
        context.feedDataStore.edit { prefs ->
            val kept = prefs[Keys.REPORT_SENDS].orEmpty().mapNotNull { it.toLongOrNull() }
                .filter { it >= atMs - 2 * 24L * 60 * 60 * 1000 }
            prefs[Keys.REPORT_SENDS] = (kept + atMs).sortedDescending().take(REPORT_SENDS_KEPT).map { it.toString() }.toSet()
        }
    }

    /**
     * The rider's own switch **for one identity**. Off until they turn it on.
     *
     * Scoped to the pubkey rather than to the device, because a phone holds
     * more than one rider: a grown-up's local key and a child's Signet
     * pairing, or two siblings sharing a tablet. A single `feed_enabled` flag
     * would carry the first rider's consent onto the second, which for the
     * open, unmoderated feed is precisely the wrong way for a default to
     * travel. There is deliberately no migration off the old unscoped key: an
     * identity that finds nothing under its own name starts closed and the
     * rider turns it on again, which costs one tap and cannot go wrong.
     */
    fun feedEnabled(pubkey: String): Flow<Boolean> {
        val key = feedEnabledKey(pubkey)
        return context.feedDataStore.data.map { it[key] ?: false }
    }

    /**
     * The guardian's autonomy stage for this device, or null when no status
     * record has ever been read.
     *
     * This is the raw cache, not permission: a null has not established that
     * the rider is an adult. [SignetStatusSync.policy] also checks the pairing
     * and completion of the status query before opening the gate, and
     * [SignetStatusSync.dependant] is what decides the child defaults. Nothing
     * should read "dependant or not" from this directly.
     */
    override val dependantStage: Flow<SignetDependantStatus.Stage?> = context.feedDataStore.data.map { prefs ->
        prefs[Keys.DEPENDANT_STAGE]?.let { SignetDependantStatus.Stage.fromToken(it) }
    }

    override suspend fun readStatus(): CachedDependantStatus {
        val store = context.feedDataStore
        var prefs = store.data.first()
        val owner = (context as? RiderStorage)?.owner
        if (owner != null && prefs[Keys.ARCHIVED_STATUS_CHECKED] != true) {
            val older = context.applicationContext.feedDataStore.data.first()
            prefs = store.edit { current ->
                // Only the signed status that the old cache bound to this rider is transferable.
                // SignetStatusSync also checks the endpoint before applying it.
                if (current[Keys.STATUS_BINDING] == null && current[Keys.ARCHIVED_STATUS_CHECKED] != true &&
                    older[Keys.STATUS_BINDING]?.substringBefore('@')?.equals(owner, ignoreCase = true) == true) {
                    for (key in listOf(Keys.STATUS_BINDING, Keys.DEPENDANT_STAGE, Keys.GUARDIAN_NAME, Keys.STATUS_EVENT_ID)) {
                        older[key]?.let { current[key] = it }
                    }
                    for (key in listOf(Keys.STATUS_AT, Keys.STATUS_CREATED_AT)) {
                        older[key]?.let { current[key] = it }
                    }
                }
                current[Keys.ARCHIVED_STATUS_CHECKED] = true
            }
        }
        return CachedDependantStatus(
            binding = prefs[Keys.STATUS_BINDING],
            stage = prefs[Keys.DEPENDANT_STAGE]?.let { SignetDependantStatus.Stage.fromToken(it) },
            createdAt = prefs[Keys.STATUS_CREATED_AT] ?: 0,
            eventId = prefs[Keys.STATUS_EVENT_ID],
        )
    }

    override suspend fun bindStatus(binding: String?) {
        context.feedDataStore.edit { prefs ->
            if (prefs[Keys.STATUS_BINDING] != binding) {
                prefs.remove(Keys.DEPENDANT_STAGE)
                prefs.remove(Keys.GUARDIAN_NAME)
                prefs.remove(Keys.STATUS_AT)
                prefs.remove(Keys.STATUS_CREATED_AT)
                prefs.remove(Keys.STATUS_EVENT_ID)
            }
            if (binding == null) prefs.remove(Keys.STATUS_BINDING) else prefs[Keys.STATUS_BINDING] = binding
        }
    }

    /** The guardian's display name, when they chose to share one. */
    val guardianName: Flow<String?> = context.feedDataStore.data.map { it[Keys.GUARDIAN_NAME] }

    /** Unix seconds of the status record this cache came from, for the Settings row. */
    val statusUpdatedAt: Flow<Long?> = context.feedDataStore.data.map { it[Keys.STATUS_AT] }

    /**
     * The rider's mute list, as this device last knew it.
     *
     * A mirror, not the record: the record is the NIP-51 kind 10000 on the
     * relays, and [dev.forgesworn.skative.social.MuteRepository] is what keeps
     * the two together. It is mirrored because the feed has to hide a muted
     * author *now* -- on the tap, offline, before any relay has answered --
     * and because ingestion must drop their events without a round trip.
     */
    val mutedPubkeys: Flow<Set<String>> = context.feedDataStore.data.map { prefs ->
        prefs[Keys.MUTED].orEmpty().map { it.lowercase() }.toSet()
    }

    /**
     * What the rider **chose** to do with a flagged item of each tier (report
     * abuse v1a, "What you see"), per identity like [feedEnabled]. An unset
     * tier reads as the adult default. This is the choice as made: a
     * dependant's may be looser than they are allowed, and
     * [TierSettings.clampFor] is what is in force.
     */
    override fun tierSettings(pubkey: String): Flow<TierSettings> = context.feedDataStore.data.map { prefs ->
        fun read(tier: ReportTier): TierAction {
            val stored = prefs[tierKey(pubkey, tier)]?.let { name -> TierAction.entries.firstOrNull { it.name == name } }
            return stored ?: TierSettings.ADULT[tier]
        }
        TierSettings(read(ReportTier.A), read(ReportTier.B), read(ReportTier.C))
    }

    override suspend fun setTierAction(pubkey: String, tier: ReportTier, action: TierAction) {
        context.feedDataStore.edit { it[tierKey(pubkey, tier)] = action.name }
    }

    override suspend fun setTierSettings(pubkey: String, settings: TierSettings) {
        context.feedDataStore.edit { prefs ->
            ReportTier.entries.forEach { prefs[tierKey(pubkey, it)] = settings[it].name }
        }
    }

    suspend fun setFeedEnabled(pubkey: String, enabled: Boolean) {
        val key = feedEnabledKey(pubkey)
        context.feedDataStore.edit { it[key] = enabled }
    }

    suspend fun setMutedPubkeys(pubkeys: Set<String>) {
        context.feedDataStore.edit { it[Keys.MUTED] = pubkeys.map { key -> key.lowercase() }.toSet() }
    }

    /**
     * Caches a status record, or forgets one.
     *
     * An [SignetDependantStatus.Stage.UNKNOWN] stage is written with its
     * original token where there is one, so that a later build which does
     * understand it reads the guardian's actual answer rather than a value
     * this build flattened.
     */
    override suspend fun setDependantStatus(status: SignetDependantStatus.Status?, rawToken: String?) {
        context.feedDataStore.edit { prefs ->
            if (status == null) {
                prefs.remove(Keys.DEPENDANT_STAGE)
                prefs.remove(Keys.GUARDIAN_NAME)
                prefs.remove(Keys.STATUS_AT)
                prefs.remove(Keys.STATUS_CREATED_AT)
                prefs.remove(Keys.STATUS_EVENT_ID)
            } else {
                prefs[Keys.DEPENDANT_STAGE] = rawToken?.takeIf { it.isNotBlank() }
                    ?: status.stage.token.takeIf { it.isNotEmpty() }
                    ?: UNREADABLE_TOKEN
                prefs[Keys.STATUS_CREATED_AT] = status.createdAt
                status.eventId?.let { prefs[Keys.STATUS_EVENT_ID] = it } ?: prefs.remove(Keys.STATUS_EVENT_ID)
                status.guardianName?.let { prefs[Keys.GUARDIAN_NAME] = it } ?: prefs.remove(Keys.GUARDIAN_NAME)
                // A synthesised status -- a Signet pairing whose guardian key
                // is unknown -- has no timestamp to show, and 1970 on the
                // Settings row would be a lie rather than a blank.
                if (status.updatedAt > 0) prefs[Keys.STATUS_AT] = status.updatedAt else prefs.remove(Keys.STATUS_AT)
            }
        }
    }

    companion object {
        /**
         * What is written when a guardian's stage token could not be recovered
         * at all. Deliberately not a real token, so it reads back as UNKNOWN
         * under every future build too.
         */
        internal const val UNREADABLE_TOKEN = "signet:unreadable"

        /** Report send times kept: the daily limit is 10, so this is generous. */
        private const val REPORT_SENDS_KEPT = 50

        /**
         * The preference name the toggle lives under for one identity.
         *
         * Exposed so a test can assert the two things that matter: that two
         * pubkeys never share a name, and that neither of them is the old
         * unscoped `feed_enabled` a previous build wrote.
         */
        fun feedEnabledKeyName(pubkey: String): String = "feed_enabled:" + pubkey.trim().lowercase()
    }

    private fun feedEnabledKey(pubkey: String) = booleanPreferencesKey(feedEnabledKeyName(pubkey))

    private fun tierKey(pubkey: String, tier: ReportTier) =
        stringPreferencesKey("report_tier_${tier.name.lowercase()}:" + pubkey.trim().lowercase())
}
