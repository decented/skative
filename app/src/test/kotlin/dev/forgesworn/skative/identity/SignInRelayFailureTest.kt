package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.Nip46Client
import dev.forgesworn.skative.protocol.Nip46Exception
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals

class SignInRelayFailureTest {

    @Test fun `a timeout of any sort is a timeout`() {
        assertEquals(RelayFailureKind.TIMEOUT, relayFailureKind(SocketTimeoutException("timeout")))
        assertEquals(RelayFailureKind.TIMEOUT, relayFailureKind(RelayConnectTimeout("did not finish connecting")))
    }

    @Test fun `a socket that cannot be opened is a connect failure`() {
        assertEquals(RelayFailureKind.CONNECT, relayFailureKind(ConnectException("refused")))
        assertEquals(RelayFailureKind.CONNECT, relayFailureKind(UnknownHostException("no such host")))
        assertEquals(RelayFailureKind.CONNECT, relayFailureKind(SSLHandshakeException("bad cert")))
        assertEquals(RelayFailureKind.CONNECT, relayFailureKind(IOException("no route to host")))
    }

    @Test fun `a refusal is a closed request`() {
        assertEquals(RelayFailureKind.CLOSED, relayFailureKind(Nip46Exception(SignInWithSignet.RELAY_REFUSED)))
        assertEquals(
            RelayFailureKind.CLOSED,
            relayFailureKind(SignInRelayException(RelayFailureKind.CLOSED, SignInWithSignet.RELAY_REFUSED)),
        )
    }

    @Test fun `the connector's own kind is kept`() {
        assertEquals(
            RelayFailureKind.TIMEOUT,
            relayFailureKind(SignInRelayException(RelayFailureKind.TIMEOUT, Nip46Client.NO_RELAY_REACHABLE)),
        )
    }

    @Test fun `anything else is other`() {
        assertEquals(RelayFailureKind.OTHER, relayFailureKind(IllegalStateException("boom")))
        assertEquals(RelayFailureKind.OTHER, relayFailureKind(Nip46Exception("something else")))
    }

    private val phrases = mapOf(
        RelayFailureKind.TIMEOUT to "didn't answer in time",
        RelayFailureKind.CONNECT to "couldn't connect",
        RelayFailureKind.CLOSED to "closed the request",
        RelayFailureKind.OTHER to "failed",
    )

    @Test fun `every relay tried is named with its reason`() {
        assertEquals(
            "relay.trotters.cc: couldn't connect · nos.lol: closed the request",
            relayFailureSummary(
                listOf(
                    RelayAttempt("relay.trotters.cc", RelayFailureKind.CONNECT),
                    RelayAttempt("nos.lol", RelayFailureKind.CLOSED),
                ),
            ) { phrases.getValue(it) },
        )
    }

    @Test fun `one relay has no separator and none has no text`() {
        assertEquals(
            "nos.lol: didn't answer in time",
            relayFailureSummary(listOf(RelayAttempt("nos.lol", RelayFailureKind.TIMEOUT))) { phrases.getValue(it) },
        )
        assertEquals("", relayFailureSummary(emptyList()) { phrases.getValue(it) })
    }
}
