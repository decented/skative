package dev.forgesworn.skative.social

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.FirstTutorial
import dev.forgesworn.skative.core.LinkKind
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.YouTubeLinks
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
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.TutorialLink
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.ui.trick.TutorialUploads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A shared YouTube tutorial link, end to end between identities over the real
 * gift wrap (§32, §35 session 11): Ada saves one and shares it, Bo (a friend)
 * sees it, a stranger does not, and a withdrawal or a re-share is followed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TutorialExchangeTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val phones = mutableListOf<Phone>()

    private lateinit var ada: Phone
    private lateinit var bo: Phone

    private inner class Phone {
        val db: SkativeDatabase = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java,
        ).allowMainThreadQueries().build()
        val signers: SignerProvider = loggedInSigners()
        val pubkey get() = signers.requirePubkey().lowercase()
        val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })
        val friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        var clock = NOW_MS
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(ApplicationProvider.getApplicationContext<Application>()),
            settings = NetworkSettings(ApplicationProvider.getApplicationContext<Application>()),
            cacheDir = ApplicationProvider.getApplicationContext<Application>().cacheDir.resolve("tutorials-test"),
            now = { clock },
        )
        val tutorials = TutorialsRepository(db = db, friends = friends, signers = signers, publisher = publisher, now = { clock })
        val feed = FeedSync(db = db, friends = friends, signers = signers, pool = pool, tutorials = tutorials)
        private val seen = mutableSetOf<String>()

        init {
            phones += this
        }

        suspend fun befriend(other: Phone) = befriend(other.pubkey)

        suspend fun befriend(pubkey: String) {
            db.friendDao().upsert(FriendEntity(pubkey = pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        }

        suspend fun flush() {
            pool.awaitReady()
            OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
                publisher.run(job, progress)
            }.runPending()
        }

        /** [newestWrapFirst]: the order a sync after a long absence may well give them in. */
        suspend fun receive(allowRepeats: Boolean = false, newestWrapFirst: Boolean = false) {
            relay.events()
                .filter { it.kind == SkativeKinds.GIFT_WRAP && it.tagValue("p") == pubkey }
                .filter { allowRepeats || seen.add(it.id) }
                .let { if (newestWrapFirst) it.reversed() else it }
                .forEach { feed.receiveGiftWrap(it) }
        }

        suspend fun jobs() = db.outboxDao().observeAll(1_000).first().filter { it.type == OutboxJobType.PUBLISH_TUTORIAL_LINK.name }

        suspend fun tutorialsFor(trick: String = "ollie") = tutorials.observeForTrick(skate, trick).first()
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

    private fun link(url: String = "https://youtu.be/dQw4w9WgXcQ?si=tracker&t=1m30s") =
        assertIs<CleanResult.Ok>(YouTubeLinks.clean(url))

    private suspend fun Phone.save(
        url: String = "https://youtu.be/dQw4w9WgXcQ?si=tracker&t=1m30s",
        title: String = "How to ollie",
        trick: String = "ollie",
        context: String = "flat",
        modifiers: List<String> = emptyList(),
        share: Boolean = true,
    ): String = (tutorials.save(link(url), title, skate, trick, context, modifiers, share) as SaveTutorialResult.Saved).id

    // ---- sharing ----------------------------------------------------------------------

    @Test
    fun `a shared save reaches a friend, cleaned, with the variant`() = runTest {
        val id = ada.save(modifiers = listOf("switch", "fakie"))
        ada.flush()
        bo.receive()

        val got = bo.tutorialsFor().single()
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90", got.url)
        assertEquals("How to ollie", got.title)
        assertEquals(LinkKind.VIDEO, got.kind)
        assertEquals(ada.pubkey, got.fromPubkey)
        assertEquals("flat", got.contextId)
        assertEquals(listOf("fakie", "switch"), got.modifierIds)
        assertFalse(got.shared)

        // The sender's own copy is hers alone, and the id is the wire `d`.
        val own = ada.tutorialsFor().single()
        assertEquals(id, own.id)
        assertNull(own.fromPubkey)
        assertTrue(own.shared)
        assertEquals("tracker" in own.url, false)
    }

    @Test
    fun `a private save sends nothing`() = runTest {
        ada.save(share = false)
        ada.flush()
        bo.receive()

        assertTrue(ada.jobs().isEmpty())
        assertTrue(bo.tutorialsFor().isEmpty())
        assertEquals(0, relay.events().size)
    }

    @Test
    fun `a playlist arrives as a playlist`() = runTest {
        ada.save(url = "https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf", title = "Flatground basics")
        ada.flush()
        bo.receive()

        val got = bo.tutorialsFor().single()
        assertEquals(LinkKind.PLAYLIST, got.kind)
        assertEquals("https://www.youtube.com/playlist?list=PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf", got.url)
    }

    @Test
    fun `it goes to every Kin and Kith friend, and to nobody else`() = runTest {
        val cy = Phone()
        val dee = Phone()
        ada.befriend(cy)
        cy.befriend(ada)
        bo.befriend(cy)
        ada.save()
        ada.flush()
        bo.receive()
        cy.receive()
        dee.receive()

        assertEquals(1, bo.tutorialsFor().size)
        assertEquals(1, cy.tutorialsFor().size)
        assertTrue(dee.tutorialsFor().isEmpty())
        assertEquals(2, relay.events().size, "one wrap per friend")
    }

    @Test
    fun `a stranger is dropped`() = runTest {
        val stranger = Phone()
        stranger.befriend(bo)
        stranger.save()
        stranger.flush()
        bo.receive()

        assertTrue(bo.tutorialsFor().isEmpty())
    }

    @Test
    fun `a friend removed since is not shown`() = runTest {
        ada.save()
        ada.flush()
        bo.receive()
        assertEquals(1, bo.tutorialsFor().size)

        bo.db.friendDao().markRemoved(ada.pubkey, 1)

        assertTrue(bo.tutorialsFor().isEmpty(), "what a former friend shared is not shown")
    }

    @Test
    fun `a duplicate delivery changes nothing`() = runTest {
        ada.save()
        ada.flush()
        bo.receive()
        bo.receive(allowRepeats = true)

        assertEquals(1, bo.tutorialsFor().size)
    }

    // ---- what a receiver will not take ------------------------------------------------

    private fun rumor(
        id: String = "d-1",
        url: String,
        title: String = "t",
        trick: String = "ollie",
        sport: String = "skate",
        at: Long = NOW_MS / 1000,
    ) = TutorialLink(id = id, url = url, title = title, sport = sport, trick = trick, context = "flat").toUnsigned(at)

    @Test
    fun `a receiver cleans the url again and drops one that is refused`() = runTest {
        for (bad in listOf(
            "https://evil.example/watch?v=dQw4w9WgXcQ",
            "https://youtube.com.evil.example/watch?v=dQw4w9WgXcQ",
            "https://www.instagram.com/reel/abc/",
            "javascript:alert(1)",
            "https://www.youtube.com/watch?v=short",
        )) {
            assertFalse(bo.tutorials.ingest(rumor(url = bad), ada.pubkey, bo.pubkey), bad)
        }
        assertTrue(bo.tutorialsFor().isEmpty())

        // The same through the door the relay uses.
        bo.feed.receiveGiftWrap(Nip59.wrap(rumor(url = "https://evil.example/"), ada.signers.requireSigner(), bo.pubkey))
        assertTrue(bo.tutorialsFor().isEmpty())
    }

    @Test
    fun `a receiver stores the cleaned url, not the sender's`() = runTest {
        assertTrue(
            bo.tutorials.ingest(
                rumor(url = "http://m.youtube.com/watch?v=dQw4w9WgXcQ&si=x&feature=share&t=2m"),
                ada.pubkey, bo.pubkey,
            ),
        )

        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=120", bo.tutorialsFor().single().url)
    }

    @Test
    fun `an unknown sport, a bad rumor, oneself and a non-friend are dropped`() = runTest {
        val good = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        assertFalse(bo.tutorials.ingest(rumor(url = good, sport = "quidditch"), ada.pubkey, bo.pubkey))
        assertFalse(bo.tutorials.ingest(rumor(url = good), bo.pubkey, bo.pubkey), "never from oneself")
        assertFalse(bo.tutorials.ingest(rumor(url = good), KeyGen.randomSigner().pubkeyHex, bo.pubkey), "never from a stranger")
        val noUrl = UnsignedEvent(kind = TutorialLink.KIND, tags = listOf(listOf("d", "x"), listOf("sport", "skate"), listOf("trick", "ollie")))
        assertFalse(bo.tutorials.ingest(noUrl, ada.pubkey, bo.pubkey))
        assertTrue(bo.tutorialsFor().isEmpty())
    }

    @Test
    fun `a friend cannot overwrite a row of the rider's own`() = runTest {
        val mine = bo.save(share = false, title = "mine")
        val forged = rumor(id = mine, url = "https://www.youtube.com/watch?v=AAAAAAAAAAA", title = "theirs")

        assertTrue(bo.tutorials.ingest(forged, ada.pubkey, bo.pubkey))

        val rows = bo.tutorialsFor()
        assertEquals(2, rows.size)
        assertEquals("mine", rows.single { it.fromPubkey == null }.title)
        assertEquals("theirs", rows.single { it.fromPubkey == ada.pubkey }.title)
        // And a withdrawal by that friend takes theirs and only theirs.
        bo.tutorials.ingest(TutorialLink.withdrawal(mine).toUnsigned(NOW_MS / 1000 + 1), ada.pubkey, bo.pubkey)
        assertEquals("mine", bo.tutorialsFor().single().title)
    }

    @Test
    fun `one friend cannot flood the table`() = runTest {
        repeat(TutorialsRepository.MAX_RECEIVED_PER_FRIEND) { i ->
            assertTrue(bo.tutorials.ingest(rumor(id = "d-$i", url = "https://www.youtube.com/watch?v=dQw4w9WgXc${'a' + i % 20}"), ada.pubkey, bo.pubkey), "$i")
        }
        assertFalse(bo.tutorials.ingest(rumor(id = "one-too-many", url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"), ada.pubkey, bo.pubkey))
        // An update to one already held still goes through.
        bo.clock += 10_000
        assertTrue(bo.tutorials.ingest(rumor(id = "d-0", url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "new", at = NOW_MS / 1000 + 5), ada.pubkey, bo.pubkey))
    }

    @Test
    fun `a far-future rumor is held to the clock, with a day's allowance for a fast one`() = runTest {
        bo.tutorials.ingest(rumor(url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", at = NOW_MS / 1000 + 90 * 86_400L), ada.pubkey, bo.pubkey)

        assertEquals(NOW_MS / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS, bo.tutorialsFor().single().savedAt)
    }

    @Test
    fun `two edits a second apart, the sender's clock a little ahead, are both news`() = runTest {
        val ahead = NOW_MS / 1000 + 30
        assertTrue(bo.tutorials.ingest(rumor(url = ollie, title = "first", at = ahead), ada.pubkey, bo.pubkey))
        assertTrue(bo.tutorials.ingest(rumor(url = ollie, title = "second", at = ahead + 1), ada.pubkey, bo.pubkey))

        assertEquals("second", bo.tutorialsFor().single().title)
    }

    // ---- tombstones stay bounded ------------------------------------------------------

    @Test
    fun `one friend cannot fill the table with withdrawals`() = runTest {
        val cap = TutorialsRepository.MAX_TOMBSTONES_PER_FRIEND
        repeat(cap + 20) { i ->
            bo.tutorials.ingest(TutorialLink.withdrawal("w-$i").toUnsigned(t0), ada.pubkey, bo.pubkey)
            bo.clock += 1_000
        }

        assertEquals(cap, bo.db.tutorialLinkDao().tombstonesFrom(bo.pubkey, ada.pubkey))
        // The newest are the ones kept: the oldest has let go, the latest has not.
        assertNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "w-0"))
        assertNotNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "w-${cap + 19}"))
    }

    @Test
    fun `a withdrawal is forgotten after thirty days`() = runTest {
        bo.tutorials.ingest(TutorialLink.withdrawal("old").toUnsigned(t0), ada.pubkey, bo.pubkey)
        assertNotNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "old"))

        bo.clock += (TutorialsRepository.TOMBSTONE_KEEP_SECONDS + 1) * 1_000
        // The next withdrawal, of anything, tidies up.
        bo.tutorials.ingest(TutorialLink.withdrawal("new").toUnsigned(bo.clock / 1000), ada.pubkey, bo.pubkey)

        assertNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "old"))
        assertNotNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "new"))
    }

    @Test
    fun `tombstones are never listed and a restored link clears its own`() = runTest {
        bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey)
        assertTrue(bo.tutorialsFor().isEmpty())
        assertTrue(TutorialUploads.chips(bo.tutorials.observeSavedBySport(skate).first(), emptyList()).isEmpty())

        bo.tutorials.ingest(rumor(url = ollie, at = t0 + 20), ada.pubkey, bo.pubkey)
        assertNull(bo.db.tutorialLinkDao().tombstone(bo.pubkey, ada.pubkey, "d-1"))
    }

    // ---- withdrawal -------------------------------------------------------------------

    @Test
    fun `deleting a shared save withdraws it from the friend`() = runTest {
        val id = ada.save()
        ada.flush()
        bo.receive()
        assertEquals(1, bo.tutorialsFor().size)

        ada.clock += 5_000
        assertTrue(ada.tutorials.delete(id))
        assertTrue(ada.tutorialsFor().isEmpty())
        ada.flush()
        bo.receive()

        assertTrue(bo.tutorialsFor().isEmpty(), "the friend's copy is gone")
    }

    @Test
    fun `unsharing withdraws it and keeps the rider's own`() = runTest {
        val id = ada.save()
        ada.flush()
        bo.receive()

        ada.clock += 5_000
        assertTrue(ada.tutorials.edit(id, title = "How to ollie", shared = false))
        ada.flush()
        bo.receive()

        assertTrue(bo.tutorialsFor().isEmpty())
        val own = ada.tutorialsFor().single()
        assertFalse(own.shared)
        assertEquals("How to ollie", own.title)
    }

    @Test
    fun `deleting a private save sends nothing`() = runTest {
        val id = ada.save(share = false)
        ada.tutorials.delete(id)

        assertTrue(ada.jobs().isEmpty())
    }

    @Test
    fun `a withdrawal from somebody else, or of nothing, does nothing`() = runTest {
        ada.save()
        ada.flush()
        bo.receive()
        val id = bo.tutorialsFor().single().id

        val cy = Phone()
        bo.befriend(cy)
        assertFalse(bo.tutorials.ingest(TutorialLink.withdrawal(id).toUnsigned(NOW_MS / 1000 + 9), cy.pubkey, bo.pubkey), "cy sent nothing")
        assertFalse(bo.tutorials.ingest(TutorialLink.withdrawal("nothing").toUnsigned(), ada.pubkey, bo.pubkey))

        assertEquals(1, bo.tutorialsFor().size)
    }

    // ---- arrival order ----------------------------------------------------------------
    //
    // A wrap is backdated by up to two days, so a share and its later withdrawal reach a friend who
    // syncs after both in any order. The rumor's own time decides, and a withdrawal leaves a tombstone.

    private val ollie = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
    private val t0 = NOW_MS / 1000 - 1_000

    @Test
    fun `a withdrawal that arrives before its share keeps the share out`() = runTest {
        bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey)

        assertFalse(bo.tutorials.ingest(rumor(url = ollie, at = t0), ada.pubkey, bo.pubkey), "the share is older than the withdrawal")
        assertTrue(bo.tutorialsFor().isEmpty())
    }

    @Test
    fun `a share then its withdrawal, in either order, ends withdrawn`() = runTest {
        assertTrue(bo.tutorials.ingest(rumor(url = ollie, at = t0), ada.pubkey, bo.pubkey))
        assertTrue(bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey))
        assertTrue(bo.tutorialsFor().isEmpty())
        assertFalse(bo.tutorials.ingest(rumor(url = ollie, at = t0), ada.pubkey, bo.pubkey), "the old share again is not news")
        assertTrue(bo.tutorialsFor().isEmpty())
    }

    @Test
    fun `an old withdrawal does not delete a share that came after it`() = runTest {
        // unshare at t0+10, re-share at t0+20: the friend sees the re-share first.
        assertTrue(bo.tutorials.ingest(rumor(url = ollie, title = "again", at = t0 + 20), ada.pubkey, bo.pubkey))
        assertFalse(bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey))

        assertEquals("again", bo.tutorialsFor().single().title)
    }

    @Test
    fun `a share newer than the withdrawal brings the link back`() = runTest {
        bo.tutorials.ingest(rumor(url = ollie, at = t0), ada.pubkey, bo.pubkey)
        bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey)
        assertTrue(bo.tutorialsFor().isEmpty())

        assertTrue(bo.tutorials.ingest(rumor(url = ollie, title = "back", at = t0 + 20), ada.pubkey, bo.pubkey))
        assertEquals("back", bo.tutorialsFor().single().title)
        // And the withdrawal turning up late, again, does not take it.
        assertFalse(bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey))
        assertEquals("back", bo.tutorialsFor().single().title)
    }

    @Test
    fun `a withdrawal only takes the sender's own row of that d`() = runTest {
        bo.tutorials.ingest(TutorialLink.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey)
        val cy = Phone()
        bo.befriend(cy)

        assertTrue(bo.tutorials.ingest(rumor(url = ollie, at = t0), cy.pubkey, bo.pubkey), "ada's tombstone is not cy's")
    }

    @Test
    fun `the sender's withdrawal is later than the share even inside one second`() = runTest {
        val id = ada.save()
        ada.flush()
        // No clock movement: delete in the same second as the save.
        assertTrue(ada.tutorials.delete(id))
        ada.flush()

        // The friend syncs late and gets the withdrawal first.
        bo.receive(newestWrapFirst = true)

        assertTrue(bo.tutorialsFor().isEmpty(), "the withdrawal is later than the share, whichever comes first")
    }

    @Test
    fun `unsharing then sharing again, received backwards, ends shared`() = runTest {
        val id = ada.save(title = "one")
        ada.flush()
        assertTrue(ada.tutorials.edit(id, title = "one", shared = false))
        ada.flush()
        assertTrue(ada.tutorials.edit(id, title = "two", shared = true))
        ada.flush()

        bo.receive(newestWrapFirst = true)

        assertEquals("two", bo.tutorialsFor().single().title)
    }

    // ---- re-sharing -------------------------------------------------------------------

    @Test
    fun `sharing again updates the friend's copy`() = runTest {
        val id = ada.save(title = "How to ollie")
        ada.flush()
        bo.receive()

        ada.clock += 60_000
        bo.clock += 60_000
        assertTrue(ada.tutorials.edit(id, title = "Ollie, the proper way", shared = true))
        ada.flush()
        bo.receive()

        val got = bo.tutorialsFor().single()
        assertEquals("Ollie, the proper way", got.title)
        assertEquals(1, bo.db.tutorialLinkDao().countFrom(bo.pubkey, ada.pubkey), "an update, not a second row")
    }

    @Test
    fun `an older copy does not replace a newer one`() = runTest {
        val newer = rumor(url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "newer", at = NOW_MS / 1000)
        val older = rumor(url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", title = "older", at = NOW_MS / 1000 - 100)

        assertTrue(bo.tutorials.ingest(newer, ada.pubkey, bo.pubkey))
        assertFalse(bo.tutorials.ingest(older, ada.pubkey, bo.pubkey))
        assertFalse(bo.tutorials.ingest(newer, ada.pubkey, bo.pubkey), "the same one again is not news")

        assertEquals("newer", bo.tutorialsFor().single().title)
    }

    @Test
    fun `turning sharing on later shares it`() = runTest {
        val id = ada.save(share = false)
        ada.clock += 1_000
        assertTrue(ada.tutorials.edit(id, title = "How to ollie", shared = true))
        ada.flush()
        bo.receive()

        assertEquals(1, bo.tutorialsFor().size)
    }

    @Test
    fun `a share is read when it runs, so a save deleted before it goes is not sent`() = runTest {
        val id = ada.save()
        ada.db.tutorialLinkDao().delete(ada.pubkey, "", id)
        ada.flush()

        assertEquals(0, relay.events().size)
    }

    @Test
    fun `saving the same link for the same variant twice is one save`() = runTest {
        val first = ada.save(share = false)
        val again = ada.tutorials.save(link(), "other title", skate, "ollie", "flat", emptyList(), share = false)

        assertEquals(SaveTutorialResult.AlreadySaved(first), again)
        assertEquals(1, ada.tutorialsFor().size)
        // The same link for another trick is another row.
        ada.save(trick = "kickflip", share = false)
        assertEquals(1, ada.tutorialsFor("kickflip").size)
    }

    // ---- reading ----------------------------------------------------------------------

    @Test
    fun `the chip finds the first tutorial for each trick of a sport`() = runTest {
        bo.tutorials.ingest(rumor(id = "f1", url = "https://www.youtube.com/watch?v=FRIENDFRIEN"), ada.pubkey, bo.pubkey)
        val mine = bo.save(url = "https://www.youtube.com/watch?v=MINEMINEMIN", share = false, trick = "ollie")
        bo.save(url = "https://www.youtube.com/watch?v=HEELFLIPHEE", share = false, trick = "heelflip")

        val first = TutorialUploads.chips(bo.tutorials.observeSavedBySport(skate).first(), emptyList())

        assertEquals(FirstTutorial.Link("https://www.youtube.com/watch?v=MINEMINEMIN"), first["ollie"], "my own leads")
        assertEquals(FirstTutorial.Link("https://www.youtube.com/watch?v=HEELFLIPHEE"), first["heelflip"])
        assertEquals(setOf("ollie", "heelflip"), first.keys)
        assertNotNull(mine)
    }

    private companion object {
        const val NOW_MS = 1_760_000_000_000L
    }
}
