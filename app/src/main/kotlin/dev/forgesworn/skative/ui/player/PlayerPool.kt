package dev.forgesworn.skative.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Which pages are holding a Media3 player (decisions-v0.2 §20b).
 *
 * One player per *composed* page, and never one per clip: a deck is a whole
 * session or a whole sport, and an ExoPlayer holds a codec. The pager keeps
 * `beyondViewportPageCount = 1`, so what exists at any moment is the page on
 * screen and its two neighbours -- three players, created when a page starts
 * holding one and released on dispose.
 *
 * The rule lives here rather than inline because it is the memory budget: a
 * page outside this set draws the black it would have drawn anyway, and it is
 * the one thing that stops a deck of a hundred clips from opening a hundred
 * decoders.
 */
object PlayerPool {

    /** The pages that should have a prepared player, in the order to prepare them. */
    fun pagesToPrepare(current: Int, pageCount: Int): List<Int> =
        listOf(current, current - 1, current + 1).filter { it in 0 until pageCount }

    /** Whether [page] should be holding a player at all while [current] is on screen. */
    fun holdsPlayer(page: Int, current: Int, pageCount: Int): Boolean =
        page in pagesToPrepare(current, pageCount)
}

/**
 * The screen turns with the phone while a player is open, and turns back
 * when none is (decisions-v0.2 §20b).
 *
 * The activity keeps itself across the turn (`configChanges` in the manifest),
 * so this is a relayout rather than a restart -- but the request has to be
 * withdrawn on the way out, or every other screen in the app inherits it.
 *
 * Held per activity and counted, not per player (navigation overhaul review,
 * P2-1): a player opened from a player -- "N more of this trick", the
 * Everyone sheet's "View claim" -- crossfades in, so the new one is composed
 * before the old one is disposed, and Back does the same the other way. A
 * player that put back what it found on its own dispose turned the screen
 * back to portrait and brought the bars up under the one still on screen.
 * Now the first player on screen asks and saves what was there; only the last
 * one to leave puts it back.
 */
object PlayerOrientation {

    const val WHILE_PLAYING: Int = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR

    /** Touched only from composition effects, so only from the main thread. */
    private val holds = java.util.WeakHashMap<Activity, PlayerScreenHold>()

    /**
     * What to put back when the last player closes.
     *
     * Not simply "whatever it was": should anything have left the player's
     * own request behind -- a hold lost with a recreated activity -- restoring
     * that would leave the app sensor-following forever. Anything the player
     * itself set restores to [appDefault] instead.
     */
    fun restoreTo(previous: Int, appDefault: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED): Int =
        if (previous == WHILE_PLAYING) appDefault else previous

    /** A player arrives on [activity]: the first one follows the sensor and lets the bars go. */
    fun enter(activity: Activity, insets: WindowInsetsControllerCompat?) {
        val hold = holds.getOrPut(activity) { PlayerScreenHold() }
        if (hold.enter(activity.requestedOrientation)) {
            activity.requestedOrientation = WHILE_PLAYING
            insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** A player leaves [activity]: the last one puts back the orientation and the bars. */
    fun leave(activity: Activity, insets: WindowInsetsControllerCompat?) {
        val hold = holds[activity] ?: return
        val restore = hold.leave() ?: return
        holds.remove(activity)
        activity.requestedOrientation = restore
        insets?.show(WindowInsetsCompat.Type.systemBars())
    }
}

/**
 * How many players are on screen, and what the first one found (review
 * P2-1). Pure, so the crossfade's order is a unit test rather than a
 * rotation to try on a phone.
 */
class PlayerScreenHold {
    private var holders = 0
    private var saved = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    val held: Boolean get() = holders > 0

    /**
     * A player arrives, with the activity's orientation as it is now. True
     * when it is the first: the caller asks for the sensor and immersive mode.
     */
    fun enter(currentOrientation: Int): Boolean {
        holders += 1
        if (holders > 1) return false
        saved = currentOrientation
        return true
    }

    /** A player leaves. What to put back when it was the last one; null while another is still on screen. */
    fun leave(): Int? {
        if (holders == 0) return null
        holders -= 1
        if (holders > 0) return null
        return PlayerOrientation.restoreTo(saved)
    }
}
