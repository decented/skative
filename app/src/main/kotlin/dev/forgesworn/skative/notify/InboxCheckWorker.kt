package dev.forgesworn.skative.notify

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.forgesworn.skative.BuildConfig
import dev.forgesworn.skative.data.SkativeContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The periodic inbox check (§25d).
 *
 * The cold start the job caused has already run `SkativeContainer.startSocial`
 * (the relay pool, FeedSync, the Signet reconnect, the outbox), so this only
 * waits for it and then compares. Always succeeds, even after a timeout: a
 * periodic job retrying into a storm helps nobody.
 */
class InboxCheckWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        try {
            val container = SkativeContainer.get(applicationContext)
            val owner = inputData.getString("rider") ?: return Result.success()
            if (container.storage.owner != owner) return Result.success()
            val started = System.currentTimeMillis()
            if (!container.notificationPreferences.enabled.first()) return Result.success().also { debug("switched off") }
            if (container.signers.activePubkey.value == null) return Result.success().also { debug("logged out") }
            val signetAtStart = container.signers.signetReachable.value

            val ready = container.relayPool.awaitReady(RELAY_WAIT_MS)
            container.feed.refreshOnce()
            val idle = container.feed.awaitIdle(IDLE_WAIT_MS)
            debug("relays ready=$ready, feed idle=$idle after ${System.currentTimeMillis() - started} ms")
            // Signet answering opens the held wraps (startSocial). After a
            // cold start -- which a periodic run nearly always is -- it is
            // still reconnecting, so it gets longer then; the wraps it opens
            // get what is left of the run's budget.
            val signetWait = InboxCheckTiming.signetWaitMillis(signetAtStart)
            val signetBack = withTimeoutOrNull(signetWait) { container.signers.signetReachable.first { it } } == true
            val openWait = InboxCheckTiming.openWaitMillis(System.currentTimeMillis() - started)
            // Opened here, not left to startSocial's collector: that one may not
            // have started yet when this reads the feed as idle, and the wraps
            // would then still be held and come out as the generic line.
            // Opening twice is harmless: the second pass finds them opened.
            if (signetBack && openWait > 0) {
                withTimeoutOrNull(openWait) {
                    container.feed.openHeldWraps()
                    container.feed.awaitIdle(openWait)
                }
            }
            val outcome = container.inboxNotifier.check(System.currentTimeMillis())
            debug("signet back=$signetBack, $outcome after ${System.currentTimeMillis() - started} ms")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // A relay, a database or a DataStore misbehaving is the next check's problem.
            if (BuildConfig.DEBUG) Log.w(TAG, "inbox check failed", e)
        }
        return Result.success()
    }

    /** Debug builds only: the check runs where nobody watches, and says nothing otherwise. */
    private fun debug(message: String) {
        if (BuildConfig.DEBUG) Log.d(TAG, message)
    }

    private companion object {
        const val TAG = "InboxCheck"
        const val RELAY_WAIT_MS = 10_000L
        const val IDLE_WAIT_MS = 45_000L
    }
}

/** How long the inbox check waits for My Signet, and for the wraps it opens (§25d). Pure, so it is tested. */
internal object InboxCheckTiming {
    /** My Signet already answering: only a moment to confirm it. */
    const val SIGNET_WAIT_WARM_MS = 10_000L

    /** Not answering when the run started (a cold start): it is reconnecting, so longer. */
    const val SIGNET_WAIT_COLD_MS = 30_000L

    /** The whole run stays under this. */
    const val RUN_BUDGET_MS = 90_000L

    /** The longest the opened wraps are waited on, budget allowing. */
    const val OPEN_WAIT_MS = 45_000L

    fun signetWaitMillis(reachableAtStart: Boolean): Long =
        if (reachableAtStart) SIGNET_WAIT_WARM_MS else SIGNET_WAIT_COLD_MS

    /** What is left of [RUN_BUDGET_MS] after [elapsedMillis], at most [OPEN_WAIT_MS]; 0 when spent. */
    fun openWaitMillis(elapsedMillis: Long): Long =
        (RUN_BUDGET_MS - elapsedMillis).coerceIn(0L, OPEN_WAIT_MS)
}
