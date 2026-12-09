package dev.forgesworn.skative.notify

import kotlinx.coroutines.CancellationException

/** One notification, decided but not yet posted. */
data class InboxNote(
    /** Distinct per note, so two do not replace each other and their taps do not collide. */
    val id: Int,
    val title: String,
    val target: InboxTarget?,
    /**
     * The rider (lower-case pubkey) this was posted for. Carried in the tap, so
     * a tap after the phone has changed rider is dropped rather than opening
     * somebody else's game (§25d, notifications review P3-7).
     */
    val owner: String? = null,
)

/** Posts what [InboxNotifier] decided. The Android one is [AndroidInboxPoster]. */
fun interface InboxPoster {
    fun post(notes: List<InboxNote>)

    /** Takes down everything this poster has put in the shade: they name one rider's friends. */
    fun cancelAll() = Unit
}

/**
 * Clears the shade whenever the rider that was logged in stops being: logging
 * out, or switching to somebody else. Logging in from nothing clears nothing.
 * Runs until cancelled; collects [owner] from its current value.
 */
suspend fun InboxPoster.cancelWhenRiderLeaves(owner: kotlinx.coroutines.flow.Flow<String?>) {
    var previous: String? = null
    var first = true
    owner.collect { now ->
        if (!first && previous != null && previous != now) cancelAll()
        previous = now
        first = false
    }
}

/**
 * Decides what the rider is told, from what is waiting and what they were told
 * before (§25d). Pure apart from what it is given: sources to read, a ledger,
 * a poster and two questions about the moment.
 *
 * To tell the rider about a new kind of thing, write an [InboxSource] and add
 * it to the `sources` the container builds; nothing here changes.
 */
class InboxNotifier(
    private val sources: List<InboxSource>,
    private val heldWraps: HeldWrapCounter,
    private val ledger: InboxLedger,
    private val poster: InboxPoster,
    /** The logged-in rider, lower-cased, or null when logged out. */
    private val activePubkey: () -> String?,
    /** True while Skative is on screen: the rider is looking at it, so nothing is posted. */
    private val isForeground: () -> Boolean,
) {

    enum class Outcome {
        /** Nobody is logged in. Nothing was read or written. */
        LOGGED_OUT,

        /** The first check for this rider: everything current was recorded and nothing posted. */
        SEEDED,

        /** The app was on screen: the ledger moved on, nothing was posted. */
        FOREGROUND,

        /** Asked not to post (the app has just been left): the ledger moved on, nothing was posted. */
        LEDGER_ONLY,

        /** Nothing new. */
        QUIET,

        /** Something was posted. */
        POSTED,
    }

    /**
     * @param post false to move the ledger on without telling the rider anything:
     *   what they saw in the app while it was open is not news when they leave it.
     */
    suspend fun check(now: Long, post: Boolean = true): Outcome {
        val me = activePubkey()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return Outcome.LOGGED_OUT

        var complete = true
        val current = sources.flatMap { source ->
            try {
                source.items(me, now)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // One source being unreadable must not silence the others, and
                // must not be mistaken for "nothing there" when seeding.
                complete = false
                emptyList()
            }
        }.distinctBy { it.key }
        val held = try {
            heldWraps.count(me)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            complete = false
            null
        }

        val before = ledger.load(me)
        if (before == null) {
            // First check since notifications were switched on: whatever is
            // here now is not news, or turning the switch on would fire a flood.
            // Not seeded from a partial read, or the unread part would fire later.
            if (!complete) return Outcome.QUIET
            ledger.save(me, LedgerState(emptyList(), held ?: 0).after(current, held ?: 0))
            return Outcome.SEEDED
        }

        val seen = before.keys.toHashSet()
        val fresh = current.filter { it.key !in seen }
        val heldNow = held ?: before.heldCount
        val heldRose = heldNow > before.heldCount

        ledger.save(me, before.after(current, heldNow))

        if (!post) return Outcome.LEDGER_ONLY
        if (isForeground()) return Outcome.FOREGROUND

        val notes = notesFor(fresh, heldRose, me)
        if (notes.isEmpty()) return Outcome.QUIET
        poster.post(notes)
        return Outcome.POSTED
    }

    private fun notesFor(fresh: List<InboxItem>, heldRose: Boolean, me: String): List<InboxNote> = when {
        fresh.isEmpty() && heldRose -> listOf(InboxNote(GENERIC_ID, InboxCopy.HELD_WRAPS, target = null, owner = me))
        fresh.isEmpty() -> emptyList()
        fresh.size > MAX_SINGLES ->
            listOf(InboxNote(SUMMARY_ID, InboxCopy.summary(fresh.size), InboxTarget.Friends, owner = me))
        else -> fresh.map { InboxNote(idFor(it.key), it.title, it.target, owner = me) }
    }

    companion object {
        /** More than this in one check becomes a single summary. */
        const val MAX_SINGLES = 3

        // Clear of UpdateLandedNotifier's 4200.
        private const val GENERIC_ID = 4301
        private const val SUMMARY_ID = 4302
        private const val SINGLES_BASE = 10_000

        /** Stable per key, so the same thing is the same notification; kept out of the fixed ids' range. */
        fun idFor(key: String): Int {
            // A game's key changes with every move; one id per game, so a newer
            // "your move" replaces the older one instead of stacking.
            val stable = if (key.startsWith("game:")) key.substringBeforeLast(':') else key
            return SINGLES_BASE + (stable.hashCode() and 0x3fffffff) % 1_000_000
        }
    }
}
