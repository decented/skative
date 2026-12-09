package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

/**
 * Builds Sign in with Signet answers the way My Signet does (signet-app
 * App.tsx relay branch, signet `relay-events.ts`, `relay-publish.ts`
 * `giftWrap`), with Skative's own NIP-44, NIP-59 and Schnorr, so the tests
 * exercise the real wire format rather than a hand-made shortcut.
 *
 * Every wrap is backdated 0-30 s, as Signet's is: `Nip59.wrap`'s default of
 * up to two days would fall outside the subscription's `since`.
 */
class SignInFixtures(
    val challenge: String,
    val sessionPubkey: String,
    val now: Long,
    val persona: LocalSigner = KeyGen.randomSigner(),
) {
    constructor(request: SignInRequest, persona: LocalSigner = KeyGen.randomSigner()) :
        this(request.challenge, request.sessionPubkey, request.issuedAt, persona)

    /** From the link the coordinator opened My Signet with, as My Signet itself reads it. */
    constructor(url: String, persona: LocalSigner) : this(
        challenge = queryParam(url, "challenge"),
        sessionPubkey = queryParam(url, "sessionPubkey"),
        now = System.currentTimeMillis() / 1000,
        persona = persona,
    )

    /** The bunker My Signet would hand over, secret included. */
    val bunkerSigner: LocalSigner = KeyGen.randomSigner()
    val bunkerUri: String get() = "bunker://${bunkerSigner.pubkeyHex}?relay=wss%3A%2F%2Frelay.test&secret=pairing-secret"

    /** The kind 21236 the persona signs over the challenge and origin. */
    fun authEvent(
        signer: LocalSigner = persona,
        kind: Int = SignInWithSignet.AUTH_EVENT_KIND,
        challenge: String = this.challenge,
        origin: String = SignInWithSignet.ORIGIN,
        createdAt: Long = now,
    ): NostrEvent = signer.signBlocking(
        UnsignedEvent(
            kind = kind,
            createdAt = createdAt,
            tags = listOf(listOf("challenge", challenge), listOf("origin", origin)),
            content = "",
        ),
    )

    /** The approval's content: `{type, requestId, authEvent, displayName?, bunkerUri?}`. */
    fun approvalContent(
        authEvent: NostrEvent = authEvent(),
        type: String = "signet-auth-response",
        requestId: String = challenge,
        displayName: String? = "TestKid",
        bunkerUri: String? = this.bunkerUri,
    ): String = buildJsonObject {
        put("type", type)
        put("requestId", requestId)
        put("authEvent", authEvent.toJson())
        displayName?.let { put("displayName", it) }
        bunkerUri?.let { put("bunkerUri", it) }
    }.toString()

    fun rumor(
        content: String = approvalContent(),
        session: String = challenge,
        status: String? = "approved",
        kind: Int = SignInWithSignet.RESPONSE_KIND,
        createdAt: Long = now,
    ): UnsignedEvent = UnsignedEvent(
        kind = kind,
        createdAt = createdAt,
        tags = buildList {
            add(listOf("session", session))
            status?.let { add(listOf("status", it)) }
        },
        content = content,
    )

    /** Gift-wraps [rumor], sealed by [sealer], to [recipient] (the session key by default). */
    suspend fun wrap(
        rumor: UnsignedEvent = rumor(),
        sealer: LocalSigner = persona,
        recipient: String = sessionPubkey,
    ): NostrEvent = Nip59.wrap(
        rumor = rumor,
        senderSigner = sealer,
        recipientPubkey = recipient,
        nowSeconds = now,
        backdate = { Random.nextLong(0, 31) },
    )

    /** My Signet's denial: sealed by a throwaway key, empty content, carrying nobody's identity. */
    suspend fun denial(session: String = challenge): NostrEvent =
        wrap(rumor(content = "", session = session, status = "rejected"), sealer = KeyGen.randomSigner())

    /**
     * A seal by [sealer] around a rumor that claims [claimedAuthor] wrote it:
     * the one forgery an unsigned rumor allows. Built by hand, because
     * `Nip59.wrap` always names the sealer as the author.
     */
    fun wrapClaimingAuthor(rumor: UnsignedEvent, sealer: LocalSigner, claimedAuthor: String): NostrEvent {
        val recipient = sessionPubkey
        val sealContent = dev.forgesworn.skative.protocol.Nip44.encrypt(
            rumor.toRumorJson(claimedAuthor).toString(),
            sealer.conversationKey(recipient),
        )
        val seal = sealer.signBlocking(UnsignedEvent(Nip59.SEAL_KIND, now, emptyList(), sealContent))
        val ephemeral = KeyGen.randomSigner()
        val wrapContent = dev.forgesworn.skative.protocol.Nip44.encrypt(
            seal.toCompactJson(),
            ephemeral.conversationKey(recipient),
        )
        return ephemeral.signBlocking(
            UnsignedEvent(Nip59.WRAP_KIND, now, listOf(listOf("p", recipient)), wrapContent),
        )
    }
}

/** One query parameter of [url], decoded. */
fun queryParam(url: String, name: String): String =
    java.net.URI(url).rawQuery.split("&")
        .map { it.split("=", limit = 2) }
        .first { it[0] == name }
        .let { java.net.URLDecoder.decode(it[1], "UTF-8") }
