package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.QuietSigner
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.VouchMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Gift wraps that arrive while My Signet is quiet (decisions v0.2 §45): kept,
 * not dropped, and opened in one go when Signet answers.
 */
class HeldGiftWrapTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val session = QuietSigner()

    /** Every read a millisecond later, so "the back of the line" is a real place. */
    private var clock = 1_000L

    private val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(session, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
    }

    private val feed by lazy {
        FeedSync(
            db = db,
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = RelayPool(scope = scope, initialRelays = listOf("wss://nowhere.example"), transportFactory = { DeadTransport() }),
            now = { clock++ },
        )
    }

    private val filmer = KeyGen.randomSigner()

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

    /** A vouch from [filmer] on one of the rider's claims, wrapped to the rider. */
    private suspend fun wrappedVouch(claimId: String): NostrEvent = Nip59.wrap(
        Vouch(
            claimAddress = "30580:${session.pubkeyHex}:$claimId",
            claimantPubkey = session.pubkeyHex,
            claimContentHash = "aa".repeat(32),
            method = VouchMethod.WATCHED_VIDEO,
        ).toUnsigned(),
        filmer,
        session.pubkeyHex,
    )

    private suspend fun signetGoesQuiet() {
        session.quiet = true
        runCatching { signers.requireSigner().sign(UnsignedEvent(kind = 1, createdAt = 1)) }
        check(!signers.signetReachable.value)
    }

    private fun signetAnswers() {
        session.quiet = false
        signers.attachSession(session)
        check(signers.signetReachable.value)
    }

    @Test
    fun `wraps that arrive while My Signet is quiet wait, and open when it answers`() = runBlocking {
        signetGoesQuiet()
        val first = wrappedVouch("claim-1")
        val second = wrappedVouch("claim-2")

        feed.receiveGiftWrap(first)
        feed.receiveGiftWrap(second)
        feed.receiveGiftWrap(first)

        assertTrue(db.vouchDao().all().isEmpty(), "nothing is shown from a wrap nobody has opened")
        assertEquals(2, db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).size, "held once each")

        signetAnswers()
        feed.openHeldWraps()

        assertEquals(2, db.vouchDao().all().size)
        assertTrue(db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).isEmpty())
    }

    @Test
    fun `a wrap Signet goes quiet on is held rather than dropped`() = runBlocking {
        val wrap = wrappedVouch("claim-1")
        session.quiet = true

        feed.receiveGiftWrap(wrap)

        assertEquals(listOf(wrap.id), db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).map { it.id })
        signetAnswers()
        feed.openHeldWraps()
        assertEquals(1, db.vouchDao().all().size)
    }

    @Test
    fun `a held wrap that will not open for a real reason is dropped`() = runBlocking {
        signetGoesQuiet()
        // Signed properly, but sealed to somebody else: it will never open here.
        val notOurs = Nip59.wrap(
            Vouch(
                claimAddress = "30580:${session.pubkeyHex}:claim-1",
                claimantPubkey = session.pubkeyHex,
                claimContentHash = "aa".repeat(32),
                method = VouchMethod.WATCHED_VIDEO,
            ).toUnsigned(),
            filmer,
            KeyGen.randomSigner().pubkeyHex,
        )
        feed.receiveGiftWrap(notOurs)
        assertEquals(1, db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).size)

        signetAnswers()
        feed.openHeldWraps()

        assertTrue(db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).isEmpty())
        assertTrue(db.vouchDao().all().isEmpty())
    }

    @Test
    fun `a forged wrap is not even held`() = runBlocking {
        signetGoesQuiet()
        val forged = wrappedVouch("claim-1").copy(content = "tampered")

        feed.receiveGiftWrap(forged)

        assertTrue(db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).isEmpty())
    }

    /** Signet is asked to open what is held, and says nothing: one pass. */
    private suspend fun signetTimesOutOnce() {
        session.quiet = true
        signers.attachSession(session)
        check(signers.signetReachable.value)
        feed.openHeldWraps()
        check(!signers.signetReachable.value)
    }

    @Test
    fun `a wrap Signet never answers for goes to the back, and is let go in the end`() = runBlocking {
        signetGoesQuiet()
        val stuck = wrappedVouch("claim-1")
        val behind = wrappedVouch("claim-2")
        feed.receiveGiftWrap(stuck)
        feed.receiveGiftWrap(behind)
        val me = session.pubkeyHex.lowercase()

        repeat(FeedSync.WRAP_TIMEOUTS_TO_BACK) { signetTimesOutOnce() }

        assertEquals(listOf(behind.id, stuck.id), db.heldGiftWrapDao().forRecipient(me).map { it.id })
        assertEquals(FeedSync.WRAP_TIMEOUTS_TO_BACK, db.heldGiftWrapDao().byId(stuck.id)?.decryptTimeouts)
        assertEquals(0, db.heldGiftWrapDao().byId(behind.id)?.decryptTimeouts)

        db.heldGiftWrapDao().delete(behind.id)
        repeat(FeedSync.WRAP_TIMEOUTS_TO_DROP - FeedSync.WRAP_TIMEOUTS_TO_BACK) { signetTimesOutOnce() }

        assertTrue(db.heldGiftWrapDao().forRecipient(me).isEmpty(), "ten silences in a row and it is let go")
    }

    @Test
    fun `a wrap held for one login survives another login failing to open it`() = runBlocking {
        signetGoesQuiet()
        val wrap = wrappedVouch("claim-1")
        feed.receiveGiftWrap(wrap)

        // Somebody else logs in, and a relay hands the same wrap over again
        // before the old subscription is gone.
        val somebodyElse = QuietSigner()
        signers.useSignet(somebodyElse, bunkerUri = "bunker://${somebodyElse.pubkeyHex}?relay=wss://relay.test")
        feed.receiveGiftWrap(wrap)

        session.quiet = false
        signers.useSignet(session, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
        feed.openHeldWraps()

        assertEquals(1, db.vouchDao().all().size, "opened by the login it was held for")
    }

    @Test
    fun `a login that changes while a held wrap is being opened keeps it held`() = runBlocking {
        signetGoesQuiet()
        val wrap = wrappedVouch("claim-1")
        feed.receiveGiftWrap(wrap)
        val somebodyElse = QuietSigner()
        // The rider switches logins while My Signet is working on the wrap;
        // the answer that comes back is no answer for this wrap.
        val switching = object : Signer by session {
            override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
                signers.useSignet(somebodyElse, bunkerUri = "bunker://${somebodyElse.pubkeyHex}?relay=wss://relay.test")
                throw IOException("the session closed")
            }
        }
        session.quiet = false
        check(signers.attachSession(switching))

        feed.openHeldWraps()

        assertEquals(
            listOf(wrap.id),
            db.heldGiftWrapDao().forRecipient(session.pubkeyHex.lowercase()).map { it.id },
            "held for the rider it was sent to, not dropped as unopenable",
        )
    }
}
