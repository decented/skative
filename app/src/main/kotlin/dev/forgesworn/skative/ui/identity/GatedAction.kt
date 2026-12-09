package dev.forgesworn.skative.ui.identity

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import dev.forgesworn.skative.identity.LoginGate

/** Queued taps carry data; the active screen supplies the callback after setup or recreation. */
@Composable
internal fun <T> rememberGatedAction(gate: LoginGate, id: String, returnRoute: String? = null, action: (T) -> Unit): (T) -> Unit {
    val latestAction by rememberUpdatedState(action)
    DisposableEffect(gate, id) {
        val unregister = gate.registerAction(id) { argument ->
            @Suppress("UNCHECKED_CAST")
            latestAction(argument as T)
        }
        onDispose { unregister() }
    }
    return remember(gate, id, returnRoute) { { argument -> gate.runGated(id, argument, returnRoute) } }
}
