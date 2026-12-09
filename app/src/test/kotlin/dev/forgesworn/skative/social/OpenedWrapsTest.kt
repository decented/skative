package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.QuietSigner
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.notify.InboxLedger
import dev.forgesworn.skative.notify.InboxNote
import dev.forgesworn.skative.notify.InboxNotifier
import dev.forgesworn.skative.notify.LedgerState
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Vouch
import dev.forgesworn.skative.protocol.VouchMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A wrap that has been opened is remembered (by id, per rider), so the 200 the
 * relays hand back on every start and refresh are neither held again nor
 * decrypted again -- which is what made "something is waiting" fire for
 * wraps the rider had long since seen (§25d review, P1).
 */
class OpenedWrapsTest : RoomTest() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val session = QuietSigner()
    private val decrypts = AtomicInteger()

    /** Counts what Signet is asked to open. */
    private val counting = object : Signer by session {
        override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
            decrypts.incrementAndGet()
            return session.nip44Decrypt(peerPubkey, ciphertext)
        }
    }

    private val signers = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault())).also {
        it.useSignet(counting, bunkerUri = "bunker://${session.pubkeyHex}?relay=wss://relay.test")
    }

    private class MemoryOpened : OpenedWraps {
        val ids = mutableSetOf<String>()
        override suspend fun has(owner: String, wrapId: String) = wrapId in ids
        override suspend fun add(owner: String, wrapId: String) { ids += wrapId }
    }

    private val opened = MemoryOpened()
    private val me get() = session.pubkeyHex.lowercase()

    private val feed by lazy {
        FeedSync(
            db = db,
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = RelayPool(scope = scope, initialRelays = listOf("wss://nowhere.example"), transportFactory = { DeadTransport() }),
            openedWraps = opened,
            suggestions = suggestions,
        )
    }

    private val filmer = KeyGen.randomSigner()

    /** What the suggestion handler was handed; throws while [failing]. */
    private class RecordingSuggestions : SuggestionInbox {
        val seen = mutableListOf<String>()
        @Volatile var failing = false
        override suspend fun onSuggestion(rumor: UnsignedEvent, sender: String, me: String) {
            if (failing) throw IllegalStateException("database is locked")
            seen += sender
        }
        override suspend fun onSuggestionLanded(rumor: UnsignedEvent, sender: String, me: String) {
            seen += sender
        }
    }

    private val suggestions = RecordingSuggestions()

    private suspend fun wrappedSuggestion(): NostrEvent = Nip59.wrap(
        UnsignedEvent(kind = SkativeKinds.TRICK_SUGGESTION, tags = listOf(listOf("p", session.pubkeyHex))),
        filmer,
        session.pubkeyHex,
    )

    private suspend fun befriendFilmer() {
        db.friendDao().upsert(
            FriendEntity(pubkey = filmer.pubkeyHex, name = "Ada", nip05 = null, addedAt = 1, source = "QR", sharedSecret = null),
        )
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
    }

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

    private fun signetGoesQuiet() {
        session.quiet = true
        signers.attachSession(counting)
    }

    @Test
    fun `an opened wrap that comes back is neither held nor decrypted again`() = runBlocking {
        val wrap = wrappedVouch("claim-1")
        feed.receiveGiftWrap(wrap)
        assertEquals(1, decrypts.get() / 2, "opened once: two round trips")
        assertEquals(1, db.vouchDao().all().size)

        val before = decrypts.get()
        feed.receiveGiftWrap(wrap)
        assertEquals(before, decrypts.get(), "not asked of My Signet again")

        // And with Signet quiet, the old wrap is not parked as if it were news.
        session.quiet = true
        feed.receiveGiftWrap(wrap)
        assertEquals(0, db.heldGiftWrapDao().countFor(me))
    }

    @Test
    fun `a wrap that was held is let go once it opens, and not held again`() = runBlocking {
        session.quiet = true
        val wrap = wrappedVouch("claim-2")
        feed.receiveGiftWrap(wrap)
        assertEquals(1, db.heldGiftWrapDao().countFor(me))

        session.quiet = false
        signers.attachSession(counting)
        feed.openHeldWraps()
        assertEquals(0, db.heldGiftWrapDao().countFor(me))

        signetGoesQuiet()
        feed.receiveGiftWrap(wrap)
        assertEquals(0, db.heldGiftWrapDao().countFor(me))
    }

    @Test
    fun `the held-wrap line does not fire for wraps a foreground session already opened`() = runBlocking {
        val ledger = object : InboxLedger {
            var state: LedgerState? = null
            override suspend fun load(owner: String) = state
            override suspend fun save(owner: String, state: LedgerState) { this.state = state }
            override suspend fun clearAll() { state = null }
        }
        val posted = mutableListOf<List<InboxNote>>()
        val notifier = InboxNotifier(
            sources = emptyList(),
            heldWraps = { owner -> db.heldGiftWrapDao().countFor(owner) },
            ledger = ledger,
            poster = { posted.add(it) },
            activePubkey = { me },
            isForeground = { false },
        )
        assertEquals(InboxNotifier.Outcome.SEEDED, notifier.check(1))

        // The rider uses the app with Signet on: everything is opened.
        val wraps = (1..5).map { wrappedVouch("claim-$it") }
        wraps.forEach { feed.receiveGiftWrap(it) }

        // Later, a background run: Signet is quiet and the relays hand the same wraps back.
        signetGoesQuiet()
        wraps.forEach { feed.receiveGiftWrap(it) }

        assertEquals(InboxNotifier.Outcome.QUIET, notifier.check(2))
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `a wrap from someone who is not yet a friend is opened again once they are`() = runBlocking {
        val wrap = wrappedSuggestion()
        feed.receiveGiftWrap(wrap)
        assertEquals(emptyList(), suggestions.seen, "a stranger's wrap is not acted on")
        assertTrue(wrap.id !in opened.ids, "and not remembered as dealt with")

        befriendFilmer()
        feed.receiveGiftWrap(wrap)
        assertEquals(listOf(filmer.pubkeyHex), suggestions.seen, "processed once they are a friend")
        assertTrue(wrap.id in opened.ids)
    }

    @Test
    fun `a wrap of a kind this version does not know is not remembered`() = runBlocking {
        val wrap = Nip59.wrap(UnsignedEvent(kind = 30999), filmer, session.pubkeyHex)
        feed.receiveGiftWrap(wrap)
        assertTrue(wrap.id !in opened.ids, "a later release may learn the kind")
    }

    @Test
    fun `a handler that fails does not get its wrap remembered, and the retry lands`() = runBlocking {
        befriendFilmer()
        val wrap = wrappedSuggestion()
        suggestions.failing = true
        feed.receiveGiftWrap(wrap)
        assertTrue(wrap.id !in opened.ids, "a swallowed failure is not an outcome")

        suggestions.failing = false
        feed.receiveGiftWrap(wrap)
        assertEquals(listOf(filmer.pubkeyHex), suggestions.seen)
        assertTrue(wrap.id in opened.ids)
    }

    @Test
    fun `a wrap that was stored is remembered, and so is one that was already stored`() = runBlocking {
        val wrap = wrappedVouch("claim-9")
        feed.receiveGiftWrap(wrap)
        assertTrue(wrap.id in opened.ids)

        // A phone that has forgotten (a restore) meets the same wrap again: a true duplicate.
        opened.ids.clear()
        feed.receiveGiftWrap(wrap)
        assertTrue(wrap.id in opened.ids)
        assertEquals(1, db.vouchDao().all().size)
    }
}
