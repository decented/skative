package dev.forgesworn.skative.update

import android.content.Context
import dev.forgesworn.skative.protocol.release.Release
import dev.forgesworn.skative.protocol.release.ReleaseEvent
import dev.forgesworn.skative.protocol.release.ReleaseTrust
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How stale the last check must be before an automatic check re-runs. */
private const val AUTO_CHECK_INTERVAL_MILLIS = 6L * 60 * 60 * 1000

/** The state of Skative's in-app, over-Nostr update check (docs/decisions-v0.2.md §8). */
sealed class UpdateState {
    /** [ReleaseTrust.RELEASE_PUBKEY_HEX] is still the placeholder — nothing is ever checked. */
    object NotConfigured : UpdateState()

    /** A check is in flight. */
    object Checking : UpdateState()

    /** The relays answered and this install is on the latest known release (or ahead of it). */
    object Current : UpdateState()

    /** The relays answered with a verified release newer than this install. */
    data class Behind(val release: Release) : UpdateState()

    /** No relay answered in time — could not determine anything. Not an error dialog, just this state. */
    object Unreachable : UpdateState()
}

/** Where [UpdateChecker] persists when it last ran an automatic check. Swappable so tests avoid DataStore/Context entirely. */
interface UpdateCheckStore {
    suspend fun lastCheckedAtMillis(): Long?
    suspend fun setLastCheckedAtMillis(value: Long)
}

/** [UpdateCheckStore] backed by [UpdatePreferences] (Preferences DataStore) for real app use. */
class DataStoreUpdateCheckStore(context: Context) : UpdateCheckStore {
    private val preferences = UpdatePreferences(context)
    override suspend fun lastCheckedAtMillis(): Long? = preferences.lastCheckedAtMillis.firstOrNull()
    override suspend fun setLastCheckedAtMillis(value: Long) = preferences.setLastCheckedAtMillis(value)
}

/**
 * Checks the release relays for a newer verified Skative build and exposes
 * the result as a [StateFlow]. Fails quiet by construction: every code path
 * below either produces a [UpdateState] or is caught and turned into
 * [UpdateState.Unreachable] — no exception from this class reaches its
 * caller. Deliberately free of any Android/Context dependency so it is a
 * plain-JVM unit-test target; [create] wires up the real Android-backed
 * dependencies for app use.
 */
class UpdateChecker(
    private val eventSource: ReleaseEventSource,
    private val currentVersionCode: Int,
    private val store: UpdateCheckStore,
    private val relays: List<String> = ReleaseTrust.RELEASE_RELAYS,
    private val channel: String = ReleaseTrust.RELEASE_CHANNEL,
    private val trustedPubkeyHex: String = ReleaseTrust.RELEASE_PUBKEY_HEX,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val configured: Boolean = trustedPubkeyHex.any { it != '0' }
    private val checkMutex = Mutex()

    private val _state = MutableStateFlow<UpdateState>(
        if (!configured) UpdateState.NotConfigured else UpdateState.Current,
    )
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Runs a check unconditionally — for the "Check for updates" button (always on-demand, never throttled). */
    fun checkNow(scope: CoroutineScope) {
        scope.launch { performCheck() }
    }

    /**
     * Runs a check only if none has happened in the last six hours (or ever).
     * Intended for an automatic, quiet check (e.g. when Settings opens),
     * never for the explicit button.
     */
    fun checkIfDue(scope: CoroutineScope) {
        scope.launch {
            if (!configured) {
                _state.value = UpdateState.NotConfigured
                return@launch
            }
            val last = store.lastCheckedAtMillis()
            if (last == null || clock() - last >= AUTO_CHECK_INTERVAL_MILLIS) {
                performCheck()
            }
        }
    }

    /** Exposed for tests: runs one check and suspends until [state] reflects its outcome. */
    suspend fun checkAndAwait() = performCheck()

    private suspend fun performCheck() {
        if (!configured) {
            _state.value = UpdateState.NotConfigured
            return
        }
        if (checkMutex.isLocked) return // a check is already running
        checkMutex.withLock {
            _state.value = UpdateState.Checking
            _state.value = try {
                runCheck()
            } catch (_: Exception) {
                UpdateState.Unreachable
            }
        }
    }

    private suspend fun runCheck(): UpdateState {
        val result = try {
            eventSource.fetch(relays, ReleaseTrust.RELEASE_KIND, channel, listOf(trustedPubkeyHex))
        } catch (_: Exception) {
            FetchResult.NoAnswer
        }
        return when (result) {
            is FetchResult.NoAnswer -> UpdateState.Unreachable
            is FetchResult.Answered -> {
                store.setLastCheckedAtMillis(clock())
                val releases = result.events.mapNotNull { ReleaseEvent.parse(it, channel, trustedPubkeyHex) }
                val latest = ReleaseEvent.pickLatest(releases)
                if (latest != null && latest.versionCode > currentVersionCode) {
                    UpdateState.Behind(latest)
                } else {
                    UpdateState.Current
                }
            }
        }
    }

    companion object {
        /** Wires up the real Android-backed [UpdateChecker] for app use. */
        fun create(context: Context, eventSource: ReleaseEventSource = OkHttpReleaseEventSource()): UpdateChecker =
            UpdateChecker(
                eventSource = eventSource,
                currentVersionCode = installedVersionCode(context),
                store = DataStoreUpdateCheckStore(context),
            )
    }
}
