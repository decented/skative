package dev.forgesworn.skative.ui.nav

import dev.forgesworn.skative.identity.SignerProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A destination survives onboarding and recreation without keeping an old navigation controller. */
class LoginNavigation(private val signers: SignerProvider) {
    data class Request(val owner: String, val route: String, val tab: Boolean)
    private val _pending = MutableStateFlow<Request?>(null)
    val pending = _pending.asStateFlow()

    /**
     * [owner], when the tap that asked carries one (an inbox notification
     * does), is the rider it was meant for: if somebody else is logged in now
     * the request is dropped, rather than taking them to the other rider's game.
     */
    fun request(route: String, tab: Boolean = false, owner: String? = null) {
        val me = signers.requirePubkey()
        if (owner != null && !owner.equals(me, ignoreCase = true)) return
        _pending.value = Request(me, route, tab)
    }

    fun consume(request: Request) { _pending.compareAndSet(request, null) }
}
