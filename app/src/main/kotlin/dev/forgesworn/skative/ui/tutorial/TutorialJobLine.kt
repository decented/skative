package dev.forgesworn.skative.ui.tutorial

import dev.forgesworn.skative.net.BlossomRefused
import dev.forgesworn.skative.social.OutboxJob
import dev.forgesworn.skative.social.OutboxState
import dev.forgesworn.skative.social.Publisher

/**
 * What the outbox is doing about an uploaded tutorial, as the player's own
 * sheet says it (§29a): the same states a clip's sharing section shows
 * ("Uploading 40%", "Retrying after: ...", "Couldn't publish: ..." with a
 * Retry), with a server refusing the video as too big told in plain words.
 */
sealed interface TutorialJobLine {
    data object Idle : TutorialJobLine
    data class Uploading(val percent: Int) : TutorialJobLine
    data object Publishing : TutorialJobLine
    data object Queued : TutorialJobLine

    /**
     * A job that failed once and will try again. [tooBig] is the Blossom
     * server turning the video down as too big (413), and nothing else: any
     * other failure is told as the failure it was.
     */
    data class Retrying(val reason: String, val tooBig: Boolean) : TutorialJobLine

    /** A job that has run out of attempts, or met a 413: the rider can retry it. [tooBig] as for [Retrying]. */
    data class Failed(val reason: String, val tooBig: Boolean, val jobId: String) : TutorialJobLine

    companion object {
        /**
         * Whether [error], a job's `lastError`, is a Blossom server refusing
         * the upload as too big: the code [BlossomRefused] left there, never
         * the rest of the text. A 401 or a 429 is not "trim it shorter".
         */
        fun tooBig(error: String?): Boolean = BlossomRefused.codeIn(error) == BlossomRefused.TOO_LARGE

        /**
         * The line for the jobs queued against one tutorial. The delete of an
         * old copy the share gave up on is not the share: it fails when that
         * server is gone for good, and would read as the share failing.
         */
        fun of(allJobs: List<OutboxJob>): TutorialJobLine {
            val jobs = allJobs.filterNot(Publisher::isTutorialBlobDelete)
            val running = jobs.firstOrNull { it.state == OutboxState.RUNNING }
            val queued = jobs.firstOrNull { it.state == OutboxState.PENDING }
            val failed = jobs.firstOrNull { it.state == OutboxState.FAILED }
            return when {
                running != null && running.progress in 1..99 -> Uploading(running.progress)
                running != null -> Publishing
                queued != null && queued.attempts > 0 ->
                    Retrying(queued.lastError ?: UNKNOWN, tooBig(queued.lastError))
                queued != null -> Queued
                failed != null -> Failed(failed.lastError ?: UNKNOWN, tooBig(failed.lastError), failed.id)
                else -> Idle
            }
        }

        private const val UNKNOWN = "an unknown error"
    }
}
