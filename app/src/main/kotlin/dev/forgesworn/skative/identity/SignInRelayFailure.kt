package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.Nip46Exception
import java.io.IOException
import java.net.SocketTimeoutException

/** Why one relay could not carry a sign-in, as short as the rider needs it. */
enum class RelayFailureKind {
    /** It took the connection and then did not answer in time. */
    TIMEOUT,

    /** The socket could not be opened (no route, refused, DNS, TLS). */
    CONNECT,

    /** It answered, and CLOSED the subscription. */
    CLOSED,

    /** Anything else. */
    OTHER,
}

/** One relay a sign-in tried, by host, and how it failed. */
data class RelayAttempt(val host: String, val kind: RelayFailureKind)

/** Which relay of how many a sign-in is on, for the waiting row. */
data class RelayProgress(val attempt: Int, val count: Int)

/**
 * A relay's failure to carry a sign-in, with its [kind]. The message stays
 * what it always was ([dev.forgesworn.skative.protocol.Nip46Client.NO_RELAY_REACHABLE]
 * or [SignInWithSignet.RELAY_REFUSED]), so anything that reads only the
 * message behaves as before; the kind is what the connector alone knows, since
 * it is the one that saw the real exception.
 */
class SignInRelayException(val kind: RelayFailureKind, message: String) : Nip46Exception(message)

/** The relay took the connection but did not finish opening it within the limit. */
class RelayConnectTimeout(message: String) : IOException(message)

/** Which kind of failure [failure] is. */
fun relayFailureKind(failure: Throwable): RelayFailureKind = when {
    failure is SignInRelayException -> failure.kind
    failure is Nip46Exception && failure.message == SignInWithSignet.RELAY_REFUSED -> RelayFailureKind.CLOSED
    failure is SocketTimeoutException || failure is RelayConnectTimeout -> RelayFailureKind.TIMEOUT
    failure is IOException -> RelayFailureKind.CONNECT
    else -> RelayFailureKind.OTHER
}

/**
 * "relay.trotters.cc: couldn't connect · nos.lol: closed the request": each
 * relay tried with its short reason, [phrase] giving the words for a kind
 * (the screen supplies them from its string resources).
 */
fun relayFailureSummary(attempts: List<RelayAttempt>, phrase: (RelayFailureKind) -> String): String =
    attempts.joinToString(" · ") { "${it.host}: ${phrase(it.kind)}" }
