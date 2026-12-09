package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.matches
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * One approved answer produced outside Skative -- by the nostr-tools that
 * signet-app ships, following signet-app's own `giftWrap`, its auth response
 * template and its challenge signing -- must pass Skative's checks. Skative's
 * other fixtures are built with its own NIP-44 and NIP-59, so they cannot
 * catch a disagreement about the wire format (JSON escaping in the rumor id,
 * the seal's shape); this one can.
 *
 * `signet/sign-in-approved.json` was generated once with fixed keys; its
 * session key is a test key and grants nothing.
 */
class SignInSignetCrossCheckTest {

    @Test fun `an approval built the way My Signet builds it is accepted`() = runBlocking<Unit> {
        val text = requireNotNull(javaClass.classLoader.getResource("signet/sign-in-approved.json")).readText()
        val fixture = Json.parseToJsonElement(text).jsonObject
        fun field(name: String) = fixture.getValue(name).jsonPrimitive.content
        val now = fixture.getValue("now").jsonPrimitive.long
        val request = SignInRequest(
            challenge = field("challenge"),
            sessionSigner = LocalSigner(field("sessionSecretKey")),
            issuedAt = now,
            relay = "wss://relay.trotters.cc",
        )
        val wrap = NostrEvent.fromJson(fixture.getValue("wrap").jsonObject)

        val verdict = request.judge(wrap, nowSeconds = now)

        assertIs<SignInVerdict.Approved>(verdict)
        assertEquals(field("personaPubkey"), verdict.pubkey)
        assertEquals(field("displayName"), verdict.displayName)
        assertEquals(field("bunkerUri"), verdict.bunkerUri)
        // And the wrap is one the sign-in subscription would have been sent.
        assertEquals(true, request.filter().matches(wrap))
    }
}
