package dev.forgesworn.skative.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * When to try the remembered Signet pairing again.
 *
 * The boot reconnect used to be the only one. A phone that started offline,
 * or whose My Signet slept through that one attempt, stayed unreachable for
 * the life of the process -- and with it the send queue, which waits for
 * Signet. So it is tried again whenever there is a reason to think it might
 * answer now: the network coming back, the app coming to the front, and the
 * rider asking.
 *
 * [SignetPairingCoordinator.reconnect] already does nothing while a session
 * is up or a pairing is waiting, so a repeat is safe; the one thing it would
 * do is start over, which a flapping network could make it do every few
 * seconds. So attempts are at least [minIntervalMillis] apart: a nudge inside
 * that window is not dropped but put off to its end, and several of them
 * there are one attempt. Dropping it would lose exactly the case this is
 * for -- a boot attempt that failed offline, and the network back seconds
 * later. A rider's own tap ([nudge] with `force`) is never held back.
 */
class SignetReconnector(
    private val scope: CoroutineScope,
    private val reconnect: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MS,
) {

    private var lastAttemptAt: Long? = null
    private var deferred: Job? = null

    /** Tries the pairing again now, or at the end of the quiet window if one was tried within it. */
    fun nudge(force: Boolean = false) {
        val wait = synchronized(this) {
            val at = now()
            val since = lastAttemptAt?.let { at - it }
            if (force || since == null || since >= minIntervalMillis) {
                deferred?.cancel()
                deferred = null
                lastAttemptAt = at
                0L
            } else if (deferred?.isActive == true) {
                return
            } else {
                val remaining = minIntervalMillis - since
                deferred = scope.launch {
                    delay(remaining)
                    synchronized(this@SignetReconnector) { lastAttemptAt = now() }
                    reconnect()
                }
                return
            }
        }
        if (wait == 0L) reconnect()
    }

    /** Nudges whenever [online] turns true. */
    fun watch(online: Flow<Boolean>) {
        scope.launch {
            online.distinctUntilChanged().filter { it }.collect { nudge() }
        }
    }

    companion object {
        /** Long enough that a flapping network cannot keep restarting an attempt still in flight. */
        const val DEFAULT_MIN_INTERVAL_MS: Long = 15_000
    }
}
