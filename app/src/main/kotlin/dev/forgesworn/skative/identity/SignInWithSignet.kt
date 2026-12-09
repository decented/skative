package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.Entropy
import dev.forgesworn.skative.protocol.Filter
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.LocalSigner
import dev.forgesworn.skative.protocol.Nip46
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.hexEquals
import dev.forgesworn.skative.protocol.toHex
import dev.forgesworn.skative.protocol.verify
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLEncoder
import kotlin.math.abs

/**
 * Sign in with Signet, the consumer side (plan 2026-10-02).
 *
 * The `nostrconnect://` pairing proves who signs, but nothing on it carries
 * the persona's name. My Signet's own sign-in returns, from one approval, the
 * persona pubkey (proven by a signed challenge), the persona's handle, and a
 * `bunker://` URI to sign with. Skative implements only the receiving end of
 * that existing protocol; the reference consumer is signet-verify's
 * `waitForAuthResponse`, whose checks this follows one for one.
 *
 * The answer comes back over a relay, gift-wrapped (NIP-59) to a throwaway
 * session key that lives only in [SignInRequest]: never persisted, never the
 * NIP-46 transport key.
 */
object SignInWithSignet {

    /**
     * The origin My Signet signs into the auth event. One constant, used in
     * the URL and in the check, compared exactly: no trailing slash, no case
     * folding.
     */
    const val ORIGIN: String = "https://skative.org"

    /**
     * Required by My Signet's parser (https, same origin as [ORIGIN]) but
     * unused in relay mode; nothing is hosted there.
     */
    const val CALLBACK: String = "https://skative.org/signet"

    /** The app name My Signet shows on its approval screen. */
    const val APP_NAME: String = "Skative"

    /** Where the request goes; opened pinned to the app when it is installed. */
    internal const val MY_SIGNET_URL: String = "https://mysignet.app/"

    /** The rumor kind My Signet answers with, approval or denial. */
    const val RESPONSE_KIND: Int = 29999

    /** The signed challenge inside an approval. */
    const val AUTH_EVENT_KIND: Int = 21236

    /** signet-verify's `AUTH_FRESHNESS_WINDOW_SEC`: the answer and its auth event are both this fresh. */
    const val FRESHNESS_SECONDS: Long = 300

    /**
     * How far before the request the subscription's `since` reaches. My
     * Signet backdates its wrap by up to 30 s, and phone clocks disagree.
     */
    const val SINCE_SLACK_SECONDS: Long = 60

    /** signet-verify's cap on a persona's handle. */
    const val NAME_MAX_CHARS: Int = 64

    // Failure reasons the coordinator ends an attempt with, mapped to copy by
    // `pairingFailureCopy`. Static strings: none carries anything the answer
    // said.

    /** The rider tapped Deny in My Signet. */
    const val DECLINED: String = "declined in My Signet"

    /**
     * An approval with no usable `bunker://` URI. Expected for a direct child
     * persona: My Signet hands a child no bunker (signet-app A44).
     */
    const val NO_BUNKER: String = "the profile came back without a bunker to sign with"

    /** The bunker's `get_public_key` is not the pubkey that signed the challenge. */
    const val WRONG_PROFILE: String = "My Signet's signer answered as a different profile"

    /** Nothing valid arrived within the pairing timeout. */
    const val NO_ANSWER: String = "My Signet did not answer the sign-in"

    /**
     * The relay CLOSED the subscription -- it refuses to serve gift wraps to
     * the session key, e.g. auth-required on kind 1059 `#p` -- so no answer
     * can ever reach this attempt there. Ending at once beats a three-minute
     * wait for an answer that cannot arrive.
     */
    const val RELAY_REFUSED: String = "the relay refused to pass on My Signet's answer"

    /**
     * More than one relay was tried and none would carry the sign-in. The
     * headline for that says nothing about any one relay: the list of what
     * each one did explains.
     */
    const val ALL_RELAYS_FAILED: String = "no relay would carry the sign-in"

    /** The relay list was empty, so there was nowhere to listen. */
    const val NO_RELAY: String = "no relay to sign in over"

    /** A fresh request: new challenge, new session key, nothing reused from any earlier attempt. */
    fun newRequest(relay: String, nowSeconds: Long = System.currentTimeMillis() / 1000): SignInRequest =
        SignInRequest(
            challenge = Entropy.bytes(32).toHex(),
            sessionSigner = KeyGen.randomSigner(),
            issuedAt = nowSeconds,
            relay = relay,
        )

    internal fun encode(value: String): String =
        // URLEncoder is form encoding; a space would come out as '+'. None of
        // the values here has one, but %20 is right for a query either way.
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

/**
 * One sign-in attempt. [challenge] doubles as the request id, as My Signet's
 * parser makes it. [sessionSigner] opens the answer and exists nowhere else.
 */
class SignInRequest internal constructor(
    val challenge: String,
    internal val sessionSigner: LocalSigner,
    val issuedAt: Long,
    val relay: String,
) {
    val sessionPubkey: String get() = sessionSigner.pubkeyHex

    /** The link that opens My Signet's approval screen. */
    fun url(): String = SignInWithSignet.MY_SIGNET_URL + "?" + listOf(
        "auth" to "1",
        "challenge" to challenge,
        "origin" to SignInWithSignet.ORIGIN,
        "name" to SignInWithSignet.APP_NAME,
        "callback" to SignInWithSignet.CALLBACK,
        "t" to issuedAt.toString(),
        "relay" to relay,
        "sessionPubkey" to sessionPubkey,
    ).joinToString("&") { (key, value) -> "$key=${SignInWithSignet.encode(value)}" }

    /** What to subscribe to on [relay]: gift wraps addressed to the session key. */
    fun filter(): Filter = Filter(
        kinds = listOf(Nip59.WRAP_KIND),
        tags = mapOf("p" to listOf(sessionPubkey)),
        since = issuedAt - SignInWithSignet.SINCE_SLACK_SECONDS,
    )

    /** Never prints the challenge: a log line must not be enough to forge a denial. */
    override fun toString(): String = "SignInRequest(issuedAt=$issuedAt)"
}

/** What one gift wrap on the sign-in subscription turned out to be. */
sealed interface SignInVerdict {

    /**
     * A valid approval from [pubkey]. [bunkerUri] is null when My Signet
     * sent none, or one that does not parse -- both mean "this profile cannot
     * sign for Skative from My Signet", and the attempt ends there.
     */
    class Approved(val pubkey: String, val displayName: String?, val bunkerUri: String?) : SignInVerdict {
        /** The name and the bunker secret stay out of any log line. */
        override fun toString(): String = "Approved(hasName=${displayName != null}, hasBunker=${bunkerUri != null})"
    }

    /**
     * The rider declined. Not authenticated -- a denial's seal is signed by a
     * throwaway key and names nobody -- so all it can do is end the attempt.
     */
    data object Declined : SignInVerdict

    /** Not an answer to this request, or not a valid one. [reason] is static text, never content. */
    data class Dropped(val reason: String) : SignInVerdict
}

private val ANSWER_JSON = Json { ignoreUnknownKeys = true }

/**
 * Judges one gift wrap against this request: every check, in the plan's
 * order (signet-verify's `waitForAuthResponse` makes the same ones), and the
 * first that fails drops the event.
 *
 * [log] hears why an approval came without a usable bunker; drops say why
 * in [SignInVerdict.Dropped]. Neither ever carries the challenge, the name
 * or a URI.
 */
suspend fun SignInRequest.judge(
    wrap: NostrEvent,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
    log: (String) -> Unit = {},
): SignInVerdict {
    // 1. Unwrap with the session key. Nip59 checks the wrap's and the seal's
    //    id and signature, an untagged kind 13 seal, and that the rumor's
    //    author is the seal's signer.
    val (rumor, author) = try {
        Nip59.unwrap(wrap, sessionSigner)
    } catch (cancellation: CancellationException) {
        // Not a bad wrap: the attempt itself was cancelled, and swallowing it
        // would let a cancelled wait carry on judging.
        throw cancellation
    } catch (_: Exception) {
        return SignInVerdict.Dropped("gift wrap did not open")
    }

    // 2. A Signet answer, to this challenge.
    if (rumor.kind != SignInWithSignet.RESPONSE_KIND) return SignInVerdict.Dropped("wrong rumor kind")
    val session = rumor.tagValue("session") ?: return SignInVerdict.Dropped("no session tag")
    if (session.lowercase() != challenge) return SignInVerdict.Dropped("another session")
    val status = rumor.tagValue("status") ?: return SignInVerdict.Dropped("no status tag")

    // 3. A denial for this challenge ends the attempt, without naming anybody.
    if (status == "rejected") return SignInVerdict.Declined

    // 4. An approval, for this request.
    if (status != "approved") return SignInVerdict.Dropped("unknown status")
    val content = runCatching { ANSWER_JSON.parseToJsonElement(rumor.content) as? JsonObject }.getOrNull()
        ?: return SignInVerdict.Dropped("content is not a JSON object")
    if (content.string("type") != "signet-auth-response") return SignInVerdict.Dropped("not an auth response")
    if (content.string("requestId") != challenge) return SignInVerdict.Dropped("wrong request id")

    // 5. The signed challenge.
    val authJson = content["authEvent"] as? JsonObject ?: return SignInVerdict.Dropped("no auth event")
    val authEvent = runCatching { NostrEvent.fromJson(authJson) }.getOrNull()
        ?: return SignInVerdict.Dropped("malformed auth event")
    if (authEvent.kind != SignInWithSignet.AUTH_EVENT_KIND) return SignInVerdict.Dropped("wrong auth event kind")
    // Recomputes the id from the contents, then checks the Schnorr signature.
    if (!authEvent.verify()) return SignInVerdict.Dropped("auth event signature does not check out")
    if (authEvent.tagValue("challenge")?.lowercase() != challenge) return SignInVerdict.Dropped("auth event for another challenge")
    if (authEvent.tagValue("origin") != SignInWithSignet.ORIGIN) return SignInVerdict.Dropped("auth event for another origin")
    if (abs(nowSeconds - authEvent.createdAt) > SignInWithSignet.FRESHNESS_SECONDS) {
        return SignInVerdict.Dropped("auth event is stale")
    }

    // 6. The persona that signed the challenge also sealed the answer.
    if (!authEvent.pubkey.hexEquals(author)) return SignInVerdict.Dropped("auth event and seal signed by different keys")

    // 7. The answer itself is fresh: a relay may serve an old one.
    if (abs(nowSeconds - rumor.createdAt) > SignInWithSignet.FRESHNESS_SECONDS) {
        return SignInVerdict.Dropped("answer is stale")
    }

    // 8. The name, cleaned for display. Optional: a rider may not share it.
    val displayName = sanitisePersonaName(content.string("displayName"))

    // 9. The bunker to sign with. Its absence is not a fault -- a direct
    //    child persona gets none -- but Skative cannot use a login that
    //    cannot sign, so the coordinator ends the attempt on a null.
    val rawBunker = content.string("bunkerUri")
    val bunkerUri = when {
        rawBunker == null -> null.also { log("approved without a bunker URI") }
        Nip46.parseBunkerUri(rawBunker.trim()) == null -> null.also { log("approved with a bunker URI that does not parse") }
        else -> rawBunker.trim()
    }
    return SignInVerdict.Approved(authEvent.pubkey.lowercase(), displayName, bunkerUri)
}

/** A string field, or null when it is absent or not a string. */
private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * signet-verify's `sanitiseDisplayName`: drop control characters and the
 * invisible / direction-changing ones a handle could hide behind, trim, cap at
 * [SignInWithSignet.NAME_MAX_CHARS]. Empty is absent.
 *
 * One difference: a cap that would split a surrogate pair drops its first
 * half too, rather than leave a broken character at the end.
 */
internal fun sanitisePersonaName(raw: String?): String? {
    if (raw == null) return null
    val cleaned = raw.filterNot(::hiddenInAName).trim()
    var capped = if (cleaned.length > SignInWithSignet.NAME_MAX_CHARS) {
        cleaned.substring(0, SignInWithSignet.NAME_MAX_CHARS)
    } else {
        cleaned
    }
    if (capped.isNotEmpty() && capped.last().isHighSurrogate()) capped = capped.dropLast(1)
    return capped.takeIf { it.isNotEmpty() }
}

private fun hiddenInAName(c: Char): Boolean {
    val code = c.code
    return code <= 0x1f ||
        code in 0x7f..0x9f ||
        code in 0x200b..0x200f ||
        code in 0x2028..0x202e ||
        code in 0x2066..0x2069
}
