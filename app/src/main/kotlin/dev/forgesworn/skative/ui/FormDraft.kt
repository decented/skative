package dev.forgesworn.skative.ui

import androidx.lifecycle.SavedStateHandle

/**
 * The half-filled form, kept somewhere the process death cannot reach.
 *
 * Android kills a backgrounded app to reclaim memory and then rebuilds the
 * back stack when the rider comes back, and a view model does not survive
 * that: every form in Skative used to come back blank. Announcing a jam means
 * tabbing out to check the date, and a rider who did that lost the whole
 * announcement with no sign that anything had happened.
 *
 * What is kept is only what the rider typed or tapped. Everything a view model
 * loaded -- the spot, the catalogue, the friends list, a picked video -- is
 * read back from the database by its own `init`, and a copy of it here would
 * be a second, staler answer to the same question. Saved state also travels
 * through a Binder transaction with a hard size limit, so it is the wrong
 * place for a list of anything long.
 *
 * Reads take the current value as their fallback, so a draft is an *overlay*:
 * a form that has never been left keeps what it loaded, and one that is coming
 * back from the dead keeps what the rider had done to it.
 */
class FormDraft(private val handle: SavedStateHandle) {

    fun text(key: String, fallback: String = ""): String = handle.get<String>(key) ?: fallback

    fun flag(key: String, fallback: Boolean = false): Boolean = handle.get<Boolean>(key) ?: fallback

    /** A row of chips. Stored as a list, because a Set is not something a Bundle takes. */
    fun chips(key: String, fallback: Set<String> = emptySet()): Set<String> =
        handle.get<ArrayList<String>>(key)?.toSet() ?: fallback

    /** A nullable single choice. Absent and "chosen nothing" are the same thing here. */
    fun choice(key: String, fallback: String? = null): String? = handle.get<String>(key) ?: fallback

    fun put(key: String, value: String) {
        handle[key] = value
    }

    fun put(key: String, value: Boolean) {
        handle[key] = value
    }

    fun put(key: String, value: Set<String>) {
        handle[key] = ArrayList(value)
    }

    fun putChoice(key: String, value: String?) {
        handle[key] = value
    }

    /** Whether anything has been written yet, which is how a fresh form is told from a restored one. */
    fun isEmpty(): Boolean = handle.keys().isEmpty()
}
