package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** The bits of a kind 0 the app cares about. Kept local until the rider publishes. */
data class Profile(val displayName: String? = null, val nip05: String? = null)

/**
 * A remembered NIP-46 pairing, so the app can reconnect without a fresh QR.
 *
 * [remotePubkey] is the identity the bunker signs *as*. [endpointPubkey] is
 * the key the bunker's own envelopes are signed with -- a different key, and
 * the one that has to be pinned as the author of a `signet:dependant-status`
 * record (§14), because anybody can address an encrypted kind 30078 to this
 * device's transport pubkey and only the guardian's endpoint key makes it an
 * instruction rather than a stranger's suggestion.
 *
 * [personaName] is the persona's handle as My Signet handed it over in a
 * Sign in with Signet answer, already sanitised. Null for a QR or pasted
 * pairing, which carry no name, and for a persona whose rider chose not to
 * share it. It only ever pre-fills the skate-handle step; it is never
 * published on its own.
 */
data class SignetConnection(
    val bunkerUri: String,
    val remotePubkey: String,
    val endpointPubkey: String? = null,
    val personaName: String? = null,
)

/**
 * Who this phone is logged in as, and the rider's profile.
 *
 * Skative holds no identity key (decisions v0.2 §45): logging in is pairing
 * with My Signet, and the remembered pairing *is* the login. [signetConnection]
 * is null when logged out; when it is set, its `remotePubkey` is the identity
 * everything is published as. The one key this class still keeps is the NIP-46
 * transport key ([transportSigner]), which signs envelopes to My Signet and
 * never an event a rider owns.
 *
 * Builds up to 0.3.x minted a local identity key and kept it under
 * `identity.secret`. It is deleted on the first start of this build without
 * being opened -- there is no migration (§45) -- along with the copy an
 * unreadable blob used to be kept under and the old signer-mode preference.
 */
class IdentityStore(
    private val store: KeyValueStore,
    private val vault: KeyVault,
    private val log: (String, Throwable?) -> Unit = DEFAULT_LOG,
) {

    /** Guards minting the transport key, so two first accesses cannot both generate one. */
    private val lock = Any()

    @Volatile
    private var cachedTransport: LocalSigner? = null

    init {
        forgetRetiredKeys()
    }

    private val _profile = MutableStateFlow(
        Profile(
            displayName = store.getString(KEY_NAME),
            nip05 = store.getString(KEY_NIP05),
        ),
    )
    val profile: StateFlow<Profile> = _profile.asStateFlow()
    private val _pendingProfileChanges = MutableStateFlow(
        runCatching { store.getString(KEY_PROFILE_EDITS)?.let { Json.parseToJsonElement(it) as? JsonObject } }.getOrNull()
            ?: JsonObject(emptyMap()),
    )
    val pendingProfileChanges: StateFlow<JsonObject> = _pendingProfileChanges.asStateFlow()

    /** Locally saved edits remain shareable after reopening, without copying untouched public metadata. */
    fun saveProfileEdits(displayName: String, nip05: String, expectedOwner: String? = loggedInPubkey()) = synchronized(lock) {
        if (loggedInPubkey() != expectedOwner) throw NotLoggedIn()
        val previous = _profile.value
        val changes = editedProfileFields(previous.displayName, previous.nip05, displayName, nip05)
        writePendingProfileChanges(JsonObject(_pendingProfileChanges.value + changes))
        setProfile(displayName, nip05)
    }

    /** Clear only edits durably queued for this owner; a newer local draft stays pending. */
    fun profileEditsQueued(owner: String, changes: JsonObject) = synchronized(lock) {
        if (loggedInPubkey() != owner) return@synchronized
        writePendingProfileChanges(JsonObject(_pendingProfileChanges.value.filter { (field, value) -> changes[field] != value }))
    }

    private fun writePendingProfileChanges(changes: JsonObject) {
        store.putString(KEY_PROFILE_EDITS, changes.takeUnless { it.isEmpty() }?.toString())
        _pendingProfileChanges.value = changes
    }


    private val _signetConnection = MutableStateFlow(readSignetConnection())

    /** The remembered Signet pairing: the login itself. Null when logged out. */
    val signetConnection: StateFlow<SignetConnection?> = _signetConnection.asStateFlow()

    /** The pubkey this phone is logged in as, or null when logged out. */
    fun loggedInPubkey(): String? = _signetConnection.value?.remotePubkey

    fun setProfile(displayName: String?, nip05: String?, expectedOwner: String? = null) = synchronized(lock) {
        if (expectedOwner != null && loggedInPubkey() != expectedOwner) throw NotLoggedIn()
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
        val address = nip05?.trim()?.takeIf { it.isNotEmpty() }
        store.putString(KEY_NAME, name)
        store.putString(KEY_NIP05, address)
        _profile.value = Profile(name, address)
    }

    /** The kind 0 to sign when the rider taps "Publish profile". */
    fun profileEvent(createdAt: Long = System.currentTimeMillis() / 1000): UnsignedEvent {
        val snapshot = _profile.value
        val content = buildJsonObject {
            snapshot.displayName?.let {
                put("name", it)
                put("display_name", it)
            }
            snapshot.nip05?.let { put("nip05", it) }
        }.toString()
        return UnsignedEvent(kind = 0, createdAt = createdAt, tags = emptyList(), content = content)
    }

    /**
     * Records a completed NIP-46 pairing: from here on the phone is logged in as [remotePubkey].
     *
     * [personaName] is written every time, null included: a name belongs to
     * the sign-in that delivered it, so a later QR pairing (which has none)
     * must not inherit the last one's.
     */
    fun rememberSignet(
        bunkerUri: String,
        remotePubkey: String,
        endpointPubkey: String? = null,
        personaName: String? = null,
    ) = synchronized(lock) {
        // A cached handle belongs to the previous login, never the next one.
        // Clear it before announcing the new identity to observers.
        if (loggedInPubkey() != remotePubkey) {
            writePendingProfileChanges(JsonObject(emptyMap()))
            setProfile(null, null)
        }
        // The connect secret is spent by now, and a reconnect never sends it
        // (see reconnectUri): it is not kept.
        val stored = withoutConnectSecret(bunkerUri)
        store.putString(KEY_BUNKER, stored)
        store.putString(KEY_REMOTE_PUBKEY, remotePubkey)
        store.putString(KEY_SIGNET_ENDPOINT, endpointPubkey)
        store.putString(KEY_PERSONA_NAME, personaName)
        _signetConnection.value = SignetConnection(stored, remotePubkey, endpointPubkey, personaName)
    }

    /** Drops the pairing: logged out. Nothing else on the phone is touched. */
    fun forgetSignet() = synchronized(lock) {
        writePendingProfileChanges(JsonObject(emptyMap()))
        store.putString(KEY_BUNKER, null)
        store.putString(KEY_REMOTE_PUBKEY, null)
        store.putString(KEY_SIGNET_ENDPOINT, null)
        store.putString(KEY_PERSONA_NAME, null)
        _signetConnection.value = null
    }

    /**
     * Deletes what older builds kept that this one must not: the local
     * identity key, its quarantined copy, and the signer-mode preference.
     *
     * Only the presence of each entry is looked at; the key blob is never
     * unwrapped. A NIP-55 choice remembered by an older build left its pubkey
     * where a Signet pairing's goes, so without a `bunker` alongside it that
     * pubkey is dropped too -- it names a signer this build cannot talk to.
     *
     * And an older build whose mode was anything but SIGNET is not a Signet
     * login, whatever else it kept: one that switched from Signet to NIP-55
     * left the old bunker URI beside the NIP-55 pubkey, which read as logged
     * in as a key My Signet never answers for, and every reconnect was
     * refused. The whole pairing goes; the rider logs in again.
     */
    private fun forgetRetiredKeys() {
        runCatching {
            val retiredMode = store.getString(KEY_RETIRED_MODE)
            if (retiredMode != null && retiredMode != RETIRED_MODE_SIGNET) {
                listOf(KEY_BUNKER, KEY_REMOTE_PUBKEY, KEY_SIGNET_ENDPOINT).forEach { store.putString(it, null) }
            }
            listOf(KEY_RETIRED_SECRET, KEY_RETIRED_SECRET_BACKUP, KEY_RETIRED_MODE).forEach { key ->
                if (store.getString(key) != null) store.putString(key, null)
            }
            if (store.getString(KEY_BUNKER) == null && store.getString(KEY_REMOTE_PUBKEY) != null) {
                store.putString(KEY_REMOTE_PUBKEY, null)
            }
        }.onFailure { log("could not delete the retired identity key", it) }
    }

    /**
     * The NIP-46 transport key: the throwaway identity this device signs
     * *envelopes* with, never events.
     *
     * It used to be minted fresh for every pairing attempt, which is the right
     * default for a protocol whose client key is deliberately not the user's.
     * It is persisted now for one reason, and only that reason: My Signet
     * addresses a dependant's status record to this pubkey with a `p` tag
     * (decisions v0.2 §14, [dev.forgesworn.skative.protocol.SignetDependantStatus]).
     * A key that changed on every launch would mean a guardian's answer could
     * never be delivered twice, and a dependant would silently read as
     * unmanaged after the first restart -- which is the direction that opens
     * the feed, so it has to be the direction that cannot happen by accident.
     *
     * The cost, stated plainly: two bunkers this device pairs with can tell
     * they are talking to the same client. They already learn the rider's real
     * pubkey in the first `get_public_key`, so this discloses nothing they do
     * not have -- but it is a real change from a per-pairing key, and a future
     * per-bunker transport key (derived from this one and the bunker's pubkey)
     * would keep the addressability and lose the correlation.
     *
     * A vault that will not open the stored blob gets a fresh key: this key
     * signs nothing a rider owns, so a replacement costs a re-pair at worst.
     */
    fun transportSigner(): LocalSigner = cachedTransport ?: synchronized(lock) {
        cachedTransport ?: loadOrCreateTransport().also { cachedTransport = it }
    }

    private fun loadOrCreateTransport(): LocalSigner {
        store.getString(KEY_TRANSPORT)?.let { stored ->
            openStored(stored)?.let { return it }
        }
        val fresh = KeyGen.random()
        val blob = Base64.getEncoder().encodeToString(vault.wrap(fresh))
        runCatching { store.putString(KEY_TRANSPORT, blob) }
            .onFailure { log("could not write the NIP-46 transport key", it) }
        return LocalSigner(fresh)
    }

    /** Opens a stored blob, or null if the vault will not have it. Never writes. */
    private fun openStored(stored: String): LocalSigner? = runCatching {
        LocalSigner(vault.unwrap(Base64.getDecoder().decode(stored)))
    }.onFailure { log("stored transport key would not open: ${it.javaClass.simpleName}", it) }.getOrNull()

    private fun readSignetConnection(): SignetConnection? {
        val uri = store.getString(KEY_BUNKER) ?: return null
        val remote = store.getString(KEY_REMOTE_PUBKEY) ?: return null
        // A pairing remembered by an older build has no endpoint key stored.
        // The `bunker://` URI names it, so it can be recovered rather than
        // asking the rider to pair again; a `nostrconnect://` pairing has no
        // URI to recover it from and is simply left unpinned until the next
        // pairing, which is what SignetStatusSync's caution is for.
        val endpoint = store.getString(KEY_SIGNET_ENDPOINT)
            ?: dev.forgesworn.skative.protocol.Nip46.parseBunkerUri(uri)?.remoteSignerPubkey
        return SignetConnection(uri, remote, endpoint, store.getString(KEY_PERSONA_NAME))
    }

    companion object {
        /** A `bunker://` URI without its one-time `secret`; anything else as given. */
        internal fun withoutConnectSecret(uri: String): String {
            val parsed = dev.forgesworn.skative.protocol.Nip46.parseBunkerUri(uri) ?: return uri
            return if (parsed.secret == null) uri else parsed.copy(secret = null).toUri()
        }

        internal fun riderStore(device: KeyValueStore, profile: KeyValueStore): KeyValueStore =
            object : KeyValueStore {
                private fun storeFor(key: String) =
                    when (key) { KEY_NAME, KEY_NIP05, KEY_PROFILE_EDITS -> profile; else -> device }
                override fun getString(key: String) = storeFor(key).getString(key)
                override fun putString(key: String, value: String?) = storeFor(key).putString(key, value)
            }

        private const val KEY_NAME = "identity.name"
        private const val KEY_PROFILE_EDITS = "identity.profile.edits"
        private const val KEY_NIP05 = "identity.nip05"
        private const val KEY_BUNKER = "identity.bunker"
        private const val KEY_REMOTE_PUBKEY = "identity.remotePubkey"

        /** The persisted NIP-46 client key. See [IdentityStore.transportSigner]. */
        private const val KEY_TRANSPORT = "identity.transport"

        /** The paired bunker's own transport pubkey: the author of its answers. */
        private const val KEY_SIGNET_ENDPOINT = "identity.signetEndpoint"

        /** The persona's name from a Sign in with Signet answer, kept with the pairing. */
        private const val KEY_PERSONA_NAME = "identity.signetPersonaName"

        /** The local identity key older builds minted. Deleted unread on first start. */
        internal const val KEY_RETIRED_SECRET = "identity.secret"

        /** Where older builds kept a copy of an unreadable identity key. Deleted too. */
        internal const val KEY_RETIRED_SECRET_BACKUP = "identity.secret.unreadable"

        /** Older builds' LOCAL / SIGNET / NIP55 choice. The pairing alone decides now. */
        private const val KEY_RETIRED_MODE = "identity.mode"

        /** The one older mode that was a Signet login. */
        private const val RETIRED_MODE_SIGNET = "SIGNET"

        private const val TAG = "IdentityStore"

        /**
         * Logcat when there is a logcat, stderr when there is not: these
         * messages are the trail that tells the next person whether a pubkey
         * change was the vault or the tester, and they must survive being run
         * from a plain JVM unit test.
         */
        private val DEFAULT_LOG: (String, Throwable?) -> Unit = { message, error ->
            runCatching { android.util.Log.w(TAG, message, error) }
                .onFailure { System.err.println("$TAG: $message ${error?.message.orEmpty()}") }
        }
    }
}
