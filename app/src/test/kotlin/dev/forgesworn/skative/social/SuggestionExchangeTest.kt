package dev.forgesworn.skative.social

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.SuggestionLanded
import dev.forgesworn.skative.protocol.TrickSuggestion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A friend suggesting a trick, end to end between two identities over the real
 * gift wrap (§36b): Ada suggests, Bo is told, takes it on, lands it, and Ada
 * hears.
 *
 * The publisher really runs its jobs against a fake relay, so the wraps are
 * the ones it builds; each phone's [FeedSync] really opens what the relay
 * holds for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SuggestionExchangeTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val phones = mutableListOf<Phone>()

    private lateinit var ada: Phone
    private lateinit var bo: Phone

    private class FakeMutes : SuggestionMutes {
        val muted = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
        override fun mutedSuggesters(ownerPubkey: String) = muted.map { it[ownerPubkey].orEmpty() }
        override suspend fun muteSuggester(ownerPubkey: String, suggesterPubkey: String) {
            muted.value = muted.value + (ownerPubkey to muted.value[ownerPubkey].orEmpty() + suggesterPubkey)
        }
        override suspend fun unmuteSuggester(ownerPubkey: String, suggesterPubkey: String) {
            muted.value = muted.value + (ownerPubkey to muted.value[ownerPubkey].orEmpty() - suggesterPubkey)
        }
    }

    private inner class Phone(
        /** Another rider logging in on the same phone shares its database. */
        val db: SkativeDatabase = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java,
        ).allowMainThreadQueries().build(),
        private val nowMs: () -> Long = { NOW_MS },
    ) {
        val signers: SignerProvider = loggedInSigners()
        val pubkey get() = signers.requirePubkey().lowercase()
        val mutes = FakeMutes()
        val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        lateinit var suggestions: SuggestionsRepository
        val scrapbook = ScrapbookRepository(
            db,
            onLanded = { sport, trick, context, mods -> suggestions.onLanded(sport, trick, context, mods) },
        )
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(ApplicationProvider.getApplicationContext<Application>()),
            settings = NetworkSettings(ApplicationProvider.getApplicationContext<Application>()),
            cacheDir = ApplicationProvider.getApplicationContext<Application>().cacheDir.resolve("suggestions-test"),
        )
        var clock = nowMs()
        val feed: FeedSync
        private val seen = mutableSetOf<String>()

        init {
            suggestions = SuggestionsRepository(
                db = db, friends = friends, signers = signers, publisher = publisher,
                scrapbook = scrapbook, mutes = mutes, now = { clock },
            )
            feed = FeedSync(db = db, friends = friends, signers = signers, pool = pool, suggestions = suggestions)
            phones += this
        }

        suspend fun befriend(other: Phone) = befriend(other.pubkey)

        suspend fun befriend(pubkey: String) {
            db.friendDao().upsert(FriendEntity(pubkey = pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        }

        /** Runs every queued job, as the outbox would with signal and My Signet. */
        suspend fun flush() {
            pool.awaitReady()
            OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
                publisher.run(job, progress)
            }.runPending()
        }

        /** Hands this phone every wrap the relay holds for it that it has not been handed yet. */
        suspend fun receive(allowRepeats: Boolean = false) {
            relay.events()
                .filter { it.kind == SkativeKinds.GIFT_WRAP && it.tagValue("p") == pubkey }
                .filter { allowRepeats || seen.add(it.id) }
                .forEach { feed.receiveGiftWrap(it) }
        }

        suspend fun allJobs() = db.outboxDao().observeAll(1_000).first()

        suspend fun jobs(type: OutboxJobType) = allJobs().filter { it.type == type.name }
    }

    @Before
    fun open() = kotlinx.coroutines.runBlocking {
        ada = Phone()
        bo = Phone()
        ada.befriend(bo)
        bo.befriend(ada)
    }

    @After
    fun close() {
        phones.forEach { it.db.close() }
        scope.cancel()
    }

    private val skate = Sport.fromId("skate")

    private suspend fun suggest(
        trick: String = "kickflip",
        context: String = "ledge",
        modifiers: List<String> = emptyList(),
        note: String = "go on",
    ): String {
        val result = ada.suggestions.send(bo.pubkey, skate, trick, context, modifiers, note)
        return (result as SendResult.Sent).id
    }

    private suspend fun incoming() = bo.suggestions.observeIncoming(skate).first()

    private suspend fun saveClip(phone: Phone, trickId: String, outcome: Outcome = Outcome.LANDED, context: String = "ledge"): String {
        val id = "clip-$trickId-${phone.clock++}"
        return phone.scrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(id = "source-$id", sha256 = "a".repeat(64), capturedAt = CAPTURE, durationMs = 4_000, width = 1080, height = 1920),
                clip = Clip(
                    id = id, sourceVideoId = "source-$id", trimStartMs = 0, trimEndMs = 4_000,
                    filePath = "/dev/null/$id.mp4", thumbnailPath = "/dev/null/$id.jpg", stickerFrameMs = 2_000,
                    stickerCropX = 0.2f, stickerCropY = 0.2f, stickerCropSize = 0.6f,
                    sha256 = "b".repeat(64), createdAt = CAPTURE,
                ),
                sport = skate, trickId = trickId, contextId = context, modifierIds = emptyList(),
                label = trickId, outcome = outcome, performedAt = CAPTURE,
            ),
            now = CAPTURE,
        )
    }

    // ---- the wire -------------------------------------------------------------

    @Test
    fun `a suggestion crosses the wrap and shows up for the rider`() = runTest {
        val id = suggest(modifiers = listOf("switch", "fakie"), note = "you can do this")
        ada.flush()
        bo.receive()

        val card = incoming().single()
        assertEquals(id, card.id)
        assertEquals(ada.pubkey, card.fromPubkey)
        assertEquals("kickflip", card.trickId)
        assertEquals("ledge", card.contextId)
        assertEquals(listOf("fakie", "switch"), card.modifierIds)
        assertEquals("you can do this", card.note)
        assertEquals(SuggestionState.NEW, card.state)

        val sent = ada.suggestions.observeSentTo(bo.pubkey).first().single()
        assertEquals(SuggestionState.SENT, sent.state)
    }

    @Test
    fun `a duplicate delivery is ignored, and a dismissed suggestion stays dismissed`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()
        bo.receive(allowRepeats = true)
        assertEquals(1, incoming().size)

        assertTrue(bo.suggestions.dismiss(id))
        bo.receive(allowRepeats = true)
        assertTrue(incoming().isEmpty(), "dismissing is for good")
        assertEquals(SuggestionState.DISMISSED.name, bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
    }

    @Test
    fun `a stranger is dropped`() = runTest {
        // Bo does not know Ada: anyone can address a wrap to anyone.
        val stranger = Phone()
        stranger.befriend(bo)
        stranger.suggestions.send(bo.pubkey, skate, "kickflip", "ledge", emptyList())
        stranger.flush()
        bo.receive()

        assertTrue(incoming().isEmpty())
        assertNull(bo.db.trickSuggestionDao().observeOpenIncoming(bo.pubkey, "skate").first().firstOrNull())
    }

    @Test
    fun `a muted friend is dropped on arrival and hidden once muted`() = runTest {
        suggest(trick = "heelflip")
        ada.flush()
        bo.receive()
        assertEquals(1, incoming().size)

        bo.suggestions.mute(ada.pubkey)
        assertTrue(incoming().isEmpty(), "their open suggestions are hidden")

        suggest(trick = "tre")
        ada.flush()
        bo.receive()
        assertEquals(1, bo.db.trickSuggestionDao().observeOpenIncoming(bo.pubkey, "skate").first().size, "the next one is not stored")

        bo.suggestions.unmute(ada.pubkey)
        assertEquals(1, incoming().size, "unmuting brings the stored one back")
    }

    @Test
    fun `a variant the rider has already landed is ignored`() = runTest {
        saveClip(bo, "kickflip", context = "ledge")
        suggest()
        ada.flush()
        bo.receive()

        assertTrue(incoming().isEmpty())
    }

    @Test
    fun `a suggestion for somebody else, or in a sport nobody knows, is dropped`() = runTest {
        val elsewhere = KeyGen.randomSigner().pubkeyHex
        val notMine = TrickSuggestion("s1", elsewhere, "skate", "kickflip").toUnsigned()
        val wrongSport = TrickSuggestion("s2", bo.pubkey, "quidditch", "snitch").toUnsigned()

        assertEquals(false, bo.suggestions.ingestSuggestion(notMine, ada.pubkey, bo.pubkey))
        assertEquals(false, bo.suggestions.ingestSuggestion(wrongSport, ada.pubkey, bo.pubkey))
        assertEquals(false, bo.suggestions.ingestSuggestion(notMine, bo.pubkey, bo.pubkey), "never from oneself")
        assertTrue(incoming().isEmpty())
    }

    // ---- landing --------------------------------------------------------------

    @Test
    fun `take it on, then land it, and the suggester hears`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()

        assertTrue(bo.suggestions.takeOn(id))
        assertEquals(SuggestionState.TAKEN, incoming().single().state)
        assertEquals(1, bo.db.trickGoalDao().find("skate", "kickflip", "ledge")?.let { 1 })

        saveClip(bo, "kickflip", context = "ledge")
        assertEquals(SuggestionState.LANDED.name, bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
        assertTrue(incoming().isEmpty())
        assertEquals(1, bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).size)

        bo.flush()
        ada.receive()

        val sent = ada.suggestions.observeSentTo(bo.pubkey).first().single()
        assertEquals(SuggestionState.LANDED, sent.state)
        assertNotNull(sent.landedAt)
        assertEquals(0, ada.suggestions.observeWaitingCount(bo.pubkey).first())
    }

    @Test
    fun `a suggestion not yet taken on still counts when the rider lands it anyway`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()

        saveClip(bo, "kickflip", context = "ledge")
        bo.flush()
        ada.receive()

        assertEquals(SuggestionState.LANDED.name, bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
        assertEquals(SuggestionState.LANDED, ada.suggestions.observeSentTo(bo.pubkey).first().single().state)
    }

    @Test
    fun `landing a different variant or failing to land it tells nobody`() = runTest {
        suggest(trick = "kickflip", context = "ledge")
        ada.flush()
        bo.receive()

        saveClip(bo, "kickflip", context = "flat")
        saveClip(bo, "kickflip", outcome = Outcome.BAIL, context = "ledge")
        saveClip(bo, "heelflip", context = "ledge")

        assertTrue(bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).isEmpty())
        assertEquals(1, incoming().size)
    }

    @Test
    fun `stop working on this sends nothing`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()
        bo.suggestions.takeOn(id)

        bo.scrapbook.clearGoal(skate, "kickflip", "ledge")

        assertTrue(bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).isEmpty())
        assertEquals(SuggestionState.TAKEN, incoming().single().state)
    }

    @Test
    fun `marking a bail as landed lets the suggester know, a caption edit afterwards does not`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()
        val claimId = saveClip(bo, "kickflip", outcome = Outcome.BAIL, context = "ledge")
        assertTrue(bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).isEmpty())

        val bail = requireNotNull(bo.scrapbook.claim(claimId)).claim
        bo.scrapbook.updateClaim(bail.copy(outcome = Outcome.LANDED))
        assertEquals(SuggestionState.LANDED.name, bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
        assertEquals(1, bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).size)

        val landed: Claim = requireNotNull(bo.scrapbook.claim(claimId)).claim
        bo.scrapbook.updateClaim(landed.copy(caption = "again"))
        assertEquals(1, bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).size)
    }

    @Test
    fun `a landed notice from the wrong friend is ignored`() = runTest {
        val id = suggest()
        ada.flush()
        val cy = KeyGen.randomSigner()
        ada.befriend(cy.pubkeyHex)

        val forged = SuggestionLanded("l1", id, ada.pubkey, "skate").toUnsigned()
        assertEquals(false, ada.suggestions.ingestLanded(forged, cy.pubkeyHex, ada.pubkey))
        // ...and through the door a relay would use.
        ada.feed.receiveGiftWrap(Nip59.wrap(forged, cy, ada.pubkey))

        assertEquals(SuggestionState.SENT, ada.suggestions.observeSentTo(bo.pubkey).first().single().state)
        // The right friend, but a suggestion that is not an OUT row of Ada's.
        val inbound = SuggestionLanded("l2", "no-such-suggestion", ada.pubkey, "skate").toUnsigned()
        assertEquals(false, ada.suggestions.ingestLanded(inbound, bo.pubkey, ada.pubkey))
    }

    // ---- sending --------------------------------------------------------------

    @Test
    fun `only three suggestions can wait with one friend`() = runTest {
        suggest(trick = "a")
        suggest(trick = "b")
        suggest(trick = "c")

        val fourth = ada.suggestions.send(bo.pubkey, skate, "d", "ledge", emptyList())
        assertEquals(SendResult.LimitReached(3), fourth)
        assertEquals(3, ada.suggestions.observeWaitingCount(bo.pubkey).first())
        assertEquals(3, ada.jobs(OutboxJobType.PUBLISH_TRICK_SUGGESTION).size, "a refused send queues nothing")

        // Another friend has a limit of their own.
        val cy = Phone()
        ada.befriend(cy)
        assertTrue(ada.suggestions.send(cy.pubkey, skate, "d", "ledge", emptyList()) is SendResult.Sent)

        // A landed one stops waiting.
        ada.flush()
        bo.receive()
        val first = incoming().last()
        bo.suggestions.takeOn(first.id)
        saveClip(bo, first.trickId, context = "ledge")
        bo.flush()
        ada.receive()
        assertTrue(ada.suggestions.send(bo.pubkey, skate, "d", "ledge", emptyList()) is SendResult.Sent)
    }

    @Test
    fun `only a friend can be suggested to`() = runTest {
        val stranger = KeyGen.randomSigner().pubkeyHex

        assertEquals(SendResult.NotAFriend, ada.suggestions.send(stranger, skate, "kickflip", "ledge", emptyList()))
        assertEquals(SendResult.NotAFriend, ada.suggestions.send(ada.pubkey, skate, "kickflip", "ledge", emptyList()))
        assertTrue(ada.allJobs().isEmpty())
        assertTrue(ada.suggestions.observeSentTo(stranger).first().isEmpty())
    }

    @Test
    fun `a note is cut to 140 characters and a suggestion taken back is not sent`() = runTest {
        val long = "x".repeat(200)
        val kept = (ada.suggestions.send(bo.pubkey, skate, "kickflip", "ledge", emptyList(), long) as SendResult.Sent).id
        val taken = (ada.suggestions.send(bo.pubkey, skate, "heelflip", "ledge", emptyList(), "") as SendResult.Sent).id
        ada.suggestions.removeSent(taken)
        ada.flush()
        bo.receive()

        val card = incoming().single()
        assertEquals(kept, card.id)
        assertEquals(140, card.note.length)
    }

    @Test
    fun `up next shows two per sport, newest first`() = runTest {
        for (trick in listOf("a", "b", "c")) {
            suggest(trick = trick)
            ada.clock += 1_000
        }
        ada.flush()
        bo.receive()

        assertEquals(2, incoming().size)
        assertEquals(3, bo.suggestions.observeIncoming(skate, limit = 10).first().size)
    }

    @Test
    fun `the kinds on the relay are the two new ones`() = runTest {
        suggest()
        ada.flush()
        assertTrue(relay.events().all { it.kind == SkativeKinds.GIFT_WRAP })
        assertEquals(1, relay.events().size)
    }

    // ---- review fixes -----------------------------------------------------------

    @Test
    fun `two riders on one phone each keep their own copy of the same id`() = runTest {
        val sister = Phone(db = ada.db)
        ada.befriend(sister)
        sister.befriend(ada)

        val id = (ada.suggestions.send(sister.pubkey, skate, "kickflip", "ledge", emptyList()) as SendResult.Sent).id
        ada.flush()
        sister.receive()

        assertEquals(id, sister.suggestions.observeIncoming(skate).first().single().id, "the sister is told")
        assertEquals(1, ada.suggestions.observeSentTo(sister.pubkey).first().size, "Ada's own row is still there")
        assertTrue(ada.suggestions.observeIncoming(skate).first().isEmpty(), "and Ada is not shown her own")

        assertTrue(sister.suggestions.dismiss(id))
        assertEquals(SuggestionState.SENT, ada.suggestions.observeSentTo(sister.pubkey).first().single().state)
    }

    @Test
    fun `suggestions nobody has answered for 30 days stop counting against the limit`() = runTest {
        val first = suggest(trick = "t0")
        val row = ada.db.trickSuggestionDao().byKey(ada.pubkey, "OUT", first)!!
        ada.db.trickSuggestionDao().delete(ada.pubkey, "OUT", first)
        repeat(3) {
            ada.db.trickSuggestionDao().insert(row.copy(id = "old-$it", trickId = "t$it", createdAt = row.createdAt - 31 * 86_400L))
        }

        assertEquals(0, ada.suggestions.observeWaitingCount(bo.pubkey).first())
        assertTrue(ada.suggestions.send(bo.pubkey, skate, "new", "ledge", emptyList()) is SendResult.Sent)
        assertEquals(4, ada.suggestions.observeSentTo(bo.pubkey).first().size, "the old ones stay listed")
    }

    @Test
    fun `stale is set on a waiting row older than 30 days and on no other`() = runTest {
        suggest(trick = "fresh")
        val stale = (ada.suggestions.send(bo.pubkey, skate, "stale", "ledge", emptyList()) as SendResult.Sent).id
        ada.db.trickSuggestionDao().byKey(ada.pubkey, "OUT", stale)!!.let {
            ada.db.trickSuggestionDao().insert(it.copy(id = "old", createdAt = it.createdAt - 31 * 86_400L, trickId = "old"))
            ada.db.trickSuggestionDao().delete(ada.pubkey, "OUT", stale)
        }

        val rows = ada.suggestions.observeSentTo(bo.pubkey).first().associateBy { it.trickId }
        assertEquals(false, rows.getValue("fresh").stale)
        assertEquals(true, rows.getValue("old").stale)
        assertEquals(1, ada.suggestions.observeWaitingCount(bo.pubkey).first(), "the stale one does not count")
    }

    @Test
    fun `an incoming suggestion older than 60 days drops out of up next`() = runTest {
        val id = suggest(trick = "ancient")
        ada.flush()
        bo.receive()
        val row = bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)!!
        bo.db.trickSuggestionDao().insert(row.copy(id = "older", trickId = "older", createdAt = row.createdAt - 61 * 86_400L))
        bo.db.trickSuggestionDao().insert(row.copy(id = "recent", trickId = "recent", createdAt = row.createdAt - 59 * 86_400L))

        assertEquals(setOf("ancient", "recent"), incoming().map { it.trickId }.toSet())
    }

    @Test
    fun `a future timestamp does not pin a suggestion to the top`() = runTest {
        val future = TrickSuggestion("s-future", bo.pubkey, "skate", "kickflip", "ledge").toUnsigned(createdAt = NOW_MS / 1000 + 10 * 86_400L)
        assertTrue(bo.suggestions.ingestSuggestion(future, ada.pubkey, bo.pubkey))

        assertEquals(NOW_MS / 1000, bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", "s-future")!!.createdAt)
    }

    @Test
    fun `a muted friend's suggestion is closed quietly when the rider lands it`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()
        bo.suggestions.mute(ada.pubkey)

        saveClip(bo, "kickflip", context = "ledge")
        bo.suggestions.unmute(ada.pubkey)

        assertTrue(incoming().isEmpty(), "unmuting does not bring back a landed trick")
        assertEquals("LANDED", bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
        assertTrue(bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).isEmpty(), "the muted friend is not told")
    }

    @Test
    fun `an edit to a claim that is gone tells nobody`() = runTest {
        val id = suggest()
        ada.flush()
        bo.receive()
        val claimId = saveClip(bo, "heelflip", outcome = Outcome.BAIL, context = "ledge")
        val claim = requireNotNull(bo.scrapbook.claim(claimId)).claim
        bo.scrapbook.deleteClaim(claimId)

        bo.scrapbook.updateClaim(claim.copy(outcome = Outcome.LANDED, trickId = "kickflip"))

        assertEquals("NEW", bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)
        assertTrue(bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).isEmpty())
    }

    @Test
    fun `sending the same trick to the same friend twice is one suggestion`() = runTest {
        val first = suggest()
        val second = suggest()

        assertEquals(first, second)
        assertEquals(1, ada.jobs(OutboxJobType.PUBLISH_TRICK_SUGGESTION).size)
        assertEquals(1, ada.suggestions.observeWaitingCount(bo.pubkey).first())
    }

    @Test
    fun `modifiers match in any order, and a replayed landed notice changes nothing`() = runTest {
        val id = suggest(modifiers = listOf("switch", "fakie"))
        ada.flush()
        bo.receive()

        assertTrue(bo.suggestions.takeOn(id))
        bo.scrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(id = "s", sha256 = "a".repeat(64), capturedAt = CAPTURE, durationMs = 4_000, width = 1080, height = 1920),
                clip = Clip(
                    id = "c", sourceVideoId = "s", trimStartMs = 0, trimEndMs = 4_000, filePath = "/dev/null/c.mp4",
                    thumbnailPath = "/dev/null/c.jpg", stickerFrameMs = 2_000, stickerCropX = 0.2f, stickerCropY = 0.2f,
                    stickerCropSize = 0.6f, sha256 = "b".repeat(64), createdAt = CAPTURE,
                ),
                sport = skate, trickId = "kickflip", contextId = "ledge", modifierIds = listOf("fakie", "switch"),
                label = "kickflip", outcome = Outcome.LANDED, performedAt = CAPTURE,
            ),
            now = CAPTURE,
        )
        assertEquals("LANDED", bo.db.trickSuggestionDao().byKey(bo.pubkey, "IN", id)?.state)

        bo.flush()
        ada.receive()
        val landedAt = ada.suggestions.observeSentTo(bo.pubkey).first().single().landedAt
        ada.receive(allowRepeats = true)
        assertEquals(landedAt, ada.suggestions.observeSentTo(bo.pubkey).first().single().landedAt)
        assertEquals(1, bo.jobs(OutboxJobType.PUBLISH_SUGGESTION_LANDED).size)
    }

    @Test
    fun `a retried job sends the same rumor`() = kotlinx.coroutines.runBlocking {
        suggest()
        val job = ada.jobs(OutboxJobType.PUBLISH_TRICK_SUGGESTION).single().toJob()
        ada.pool.awaitReady()
        ada.publisher.run(job) {}
        ada.publisher.run(job) {}
        assertEquals(2, relay.events().size)

        val opened = relay.events().map { requireNotNull(Nip59.unwrapOrNull(it, bo.signers.requireSigner())) }
        assertEquals(1, opened.map { it.first.id(it.second) }.toSet().size, "one rumor however often it is sent")
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val NOW_MS = 1_760_000_000_000L
        const val CAPTURE = 1_759_000_000_000L
    }
}
