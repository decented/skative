package dev.forgesworn.skative.ui.identity

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.forgesworn.skative.R
import dev.forgesworn.skative.identity.RelayAttempt
import dev.forgesworn.skative.identity.RelayFailureKind
import dev.forgesworn.skative.identity.relayFailureSummary

/**
 * "relay.trotters.cc: couldn't connect · nos.lol: closed the request" for a
 * sign-in that no relay would carry, or null when there is nothing to list.
 */
@Composable
internal fun relayFailureText(attempts: List<RelayAttempt>): String? {
    if (attempts.isEmpty()) return null
    val timeout = stringResource(R.string.relay_failure_timeout)
    val connect = stringResource(R.string.relay_failure_connect)
    val closed = stringResource(R.string.relay_failure_closed)
    val other = stringResource(R.string.relay_failure_other)
    return relayFailureSummary(attempts) { kind ->
        when (kind) {
            RelayFailureKind.TIMEOUT -> timeout
            RelayFailureKind.CONNECT -> connect
            RelayFailureKind.CLOSED -> closed
            RelayFailureKind.OTHER -> other
        }
    }
}
