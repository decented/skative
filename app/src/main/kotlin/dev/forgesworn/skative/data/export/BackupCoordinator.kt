package dev.forgesworn.skative.data.export

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs one export or one restore, on a scope that outlives the screen that
 * started it (decisions-v0.2 §7).
 *
 * Held by the container, not by a view model. A scrapbook is hundreds of
 * megabytes of video and the zip takes real time to write; a rider who taps
 * Export and then wanders back out of Settings used to cancel it mid-write and
 * be left with a truncated file at the name they had chosen, with nothing on
 * screen ever saying so. Living here means the work finishes, the result is
 * still on screen when they come back, and a failure is a failure the rider
 * gets told about.
 *
 * One at a time: a second export while the first is running would be two
 * writers on one document.
 */
class BackupCoordinator(private val scope: CoroutineScope) {

    private val _state = MutableStateFlow<BackupState>(BackupState.Idle)
    val state: StateFlow<BackupState> = _state.asStateFlow()

    private var job: Job? = null

    val busy: Boolean get() = job?.isActive == true

    /**
     * Writes a backup.
     *
     * [discard] removes the half-written document if [work] does not finish.
     * A zip that stopped at byte 4,000,000 is not a backup, and leaving it at
     * the rider's chosen filename is worse than leaving nothing: it looks like
     * one until the day they need it.
     */
    fun export(discard: suspend () -> Unit, work: suspend () -> BackupState) {
        start(BackupState.Exporting) {
            runCatching { work() }.getOrElse { failure ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { runCatching { discard() } }
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                BackupState.Failed(failure.readable(), duringRestore = false)
            }
        }
    }

    /** Reads one back. Nothing to discard: the source document is the rider's. */
    fun restore(work: suspend () -> BackupState) {
        start(BackupState.Restoring) {
            runCatching { work() }.getOrElse { failure ->
                BackupState.Failed(failure.readable(), duringRestore = true)
            }
        }
    }

    /** Clears the result row. Refuses while work is running, so it cannot hide it. */
    fun reset() {
        if (!busy) _state.value = BackupState.Idle
    }

    private fun start(running: BackupState, work: suspend () -> BackupState) {
        if (busy) return
        _state.value = running
        job = scope.launch { _state.value = work() }
    }

    private companion object {
        /**
         * A message a rider can act on.
         *
         * A raw exception message is often the empty string or a class name;
         * neither belongs on a Settings screen.
         */
        fun Throwable.readable(): String = message?.takeIf { it.isNotBlank() } ?: (this::class.simpleName ?: "Unknown error")
    }
}
