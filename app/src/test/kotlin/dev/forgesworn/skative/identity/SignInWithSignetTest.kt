package dev.forgesworn.skative.identity

import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.matches
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The consumer side of Sign in with Signet: the request Skative sends, and
 * every check an answer must pass before it counts (plan 2026-10-02,
 * "Accepting an answer"). One failing test per rule.
 */
class SignInWithSignetTest {

    private val now = 1_800_000_000L
    private val request = SignInWithSignet.newRequest("wss://relay.trotters.cc", now)
    private val fx = SignInFixtures(request)

    private fun judge(wrap: dev.forgesworn.skative.protocol.NostrEvent, at: Long = now) =
        runBlocking { request.judge(wrap, at) }

    private fun assertDropped(verdict: SignInVerdict, reason: String) {
        assertIs<SignInVerdict.Dropped>(verdict, "expected a drop ($reason), got $verdict")
        assertEquals(reason, verdict.reason)
    }

    private fun query(url: String): Map<String, String> =
        URI(url).rawQuery.split("&").associate { pair ->
            val (key, value) = pair.split("=", limit = 2)
            key to URLDecoder.decode(value, "UTF-8")
        }

    // ---- The request ----------------------------------------------------

    @Test fun `the request carries every parameter My Signet's parser needs, encoded`() {
        val url = request.url()
        assertTrue(url.startsWith("https://mysignet.app/?auth=1&"), url)
        val params = query(url)
        assertEquals("1", params["auth"])
        assertEquals(request.challenge, params["challenge"])
        assertEquals("https://skative.org", params["origin"])
        assertEquals("Skative", params["name"])
        assertEquals("https://skative.org/signet", params["callback"])
        assertEquals(now.toString(), params["t"])
        assertEquals("wss://relay.trotters.cc", params["relay"])
        assertEquals(request.sessionPubkey, params["sessionPubkey"])
        // Encoded on the wire, exactly as the plan writes it.
        assertTrue("origin=https%3A%2F%2Fskative.org&" in url, url)
        assertTrue("callback=https%3A%2F%2Fskative.org%2Fsignet&" in url, url)
        assertTrue("relay=wss%3A%2F%2Frelay.trotters.cc&" in url, url)
    }

    @Test fun `every attempt gets a fresh challenge and a fresh session key`() {
        val again = SignInWithSignet.newRequest("wss://relay.trotters.cc", now)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(request.challenge), "32 random bytes, lowercase hex")
        assertNotEquals(request.challenge, again.challenge)
        assertNotEquals(request.sessionPubkey, again.sessionPubkey)
        assertTrue(Regex("^[0-9a-f]{64}$").matches(request.sessionPubkey))
        assertTrue(request.challenge !in request.toString(), "the challenge must stay out of logs")
    }

    @Test fun `the subscription hears a wrap My Signet backdated by thirty seconds`() = runBlocking<Unit> {
        val filter = request.filter()
        assertEquals(listOf(1059), filter.kinds)
        assertEquals(mapOf("p" to listOf(request.sessionPubkey)), filter.tags)
        assertEquals(now - 60, filter.since)
        val wrap = fx.wrap()
        assertTrue(filter.matches(wrap))
        assertTrue(filter.matches(wrap.copy(createdAt = now - 30)))
    }

    // ---- The happy path -------------------------------------------------

    @Test fun `an approval yields the persona's pubkey, name and bunker`() = runBlocking<Unit> {
        val verdict = judge(fx.wrap())
        assertIs<SignInVerdict.Approved>(verdict)
        assertEquals(fx.persona.pubkeyHex, verdict.pubkey)
        assertEquals("TestKid", verdict.displayName)
        assertEquals(fx.bunkerUri, verdict.bunkerUri)
        assertTrue("TestKid" !in verdict.toString() && "secret" !in verdict.toString(), verdict.toString())
    }

    @Test fun `an approval without a name is still an approval`() = runBlocking<Unit> {
        val verdict = judge(fx.wrap(fx.rumor(content = fx.approvalContent(displayName = null))))
        assertIs<SignInVerdict.Approved>(verdict)
        assertNull(verdict.displayName)
    }

    @Test fun `a challenge tag in upper case hex is the same challenge`() = runBlocking<Unit> {
        val auth = fx.authEvent(challenge = request.challenge.uppercase())
        assertIs<SignInVerdict.Approved>(judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))))
    }

    // ---- Rule 1: the gift wrap ------------------------------------------

    @Test fun `rule 1 -- a wrap addressed to another session key is dropped`() = runBlocking<Unit> {
        assertDropped(judge(fx.wrap(recipient = KeyGen.randomSigner().pubkeyHex)), "gift wrap did not open")
    }

    @Test fun `rule 1 -- a wrap with a bad signature is dropped`() = runBlocking<Unit> {
        val wrap = fx.wrap()
        val badSig = wrap.sig.replaceRange(0, 2, if (wrap.sig.startsWith("00")) "11" else "00")
        assertDropped(judge(wrap.copy(sig = badSig)), "gift wrap did not open")
    }

    @Test fun `rule 1 -- a rumor claiming an author the seal was not signed by is dropped`() = runBlocking<Unit> {
        val other = KeyGen.randomSigner()
        // The persona's own valid approval, re-sealed by somebody else.
        val forged = fx.wrapClaimingAuthor(fx.rumor(), sealer = other, claimedAuthor = fx.persona.pubkeyHex)
        assertDropped(judge(forged), "gift wrap did not open")
    }

    // ---- Rule 2: kind, session, status ----------------------------------

    @Test fun `rule 2 -- a rumor of the wrong kind is dropped`() = runBlocking<Unit> {
        assertDropped(judge(fx.wrap(fx.rumor(kind = 14))), "wrong rumor kind")
    }

    @Test fun `rule 2 -- an answer to another session is dropped`() = runBlocking<Unit> {
        val other = SignInWithSignet.newRequest("wss://relay.trotters.cc", now).challenge
        assertDropped(judge(fx.wrap(fx.rumor(session = other))), "another session")
    }

    @Test fun `rule 2 -- an answer with no status is dropped`() = runBlocking<Unit> {
        assertDropped(judge(fx.wrap(fx.rumor(status = null))), "no status tag")
    }

    // ---- Rule 3: denial -------------------------------------------------

    @Test fun `rule 3 -- a denial for this challenge is a decline`() = runBlocking<Unit> {
        assertEquals(SignInVerdict.Declined, judge(fx.denial()))
    }

    @Test fun `rule 3 -- a denial for another session's challenge is ignored`() = runBlocking<Unit> {
        val other = SignInWithSignet.newRequest("wss://relay.trotters.cc", now).challenge
        assertDropped(judge(fx.denial(session = other)), "another session")
    }

    // ---- Rule 4: the response -------------------------------------------

    @Test fun `rule 4 -- an answer for another request id is dropped`() = runBlocking<Unit> {
        val other = SignInWithSignet.newRequest("wss://relay.trotters.cc", now).challenge
        assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(requestId = other)))), "wrong request id")
    }

    @Test fun `rule 4 -- content that is not an auth response is dropped`() = runBlocking<Unit> {
        assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(type = "something-else")))), "not an auth response")
        assertDropped(judge(fx.wrap(fx.rumor(content = "not json"))), "content is not a JSON object")
    }

    @Test fun `rule 4 -- an unknown status is dropped`() = runBlocking<Unit> {
        assertDropped(judge(fx.wrap(fx.rumor(status = "pending"))), "unknown status")
    }

    // ---- Rule 5: the auth event -----------------------------------------

    @Test fun `rule 5 -- an auth event of the wrong kind is dropped`() = runBlocking<Unit> {
        val auth = fx.authEvent(kind = 22242)
        assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))), "wrong auth event kind")
    }

    @Test fun `rule 5 -- an auth event with a bad signature is dropped`() = runBlocking<Unit> {
        val auth = fx.authEvent()
        val badSig = auth.sig.replaceRange(0, 2, if (auth.sig.startsWith("00")) "11" else "00")
        assertDropped(
            judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth.copy(sig = badSig))))),
            "auth event signature does not check out",
        )
    }

    @Test fun `rule 5 -- an auth event whose contents no longer match its id is dropped`() = runBlocking<Unit> {
        val auth = fx.authEvent()
        val tampered = auth.copy(tags = listOf(listOf("challenge", request.challenge), listOf("origin", "https://evil.example")))
        assertDropped(
            judge(fx.wrap(fx.rumor(content = fx.approvalContent(tampered)))),
            "auth event signature does not check out",
        )
    }

    @Test fun `rule 5 -- an auth event for another challenge is dropped`() = runBlocking<Unit> {
        val other = SignInWithSignet.newRequest("wss://relay.trotters.cc", now).challenge
        val auth = fx.authEvent(challenge = other)
        assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))), "auth event for another challenge")
    }

    @Test fun `rule 5 -- an auth event for another origin is dropped, even one slash off`() = runBlocking<Unit> {
        for (origin in listOf("https://evil.example", "https://skative.org/", "https://Skative.org", "http://skative.org")) {
            val auth = fx.authEvent(origin = origin)
            assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))), "auth event for another origin")
        }
    }

    @Test fun `rule 5 -- a stale or future auth event is dropped`() = runBlocking<Unit> {
        for (createdAt in listOf(now - 301, now + 301)) {
            val auth = fx.authEvent(createdAt = createdAt)
            assertDropped(judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))), "auth event is stale")
        }
        val edge = fx.authEvent(createdAt = now - 300)
        assertIs<SignInVerdict.Approved>(judge(fx.wrap(fx.rumor(content = fx.approvalContent(edge)))))
    }

    // ---- Rule 6: one persona throughout ---------------------------------

    @Test fun `rule 6 -- an auth event signed by a key other than the seal's is dropped`() = runBlocking<Unit> {
        val auth = fx.authEvent(signer = KeyGen.randomSigner())
        assertDropped(
            judge(fx.wrap(fx.rumor(content = fx.approvalContent(auth)))),
            "auth event and seal signed by different keys",
        )
    }

    // ---- Rule 7: a fresh answer -----------------------------------------

    @Test fun `rule 7 -- a stale answer is dropped`() = runBlocking<Unit> {
        // The auth event is fresh at `now`; only the rumor is old.
        assertDropped(judge(fx.wrap(fx.rumor(createdAt = now - 301))), "answer is stale")
    }

    // ---- Rules 8 and 9 --------------------------------------------------

    @Test fun `rule 9 -- an approval with no bunker, or one that does not parse, has none`() = runBlocking<Unit> {
        val log = mutableListOf<String>()
        val missing = request.judge(fx.wrap(fx.rumor(content = fx.approvalContent(bunkerUri = null))), now) { log += it }
        assertIs<SignInVerdict.Approved>(missing)
        assertNull(missing.bunkerUri)
        val broken = request.judge(fx.wrap(fx.rumor(content = fx.approvalContent(bunkerUri = "bunker://nope"))), now) { log += it }
        assertIs<SignInVerdict.Approved>(broken)
        assertNull(broken.bunkerUri)
        assertEquals(listOf("approved without a bunker URI", "approved with a bunker URI that does not parse"), log)
    }

    @Test fun `rule 8 -- the persona's name is cleaned before anything sees it`() {
        assertEquals("TestKid", sanitisePersonaName("  TestKid \n"))
        assertEquals("TestKid", sanitisePersonaName("Test\u0000Kid"))
        assertEquals("TestKid", sanitisePersonaName("Test‮Kid​"))
        assertEquals("TestKid", sanitisePersonaName("\u0007Test\u009fKid⁦"))
        assertNull(sanitisePersonaName("   "))
        assertNull(sanitisePersonaName("\u0000​"))
        assertNull(sanitisePersonaName(null))
        assertEquals("a".repeat(64), sanitisePersonaName("a".repeat(100)))
        // A cap that would split an emoji drops the whole character.
        val name = "a".repeat(63) + "🛹"
        assertEquals("a".repeat(63), sanitisePersonaName(name))
        assertEquals("Søren 🛹", sanitisePersonaName("Søren 🛹"))
    }

    @Test fun `rule 8 -- an approval's name arrives cleaned`() = runBlocking<Unit> {
        val verdict = judge(fx.wrap(fx.rumor(content = fx.approvalContent(displayName = " ‮TestKid\u0000 "))))
        assertIs<SignInVerdict.Approved>(verdict)
        assertEquals("TestKid", verdict.displayName)
        val blank = judge(fx.wrap(fx.rumor(content = fx.approvalContent(displayName = " ​ "))))
        assertIs<SignInVerdict.Approved>(blank)
        assertNull(blank.displayName)
    }
}
