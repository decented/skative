package dev.forgesworn.skative.identity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The one door every "this needs an account" tap goes through (login-gate
 * plan, part C).
 *
 * Logged out, the app is a read-only directory: nothing that is the rider's
 * own -- filming or importing, the bag, their timeline, clips, trains,
 * friends, or a directory action that writes (claim a spot, flag, RSVP,
 * vouch, zap...) -- runs on a tap. Instead the tap is remembered here and the
 * "Log in with My Signet" sheet opens; when the pairing succeeds, the
 * remembered tap runs, in place of the screen catching [NotLoggedIn] after
 * the fact.
 *
 * App-scoped, like [SignerProvider] and `SignetPairingCoordinator`: a tap
 * queued here outlives the screen that queued it, the same way a pairing
 * outlives the screen that started it.
 */
class LoginGate(private val signers: SignerProvider) {

    private val _pendingAction = MutableStateFlow<(() -> Unit)?>(null)
    private data class BoundAction(val id: String, val argument: Any?, val returnRoute: String?)
    private var pendingBinding: BoundAction? = null
    private val actions = mutableMapOf<String, (Any?) -> Unit>()
    private val _bindingsVersion = MutableStateFlow(0)
    val bindingsVersion: StateFlow<Int> = _bindingsVersion.asStateFlow()

    /** The recreated screen registers its current launcher/state rather than retaining the old screen. */
    fun registerAction(id: String, action: (Any?) -> Unit): () -> Unit {
        actions[id] = action
        _bindingsVersion.value++
        return {
            if (actions[id] === action) {
                actions.remove(id)
                _bindingsVersion.value++
            }
        }
    }

    fun runGated(id: String, argument: Any? = Unit, returnRoute: String? = null) {
        if (signers.loggedIn) actions[id]?.invoke(argument) else {
            pendingBinding = BoundAction(id, argument, returnRoute)
            // Only a marker: it captures no screen, state, viewmodel or launcher.
            _pendingAction.value = { }
        }
    }

    /** Carry only the guest's action arguments into the new signed-in screen. */
    internal fun handOffTo(next: LoginGate): String? {
        val binding = pendingBinding ?: return null
        next.pendingBinding = binding
        next._pendingAction.value = { }
        dismiss()
        return binding.returnRoute
    }

    /** A pending tap, including while first-run setup has replaced the login sheet. */
    val pendingAction: StateFlow<(() -> Unit)?> = _pendingAction.asStateFlow()

    /**
     * Runs [action] now if logged in; otherwise opens the login sheet and
     * runs [action] once a login succeeds.
     *
     * Only one tap can be queued at a time -- a second gated tap while the
     * sheet is already open replaces the first, since a rider looking at the
     * sheet can only have meant the tap that is now on screen.
     */
    fun runGated(action: () -> Unit) {
        pendingBinding = null
        if (signers.loggedIn) action() else _pendingAction.value = action
    }

    /** The sheet was dismissed without logging in: the queued tap is dropped. */
    fun dismiss() {
        pendingBinding = null
        _pendingAction.value = null
    }

    /** First-run screens must finish before the live screen can resume its tap. */
    fun resumePending(ready: Boolean): Boolean {
        if (!ready || !signers.loggedIn) return false
        val binding = pendingBinding
        if (binding != null) {
            val action = actions[binding.id] ?: return false
            dismiss()
            action(binding.argument)
            return true
        }
        val action = takePending() ?: return false
        action()
        return true
    }

    /** Takes and clears the queued tap, for the sheet host to run once login succeeds. */
    fun takePending(): (() -> Unit)? {
        if (pendingBinding != null) return null // Bound actions must be dispatched to their current host.
        val action = _pendingAction.value
        _pendingAction.value = null
        return action
    }
}
