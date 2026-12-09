package dev.forgesworn.skative.ui.nav

import androidx.lifecycle.Lifecycle
import androidx.navigation.NavController

/**
 * Navigates, unless this tap was the second half of a double tap.
 *
 * A `NavController.navigate` from a composable's `onClick` is not idempotent:
 * two taps a few frames apart both run, because the first has not finished
 * leaving the screen when the second arrives. The result is two copies of the
 * destination on the back stack, and a rider who presses Back once and finds
 * themselves still looking at the spot they thought they had just left.
 *
 * The guard is the *current* entry's lifecycle. Navigation moves the entry a
 * tap came from off RESUMED as soon as the first navigate is accepted, so a
 * second tap on the same button finds it STARTED and does nothing. It is the
 * standard fix and it costs nothing on a single tap.
 *
 * Not for a navigate that follows a [NavController.popBackStack] in the same
 * frame -- after a pop the new top entry has not been resumed yet, and this
 * would silently swallow the navigation. Those three flows ("saved, now show
 * me the thing I saved") navigate directly, with `launchSingleTop`.
 */
fun NavController.navigateOnce(route: String) {
    val entry = currentBackStackEntry ?: return
    if (entry.lifecycle.currentState != Lifecycle.State.RESUMED) return
    navigate(route) { launchSingleTop = true }
}

/**
 * [navigateOnce]'s double-tap guard, but always a new entry on top -- for a
 * destination that opens another of itself.
 *
 * `launchSingleTop` treats a player opened from a player as the same
 * destination and replaces it, so Back skipped the player the rider came from.
 * The "N more of this trick" chip opens the Variant player on top of the one
 * it was tapped in, and Back has to come back to the exact clip (navigation
 * overhaul §4).
 */
fun NavController.navigateOnceStacked(route: String) {
    val entry = currentBackStackEntry ?: return
    if (entry.lifecycle.currentState != Lifecycle.State.RESUMED) return
    navigate(route)
}
