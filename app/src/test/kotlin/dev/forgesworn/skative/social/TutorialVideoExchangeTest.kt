package dev.forgesworn.skative.social

import android.app.Application
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.signet.contacts.wire.ProjectedTier
import dev.forgesworn.signet.contacts.wire.applyProjection
import dev.forgesworn.signet.contacts.wire.emptyContactsState
import dev.forgesworn.skative.contacts.ContactsDirectory
import dev.forgesworn.skative.contacts.ContactsDirectoryState
import dev.forgesworn.skative.contacts.contact
import dev.forgesworn.skative.contacts.pairing
import dev.forgesworn.skative.contacts.projection
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.RemoteClipCache
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlobDescriptor
import dev.forgesworn.skative.net.BlobPresence
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.BlossomHeadFailed
import dev.forgesworn.skative.net.BlossomRefused
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Digests
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip46Refused
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.ReportType
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.TutorialVideo
import dev.forgesworn.skative.protocol.TutorialWorked
import dev.forgesworn.skative.protocol.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An uploaded tutorial video, end to end between identities over the real gift
 * wrap and a stand-in Blossom (§29a, §29b, §35 session 14): Ada uploads and
 * shares one, Bo (a friend) gets the row, fetches and plays it, and a
 * withdrawal, an unfriending and a "worked for me" are followed.
 *
 * Transformer cannot export under a unit test, so the cut is a function that
 * writes known bytes and records what it was asked for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TutorialVideoExchangeTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val phones = mutableListOf<Phone>()
    private val temp = Files.createTempDirectory("tutorial-video-test").toFile()

    private val video = ByteArray(4096) { (it * 7).toByte() }

    /** One Blossom for everyone, keeping what it is given, so a blob can be fetched, deleted and refused. */
    private val blossom = object : BlossomClient() {
        val blobs = mutableMapOf<String, ByteArray>()
        var uploads = 0
        var downloads = 0
        val deleted = mutableListOf<String>()
        var refuse: Int? = null

        /** Runs inside the next upload, once, before the server answers: what the rider does meanwhile. */
        var duringUpload: (suspend () -> Unit)? = null

        /** The next upload lands on the server, and then its answer is lost on the way back. */
        var loseAnswer = false

        /** Every delete fails while set, as a server that is down would. */
        var failDeletes = false

        /** A delete of a blob the server never got is a 401, not a 404, while set, as some servers answer. */
        var refuseDeletesOfMissing = false

        /** Every delete asked for, with the server it was sent to. */
        val deletes = mutableListOf<Pair<String, String>>()

        /** How many buffers an upload reports its bytes in. None keeps an upload silent, as most tests want. */
        var progressChunks = 0

        /** How many times the body is written, each counting from nothing: OkHttp sends it again after a reset or a redirect. */
        var progressPasses = 1

        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): BlobDescriptor {
            duringUpload?.let { duringUpload = null; it() }
            // A real upload reports from another thread while the job waits on it; the delay is the stand-in for that wait,
            // long enough for the job to write a row (on Room's thread) before the next report.
            repeat(progressPasses) {
                repeat(progressChunks) { chunk -> onProgress(100L * (chunk + 1), 100L * progressChunks); delay(PROGRESS_GAP_MS) }
            }
            refuse?.let { throw BlossomRefused(it, server, "no") }
            uploads++
            val hash = file.inputStream().use { BlossomAuth.sha256(it) }
            blobs[hash] = file.readBytes()
            if (loseAnswer) {
                loseAnswer = false
                throw IOException("timeout")
            }
            return BlobDescriptor(url = "https://blossom.example/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }

        /** Runs inside the next HEAD, once, before it answers: what the rider does meanwhile. */
        var duringHead: (suspend () -> Unit)? = null

        /** What a HEAD answers instead of the truth, while set: a server that will not say. */
        var presence: BlobPresence? = null

        /** Every HEAD fails while set, as a server that is down would. */
        var failHeads = false

        /** Servers that give no answer at all, as one that shut down or a phone offline would. */
        val unreachable = mutableSetOf<String>()

        /** How many HEADs were asked. */
        var heads = 0

        override suspend fun has(sha256: String, server: String): BlobPresence {
            heads++
            duringHead?.let { duringHead = null; it() }
            if (server in unreachable) throw java.net.UnknownHostException(server)
            if (failHeads) throw BlossomHeadFailed(503, server)
            return presence ?: if (sha256 in blobs) BlobPresence.Present else BlobPresence.Gone
        }

        /** Runs inside the next download, once, before it finishes: what lands meanwhile. */
        var duringDownload: (suspend () -> Unit)? = null

        override suspend fun download(
            url: String,
            destination: File,
            expectedSha256: String?,
            requireHttps: Boolean,
            maxBytes: Long?,
            onProgress: (Long, Long) -> Unit,
        ): File {
            duringDownload?.let { duringDownload = null; it() }
            downloads++
            val bytes = blobs[url.substringAfterLast('/')] ?: throw IOException("Blossom download of $url failed: 404")
            destination.parentFile?.mkdirs()
            destination.writeBytes(bytes)
            return destination
        }

        /** Runs inside the next delete, once, after the server dropped the blob: what the rider does meanwhile. */
        var duringDelete: (suspend () -> Unit)? = null

        /** My Signet refuses to sign a delete while set: the rider, or a guardian's policy, said no. */
        var refuseSignature = false

        override suspend fun delete(sha256: String, server: String, signer: Signer, reason: String) {
            if (refuseSignature) throw Nip46Refused("rejected")
            deletes += sha256 to server
            if (failDeletes) throw IOException("Blossom delete at $server failed: 503")
            if (refuseDeletesOfMissing && sha256 !in blobs) throw IOException("Blossom delete at $server failed: 401")
            deleted += sha256
            blobs.remove(sha256)
            duringDelete?.let { duringDelete = null; it() }
        }
    }

    private lateinit var ada: Phone
    private lateinit var bo: Phone

    private class Cut(val maxShortSide: Int, val startMs: Long, val endMs: Long)

    private class Opened : OpenedWraps {
        val ids = mutableSetOf<String>()
        override suspend fun has(owner: String, wrapId: String) = "$owner/$wrapId" in ids
        override suspend fun add(owner: String, wrapId: String) {
            ids += "$owner/$wrapId"
        }
    }

    /** My Signet's directory as a phone holds it, set by the test. */
    private class Directory : ContactsDirectory {
        override val state = MutableStateFlow(ContactsDirectoryState())
        override suspend fun refreshForSharing(): ContactsDirectoryState = state.value
        override fun current(): ContactsDirectoryState = state.value
        override fun renameLocal(pubkey: String, label: String) = Unit

        /** A current, complete directory of [owner]'s with [kin] in Kin and [kith] in Kith. */
        fun prove(owner: String, kin: List<String>, kith: List<String> = emptyList()) {
            val contacts = kin.mapIndexed { i, key -> contact("${i + 1}", key, ProjectedTier.KIN) } +
                kith.mapIndexed { i, key -> contact("${i + 5}", key, ProjectedTier.KITH) }
            val projection = projection().copy(expiresAt = Long.MAX_VALUE / 2, contacts = contacts)
            state.value = ContactsDirectoryState(owner = owner, pairing = pairing(), contacts = applyProjection(emptyContactsState(), projection, 101))
        }
    }

    private inner class Phone(val directory: Directory? = null) {
        val db: SkativeDatabase = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java,
        ).allowMainThreadQueries().build()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val key = KeyGen.randomSigner()
        val signers: SignerProvider = loggedInSigners(identity, key)
        val pubkey get() = signers.requirePubkey().lowercase()
        val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })
        val friends = FriendsRepository(db, identity, contacts = directory)
        var clock = NOW_MS
        val publisherCache: File = Files.createTempDirectory(temp.toPath(), "cache").toFile()
        val settings = NetworkSettings(ApplicationProvider.getApplicationContext<Application>())
        val publisher = Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = friends,
            signers = signers,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(ApplicationProvider.getApplicationContext<Application>()),
            settings = settings,
            cacheDir = publisherCache,
            now = { clock },
        )
        val feedDir: File = Files.createTempDirectory(temp.toPath(), "feed").toFile()
        val tutorialsDir: File = Files.createTempDirectory(temp.toPath(), "tutorials").toFile()
        val cache = RemoteClipCache(feedDir, blossom)
        val cuts = mutableListOf<Cut>()
        var cutFails = false
        var cutSize = video.size.toLong()
        val videos = TutorialVideosRepository(
            db = db,
            friends = friends,
            signers = signers,
            publisher = publisher,
            tutorialsDir = tutorialsDir,
            cache = cache,
            now = { clock },
            jobsFor = { id -> RoomOutboxStore(db).observeForClaim(id) },
            trim = { _, startMs, endMs, output, _, _, _, maxShortSide, _ ->
                cuts += Cut(maxShortSide, startMs, endMs)
                if (cutFails) throw IOException("the codec said no")
                output.writeBytes(video)
                if (cutSize != video.size.toLong()) RandomAccessFile(output, "rw").use { it.setLength(cutSize) }
                output
            },
        )
        val opened = Opened()
        val feed = FeedSync(
            db = db, friends = friends, signers = signers, pool = pool, tutorialVideos = videos, openedWraps = opened,
            reports = ReportInbox(db, friends, now = { clock }),
        )
        private val seen = mutableSetOf<String>()

        init {
            phones += this
        }

        suspend fun befriend(other: Phone) = befriend(other.pubkey)

        suspend fun befriend(pubkey: String) {
            db.friendDao().upsert(FriendEntity(pubkey = pubkey, name = null, nip05 = null, addedAt = 0, source = "QR", sharedSecret = null))
        }

        /** Every value the jobs reported to the processor, before its throttle. */
        val progressReported = mutableListOf<Int>()

        /** While set, a value the jobs report between 20 and 50 fails to write, as a database error would. */
        var progressWriteFails = false

        suspend fun flush() {
            pool.awaitReady()
            OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
                publisher.run(job) {
                    progressReported += it
                    if (progressWriteFails && it in 21..49) throw IllegalStateException("the progress row did not write")
                    progress(it)
                }
            }.runPending()
        }

        suspend fun receive(allowRepeats: Boolean = false, newestWrapFirst: Boolean = false) {
            relay.events()
                .filter { it.kind == SkativeKinds.GIFT_WRAP && it.tagValue("p") == pubkey }
                .filter { allowRepeats || seen.add(it.id) }
                .let { if (newestWrapFirst) it.reversed() else it }
                .forEach { feed.receiveGiftWrap(it) }
        }

        suspend fun upload(
            title: String = "How to ollie",
            trick: String = "ollie",
            context: String? = "flat",
            modifiers: List<String> = emptyList(),
            shared: Boolean = true,
            notForU18: Boolean = false,
            startMs: Long = 1_000,
            endMs: Long = 61_000,
        ): SaveUploadResult = videos.saveUpload(
            sourceUri = Uri.parse("content://media/external/video/1"),
            startMs = startMs, endMs = endMs, rotationDegrees = 0, sourceWidth = 1920, sourceHeight = 1080,
            sport = skate, trickId = trick, contextId = context, modifierIds = modifiers,
            title = title, shared = shared, notForU18 = notForU18,
        )

        suspend fun uploaded(shared: Boolean = true, title: String = "How to ollie"): String =
            (upload(shared = shared, title = title) as SaveUploadResult.Saved).id

        suspend fun videosFor(trick: String = "ollie") = videos.observeForTrick(skate, trick).first()

        suspend fun jobs(type: OutboxJobType) = db.outboxDao().observeAll(1_000).first().filter { it.type == type.name }

        fun cachedFiles(): List<String> = feedDir.list().orEmpty().toList()
    }

    @Before
    fun open() = runBlocking {
        ada = Phone()
        bo = Phone()
        ada.befriend(bo)
        bo.befriend(ada)
    }

    @After
    fun close() {
        phones.forEach { it.db.close() }
        scope.cancel()
        temp.deleteRecursively()
    }

    private val skate = Sport.fromId("skate")

    // ---- sharing, receiving, fetching ---------------------------------------------------

    @Test
    fun `explicit download rejects a changed blob and failed current policy before network IO`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val hash = bo.videosFor().single().blobHash!!
        var checked = false
        val stale = runCatching {
            bo.videos.fetchExpected(ada.pubkey, id, "different-hash", beforeDownload = { checked = true; true })
        }.exceptionOrNull()
        assertIs<IOException>(stale)
        assertFalse(checked, "stale consent is refused before asking policy for another video")
        val denied = runCatching {
            bo.videos.fetchExpected(ada.pubkey, id, hash, beforeDownload = { false })
        }.exceptionOrNull()
        assertIs<IOException>(denied)
        assertEquals(0, blossom.downloads)
        assertTrue(bo.cachedFiles().isEmpty())
    }

    @Test
    fun `a stricter tag landing during policy check does not inherit the old download tap`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val hash = bo.videosFor().single().blobHash!!
        val failed = runCatching {
            bo.videos.fetchExpected(ada.pubkey, id, hash, beforeDownload = {
                val dao = bo.db.tutorialVideoDao()
                dao.upsert(dao.byKey(bo.pubkey, ada.pubkey, id)!!.copy(notForU18 = true))
                true
            })
        }.exceptionOrNull()
        assertIs<IOException>(failed)
        assertEquals(0, blossom.downloads, "row is rechecked after the suspendable policy check")
    }

    @Test
    fun `a shared upload reaches a friend as a row and plays after a fetch`(): Unit = runBlocking {
        val id = ada.uploaded()
        // The cut is a tutorial's: short side 720, the window the rider chose.
        assertEquals(listOf(720), ada.cuts.map { it.maxShortSide })
        assertEquals(1_000L, ada.cuts.single().startMs)
        ada.flush()
        bo.receive()

        val got = bo.videosFor().single()
        assertEquals("How to ollie", got.tutorial.title)
        assertEquals(ada.pubkey, got.tutorial.fromPubkey)
        assertEquals("30596:${ada.pubkey}:$id", got.address)
        assertEquals(60_000L, got.tutorial.durationMs)
        assertEquals("flat", got.tutorial.contextId)
        assertEquals(id, got.id)
        assertFalse(got.tutorial.shared)
        assertNull(got.filePath)
        assertEquals(0, blossom.downloads, "nothing is downloaded until a tap")
        assertNull(bo.videos.cachedFile(ada.pubkey, id))

        // The blob on Blossom is ciphertext, not the video.
        val blob = blossom.blobs.values.single()
        assertNotEquals(video.toList(), blob.toList())

        val fetched = bo.videos.fetch(ada.pubkey, id)
        assertEquals(bo.db.tutorialVideoDao().byKey(bo.pubkey, ada.pubkey, id)!!.blobHash, fetched.blobHash, "the blob it is a copy of")
        val path = fetched.path
        assertEquals(video.toList(), File(path).readBytes().toList())
        assertEquals(path, bo.videos.cachedFile(ada.pubkey, id))
        // A second tap is a cache hit.
        bo.videos.fetch(ada.pubkey, id)
        assertEquals(1, blossom.downloads)
        assertEquals(1, bo.cachedFiles().size)

        // The sender's own copy is hers, with the file under tutorials/.
        val own = ada.videosFor().single()
        assertTrue(own.isOwn)
        assertTrue(own.tutorial.shared)
        assertEquals(File(ada.tutorialsDir, "$id.mp4").absolutePath, own.filePath)
        assertEquals("30596:${ada.pubkey}:$id", own.address)
    }

    @Test
    fun `the upload reports its bytes between 20 and 50, and never goes backwards`(): Unit = runBlocking {
        blossom.progressChunks = 8
        ada.uploaded()

        ada.flush()

        val during = ada.progressReported.filter { it in 21..49 }
        assertTrue(during.isNotEmpty(), "bytes moved the bar: ${ada.progressReported}")
        assertEquals(ada.progressReported.sorted(), ada.progressReported, "never down: ${ada.progressReported}")
        assertTrue(ada.progressReported.containsAll(listOf(20, 50)), "the milestones stand: ${ada.progressReported}")
    }

    @Test
    fun `a body sent a second time does not take the bar back`(): Unit = runBlocking {
        blossom.progressChunks = 8
        blossom.progressPasses = 2
        ada.uploaded()

        ada.flush()

        assertTrue(ada.progressReported.any { it in 21..49 }, "bytes moved the bar: ${ada.progressReported}")
        assertEquals(ada.progressReported.sorted(), ada.progressReported, "never down: ${ada.progressReported}")
    }

    @Test
    fun `a progress write that fails does not hide the server's answer`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.progressChunks = 8
        blossom.refuse = BlossomRefused.TOO_LARGE
        ada.progressWriteFails = true

        ada.flush()

        val failed = ada.videos.observeJobs(id).first().single()
        assertEquals(OutboxState.FAILED, failed.state, "a 413 is final: ${failed.lastError}")
        assertEquals(1, failed.attempts)
        assertEquals(BlossomRefused.TOO_LARGE, BlossomRefused.codeIn(failed.lastError))
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty(), "and the encrypted copy is discarded")
    }

    @Test
    fun `an upload to one friend goes to every Kin and Kith friend, and to nobody else`(): Unit = runBlocking {
        val cy = Phone()
        val dee = Phone()
        ada.befriend(cy)
        cy.befriend(ada)
        ada.uploaded()
        ada.flush()
        bo.receive()
        cy.receive()
        dee.receive()

        assertEquals(1, bo.videosFor().size)
        assertEquals(1, cy.videosFor().size)
        assertTrue(dee.videosFor().isEmpty())
        assertEquals(2, relay.events().size, "one wrap per friend")
        assertEquals(1, blossom.uploads, "the video goes up once for all of them")
    }

    @Test
    fun `a private upload sends and uploads nothing`(): Unit = runBlocking {
        ada.uploaded(shared = false)
        ada.flush()
        bo.receive()

        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).isEmpty())
        assertTrue(bo.videosFor().isEmpty())
        assertEquals(0, relay.events().size)
        assertEquals(0, blossom.uploads)
        assertEquals(1, ada.videosFor().size)
    }

    @Test
    fun `sharing a private upload later uploads and sends it`(): Unit = runBlocking {
        val id = ada.uploaded(shared = false)
        ada.clock += 5_000
        assertTrue(ada.videos.setShared(id, true))
        ada.flush()
        bo.receive()

        assertEquals(id, bo.videosFor().single().id)
        assertEquals(1, blossom.uploads)
    }

    // ---- who it goes to: Kin, proven now ----------------------------------------------

    @Test
    fun `a share goes to Kin only, never Kith`(): Unit = runBlocking {
        val cy = Phone()
        val ed = Phone(Directory())
        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey), kith = listOf(cy.pubkey))
        bo.befriend(ed)
        cy.befriend(ed)
        ed.uploaded()
        ed.flush()
        bo.receive()
        cy.receive()

        assertEquals(1, bo.videosFor().size)
        assertTrue(cy.videosFor().isEmpty(), "Kith gets no tutorial video")
        assertEquals(1, relay.events().size)
    }

    @Test
    fun `a share waits on a directory it cannot prove, and uploads nothing`(): Unit = runBlocking {
        val ed = Phone(Directory())
        bo.befriend(ed)
        val id = ed.uploaded()
        ed.flush()

        val job = ed.videos.observeJobs(id).first().single()
        assertEquals(OutboxState.PENDING, job.state)
        assertEquals(0, job.attempts, "a wait, not a failure")
        assertEquals(0, blossom.uploads)
        assertEquals(0, relay.events().size)

        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey))
        ed.flush()
        bo.receive()
        assertEquals(1, bo.videosFor().size)
    }

    @Test
    fun `a lockdown holds the withdrawal's wraps, not its delete`(): Unit = runBlocking {
        val ed = Phone(Directory())
        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey))
        bo.befriend(ed)
        val id = ed.uploaded()
        ed.flush()
        bo.receive()
        val blob = blossom.blobs.keys.single()
        val proven = ed.directory.state.value

        // A guardian's lockdown stops Skative's contacts access in My Signet: a revoked grant is never fresh.
        ed.directory.state.value = proven.copy(contacts = proven.contacts.copy(revoked = true))
        ed.clock += 5_000
        ed.videos.setShared(id, false)
        ed.flush()
        bo.receive()

        assertTrue(blob in blossom.deleted, "the blob goes at once")
        assertTrue(blossom.blobs.isEmpty())
        assertNull(ed.db.tutorialVideoDao().byKey(ed.pubkey, "", id)!!.blobHash)
        val waiting = ed.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).single { it.state != OutboxState.DONE.name }
        assertEquals(OutboxState.PENDING.name, waiting.state, "the wraps wait")
        assertEquals(0, waiting.attempts)
        assertEquals(1, bo.videosFor().size, "no wrap went out")

        ed.directory.state.value = proven
        ed.flush()
        bo.clock += 10_000
        bo.receive()
        assertTrue(bo.videosFor().isEmpty())
        assertTrue(ed.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
    }

    @Test
    fun `a lockdown's polls do not sign the delete again`(): Unit = runBlocking {
        val ed = Phone(Directory())
        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey))
        bo.befriend(ed)
        val id = ed.uploaded()
        ed.flush()
        bo.receive()
        val blob = blossom.blobs.keys.single()
        val proven = ed.directory.state.value
        // A server that answers a delete of a blob it no longer has with 401.
        blossom.refuseDeletesOfMissing = true

        ed.directory.state.value = proven.copy(contacts = proven.contacts.copy(revoked = true))
        ed.clock += 5_000
        ed.videos.setShared(id, false)
        ed.flush()
        val heads = blossom.heads
        ed.flush()
        ed.flush()
        assertEquals(1, blossom.deletes.size, "deleted once, then recorded")
        assertEquals(heads, blossom.heads, "and not even asked about again")

        // Without the record (the cache was cleared), the server is asked first, and a gone blob is not deleted again.
        ed.publisherCache.listFiles().orEmpty().forEach { it.delete() }
        ed.flush()
        assertEquals(1, blossom.deletes.size)

        ed.directory.state.value = proven
        ed.flush()
        bo.clock += 10_000
        bo.receive()
        assertEquals(listOf(blob to ed.settings.blossomServer.first()), blossom.deletes.toList())
        assertTrue(bo.videosFor().isEmpty(), "the wraps went")
        assertTrue(ed.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
        assertTrue(ed.publisherCache.list().orEmpty().isEmpty(), "and the record went with the job")
    }

    @Test
    fun `a refused delete in a lockdown spends nothing and is tried again`(): Unit = runBlocking {
        val ed = Phone(Directory())
        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey))
        bo.befriend(ed)
        val id = ed.uploaded()
        ed.flush()
        bo.receive()
        val blob = blossom.blobs.keys.single()
        val proven = ed.directory.state.value

        ed.directory.state.value = proven.copy(contacts = proven.contacts.copy(revoked = true))
        blossom.refuseSignature = true
        ed.clock += 5_000
        ed.videos.setShared(id, false)
        repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS + 1) { ed.flush() }

        val waiting = ed.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).single { it.state != OutboxState.DONE.name }
        assertEquals(OutboxState.PENDING.name, waiting.state, "the wraps' wait decides the job")
        assertEquals(0, waiting.attempts)
        assertTrue(blob in blossom.blobs, "refused, so still up")

        blossom.refuseSignature = false
        ed.flush()
        assertFalse(blob in blossom.blobs, "the next run deletes it")

        ed.directory.state.value = proven
        ed.flush()
        bo.clock += 10_000
        bo.receive()
        assertTrue(bo.videosFor().isEmpty(), "and the wraps go once the list is proven")
        assertTrue(ed.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
    }

    @Test
    fun `a re-share after a lockdown's early delete uploads afresh`(): Unit = runBlocking {
        val ed = Phone(Directory())
        ed.directory!!.prove(ed.pubkey, kin = listOf(bo.pubkey))
        bo.befriend(ed)
        val id = ed.uploaded()
        ed.flush()
        bo.receive()
        val first = blossom.blobs.keys.single()
        val proven = ed.directory.state.value

        ed.directory.state.value = proven.copy(blocksAvailable = false)
        ed.clock += 5_000
        ed.videos.setShared(id, false)
        ed.flush()
        assertTrue(first in blossom.deleted)
        ed.clock += 5_000
        ed.videos.setShared(id, true)
        ed.flush()

        ed.directory.state.value = proven
        ed.flush()
        bo.clock += 20_000
        bo.receive(newestWrapFirst = true)

        assertEquals(2, blossom.uploads, "never the dead blob")
        assertFalse(first in blossom.blobs)
        assertEquals(id, bo.videosFor().single().id, "the withdrawal stood down")
        assertEquals(video.toList(), File(bo.videos.fetch(ed.pubkey, id).path).readBytes().toList(), "and the friend can play it")
    }

    @Test
    fun `the audience is read again after the upload`(): Unit = runBlocking {
        val cy = Phone()
        ada.befriend(cy)
        cy.befriend(ada)
        blossom.duringUpload = { ada.db.friendDao().markRemoved(bo.pubkey, 1) }
        ada.uploaded()
        ada.flush()
        bo.receive()
        cy.receive()

        assertTrue(bo.videosFor().isEmpty(), "removed while the video went up: no key for them")
        assertEquals(1, cy.videosFor().size)
    }

    @Test
    fun `with no friends to send to nothing is uploaded`(): Unit = runBlocking {
        val lone = Phone()
        lone.uploaded()
        lone.flush()

        assertEquals(0, blossom.uploads)
        assertEquals(0, relay.events().size)
    }

    @Test
    fun `a stranger's upload is dropped, and held until they are a friend`(): Unit = runBlocking {
        val stranger = Phone()
        stranger.befriend(bo)
        stranger.uploaded()
        stranger.flush()
        bo.receive()

        assertTrue(bo.videosFor().isEmpty())
        val wrap = relay.events().single { it.kind == SkativeKinds.GIFT_WRAP }
        assertFalse(bo.opened.has(bo.pubkey, wrap.id), "not remembered: adding them later should bring it in")

        bo.befriend(stranger)
        bo.receive(allowRepeats = true)
        assertEquals(1, bo.videosFor().size)
    }

    @Test
    fun `an upload whose answer was lost is sent again as the same bytes`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.loseAnswer = true
        ada.flush()
        assertTrue(ada.publisherCache.list().orEmpty().isNotEmpty(), "the encrypted copy and its key wait for the retry")
        assertNull(ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash)

        ada.flush()
        bo.receive()

        assertEquals(2, blossom.uploads)
        assertEquals(1, blossom.blobs.size, "the retry is the same blob, not a second one")
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList())
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty(), "and once it is recorded the copy goes")
    }

    @Test
    fun `a refusal as too big leaves no encrypted copy behind`(): Unit = runBlocking {
        ada.uploaded()
        blossom.refuse = BlossomRefused.TOO_LARGE
        ada.flush()

        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    @Test
    fun `a blob whose row was deleted during the upload is withdrawn until it is gone`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.duringUpload = { ada.videos.delete(id) }
        blossom.failDeletes = true
        ada.flush()
        val orphan = blossom.blobs.keys.single()
        assertTrue(
            ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).any { it.state == OutboxState.PENDING.name && orphan in it.payload },
            "its delete is queued, not tried once and forgotten",
        )

        ada.flush()
        assertEquals(setOf(orphan), blossom.blobs.keys, "the server is still down")
        blossom.failDeletes = false
        ada.flush()

        assertTrue(blossom.blobs.isEmpty())
        assertTrue(orphan in blossom.deleted)
        assertTrue(blossom.deletes.all { it.second == ada.settings.blossomServer.first() }, "where it went, not its url's host")
    }

    @Test
    fun `a withdrawal deletes the blob an unanswered upload may have left`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.loseAnswer = true
        ada.flush()
        val landed = blossom.blobs.keys.single()

        ada.clock += 5_000
        ada.videos.delete(id)
        ada.flush()

        assertTrue(landed in blossom.deleted)
        assertTrue(blossom.blobs.isEmpty())
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    @Test
    fun `a blob that landed as the login changed is still deleted`(): Unit = runBlocking {
        val id = ada.uploaded()
        val other = KeyGen.randomSigner()
        blossom.duringUpload = {
            ada.videos.delete(id)
            ada.signers.useSignet(other, "bunker://${other.pubkeyHex}?relay=wss://relay.test")
        }
        // The upload is recorded against no row, and queueing its delete throws: somebody else is logged in.
        ada.flush()
        val landed = blossom.blobs.keys.single()

        ada.signers.useSignet(ada.key, "bunker://${ada.key.pubkeyHex}?relay=wss://relay.test")
        ada.flush()

        assertTrue(landed in blossom.deleted, "the row's own withdrawal finds it through the kept copy")
        assertTrue(blossom.blobs.isEmpty())
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    @Test
    fun `an unanswered upload's blob is deleted where it went`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        blossom.loseAnswer = true
        ada.flush()
        val landed = blossom.blobs.keys.single()
        try {
            ada.settings.setBlossomServer("https://other.example")
            ada.clock += 5_000
            ada.videos.delete(id)
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
        }

        assertTrue((landed to first) in blossom.deletes, "not at the server configured since")
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    @Test
    fun `a kept upload is not sent again to another server`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        blossom.loseAnswer = true
        ada.flush()
        val landed = blossom.blobs.keys.single()
        try {
            ada.settings.setBlossomServer("https://other.example")
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
        }
        bo.receive()

        assertTrue((landed to first) in blossom.deletes, "the first server's copy goes")
        assertEquals(2, blossom.uploads)
        assertFalse(landed in blossom.blobs, "a fresh pair, not the same bytes on two servers")
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList())
    }

    @Test
    fun `an upload that never landed is not deleted`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.refuse = 500
        ada.flush()
        blossom.refuse = null
        assertTrue(blossom.blobs.isEmpty())
        blossom.refuseDeletesOfMissing = true

        ada.clock += 5_000
        ada.videos.delete(id)
        ada.flush()

        assertTrue(blossom.deletes.isEmpty(), "asked first, and it was never there")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    @Test
    fun `an orphan's delete is best effort`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.refuse = 500
        ada.flush()
        blossom.refuse = null
        // A server that will not say what it holds, and refuses to delete what it never got.
        blossom.presence = BlobPresence.Unknown
        blossom.refuseDeletesOfMissing = true

        ada.clock += 5_000
        ada.videos.delete(id)
        ada.flush()

        assertEquals(1, blossom.deletes.size, "tried once")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
        assertTrue(ada.publisherCache.list().orEmpty().isEmpty())
    }

    // ---- editing ------------------------------------------------------------------------

    @Test
    fun `an edit re-sends without uploading again and keeps the mark`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        assertTrue(bo.videos.markWorked(ada.pubkey, id))

        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, title = "Ollie, slowly", contextId = "ledge", modifierIds = listOf("switch", "fakie"), notForU18 = true))
        ada.flush()
        bo.clock += 5_000
        bo.receive()

        val got = bo.videosFor().single()
        assertEquals("Ollie, slowly", got.tutorial.title)
        assertEquals("ledge", got.tutorial.contextId)
        assertEquals(listOf("fakie", "switch"), got.tutorial.modifierIds)
        assertTrue(got.notForU18)
        assertNotNull(got.workedAt, "an edit does not forget that it worked for me")
        assertEquals(1, blossom.uploads, "the blob and its key are reused")
        assertEquals(2, ada.relayWrapsTo(bo), "the share and the edit")
    }

    @Test
    fun `an edit whose blob Blossom no longer has uploads afresh`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        // Gone from the server behind the row's back: a restore, or a withdrawal that died after its delete.
        blossom.blobs.clear()

        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
        ada.flush()
        bo.clock += 5_000
        bo.receive()

        assertEquals(2, blossom.uploads)
        assertEquals("Ollie, again", bo.videosFor().single().tutorial.title)
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList(), "the friend can play it")
    }

    @Test
    fun `an edit whose blob Blossom will not confirm reuses it`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        // A server that answers a HEAD with 401, 403 or 405: not a miss, so no second copy and no failure.
        blossom.presence = BlobPresence.Unknown

        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
        ada.flush()
        bo.clock += 5_000
        bo.receive()

        assertEquals(1, blossom.uploads)
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name }, "nothing failed or waits")
        assertEquals("Ollie, again", bo.videosFor().single().tutorial.title)
    }

    @Test
    fun `an edit that cannot ask Blossom retries and uploads nothing`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        blossom.blobs.clear()
        blossom.failHeads = true

        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
        ada.flush()

        val job = ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).single { it.state != OutboxState.DONE.name }
        assertEquals(OutboxState.PENDING.name, job.state, "tried again, not failed")
        assertEquals(1, blossom.uploads, "could not ask is not gone")
        assertNotNull(ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "the row still names its blob")

        blossom.failHeads = false
        ada.flush()
        assertEquals(2, blossom.uploads, "the blob really was gone, and now it is known")
    }

    @Test
    fun `a blob is asked about where it went, not at its url's host`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        // The server answered with a url on a host of its own, which gives no answer for a moment.
        blossom.unreachable += "https://blossom.example"

        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
        ada.flush()
        bo.clock += 5_000
        bo.receive()

        assertEquals(1, blossom.uploads, "the server it went to still has it")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
        assertEquals("Ollie, again", bo.videosFor().single().tutorial.title)
    }

    @Test
    fun `a silent old server is given up on at the last attempt, and its blob deleted later`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        ada.flush()
        bo.receive()
        val old = blossom.blobs.keys.single()
        try {
            ada.settings.setBlossomServer("https://other.example")
            blossom.unreachable += first
            ada.clock += 5_000
            assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
            repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1) { ada.flush() }
            assertEquals(1, blossom.uploads, "minutes of silence are not yet gone")
            assertEquals(old, ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash)

            ada.flush()
            assertEquals(2, blossom.uploads, "the last attempt uploads afresh")
            assertEquals("https://other.example", ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobServer)
            assertTrue(
                ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).any { it.state == OutboxState.PENDING.name && old in it.payload },
                "the old blob's delete waits, not dropped",
            )

            blossom.unreachable -= first
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
        }
        bo.clock += 5_000
        bo.receive()

        assertTrue((old to first) in blossom.deletes, "deleted where it went")
        assertFalse(old in blossom.blobs)
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).all { it.state == OutboxState.DONE.name })
        assertEquals("Ollie, again", bo.videosFor().single().tutorial.title)
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList(), "the friend can play it")
    }

    @Test
    fun `giving up on a blob queues its delete and clears the row together`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        ada.flush()
        val old = blossom.blobs.keys.single()
        try {
            ada.settings.setBlossomServer("https://other.example")
            blossom.unreachable += first
            ada.clock += 5_000
            assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
            repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1) { ada.flush() }
            // The new server turns the upload down, so the last attempt gives up on the old blob and then fails.
            blossom.refuse = 503
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
        }

        assertNull(ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "the row no longer names it")
        val queued = ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).filter { "deleteOnly" in it.payload && old in it.payload }
        assertEquals(1, queued.size, "and its delete is queued")
        assertTrue(Publisher.isTutorialBlobDelete(queued.single().toJob()), "and is the kind the screen and the revival look for")
    }

    @Test
    fun `a clear of the row that fails takes the queued delete with it`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        ada.flush()
        val old = blossom.blobs.keys.single()
        try {
            ada.settings.setBlossomServer("https://other.example")
            blossom.unreachable += first
            ada.clock += 5_000
            assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
            repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1) { ada.flush() }
            // As a process dying between the two writes: the row's clear does not happen.
            ada.db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER no_clear BEFORE UPDATE ON tutorial_videos BEGIN SELECT RAISE(ABORT, 'no clear'); END",
            )
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
        }

        assertEquals(old, ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "the row is as it was")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).none { "deleteOnly" in it.payload }, "and no delete is left queued")
    }

    @Test
    fun `a delete stands down for a blob the row names again, not for another or a gone row`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        val named = blossom.blobs.keys.single()
        val server = ada.settings.blossomServer.first()
        fun deleteJob(rowId: String, hash: String) = OutboxJob(
            id = "d-$rowId-$hash", type = OutboxJobType.PUBLISH_TUTORIAL_VIDEO, claimId = rowId,
            payload = """{"rowId":"$rowId","deleteOnly":"true","blobHash":"$hash","server":"$server"}""",
            state = OutboxState.PENDING, attempts = 0, lastError = null, progress = 0, createdAt = NOW_MS, updatedAt = NOW_MS,
            pubkey = ada.pubkey,
        )
        val saved = RoomOutboxStore(ada.db)

        saved.save(deleteJob(id, named))
        ada.flush()
        assertTrue(blossom.deletes.isEmpty(), "the row names it: it is the row's now")
        assertEquals(OutboxState.DONE, saved.byId("d-$id-$named")!!.state)
        assertTrue(named in blossom.blobs)

        val other = "e".repeat(64)
        blossom.blobs[other] = video
        saved.save(deleteJob(id, other))
        ada.flush()
        assertTrue((other to server) in blossom.deletes, "another blob than the row's is deleted")
        assertEquals(named, ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "and the row keeps its own")

        val gone = "f".repeat(64)
        blossom.blobs[gone] = video
        saved.save(deleteJob("no-such-row", gone))
        ada.flush()
        assertTrue((gone to server) in blossom.deletes, "a row that is gone does not hold the delete back")
        assertEquals(OutboxState.DONE, saved.byId("d-no-such-row-$gone")!!.state)
    }

    @Test
    fun `a delete that cannot be queued leaves the row naming its blob`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        ada.flush()
        val old = blossom.blobs.keys.single()
        val other = KeyGen.randomSigner()
        try {
            ada.settings.setBlossomServer("https://other.example")
            blossom.unreachable += first
            ada.clock += 5_000
            assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
            repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS - 1) { ada.flush() }
            // Somebody else is logged in by the time the last attempt gives up, so queueing the delete throws.
            blossom.duringHead = { ada.signers.useSignet(other, "bunker://${other.pubkeyHex}?relay=wss://relay.test") }
            ada.flush()
        } finally {
            ada.settings.setBlossomServer("")
            ada.signers.useSignet(ada.key, "bunker://${ada.key.pubkeyHex}?relay=wss://relay.test")
        }

        assertEquals(old, ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "the row is as it was")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).none { "deleteOnly" in it.payload }, "and no delete was queued")
    }

    @Test
    fun `offline is never given up on`(): Unit = runBlocking {
        val id = ada.uploaded()
        val first = ada.settings.blossomServer.first()
        ada.flush()
        try {
            ada.settings.setBlossomServer("https://other.example")
            blossom.unreachable += listOf(first, "https://other.example")
            ada.clock += 5_000
            assertTrue(ada.videos.edit(id, "Ollie, again", "flat", emptyList(), false))
            repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS) { ada.flush() }
        } finally {
            ada.settings.setBlossomServer("")
        }

        assertEquals(1, blossom.uploads)
        assertNotNull(ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash, "the row still names its blob")
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).none { "deleteOnly" in it.payload })
    }

    @Test
    fun `editing a private upload sends nothing`(): Unit = runBlocking {
        val id = ada.uploaded(shared = false)
        ada.clock += 5_000
        assertTrue(ada.videos.edit(id, "New title", "flat", emptyList(), false))

        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).isEmpty())
        assertEquals("New title", ada.videosFor().single().tutorial.title)
    }

    @Test
    fun `an edit that is no change queues nothing, and a stranger's id cannot be edited`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        assertTrue(ada.videos.edit(id, "How to ollie", "flat", emptyList(), false))
        assertFalse(ada.videos.edit("nothing", "x", null, emptyList(), false))
        assertFalse(ada.videos.edit(id, "   ", "flat", emptyList(), false), "a tutorial keeps a title")

        assertEquals(1, ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).size)
    }

    private suspend fun Phone.relayWrapsTo(other: Phone): Int =
        relay.events().count { it.kind == SkativeKinds.GIFT_WRAP && it.tagValue("p") == other.pubkey }

    // ---- withdrawal ---------------------------------------------------------------------

    @Test
    fun `unsharing withdraws it, deletes the blob and the cached file, keeps the riders own`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        bo.videos.fetch(ada.pubkey, id)
        assertEquals(1, bo.cachedFiles().size)

        ada.clock += 5_000
        assertTrue(ada.videos.setShared(id, false))
        ada.flush()
        bo.receive()

        assertTrue(bo.videosFor().isEmpty(), "the row is gone")
        assertTrue(bo.cachedFiles().isEmpty(), "and so is the decrypted file")
        assertNull(bo.db.tutorialVideoDao().byKey(bo.pubkey, ada.pubkey, id))
        assertEquals(1, blossom.deleted.size, "the blob is deleted")
        assertEquals(ada.settings.blossomServer.first(), blossom.deletes.single().second, "where it went")
        assertTrue(blossom.blobs.isEmpty())
        val own = ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)
        assertNotNull(own)
        assertFalse(own.shared)
        assertNull(own.blobHash, "the blob fields are cleared")
        assertNull(own.blobServer)
        assertNull(own.contentKey)
        assertTrue(File(own.filePath!!).isFile, "the rider keeps their video")
    }

    @Test
    fun `deleting a shared upload withdraws it and removes the file`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val file = File(ada.videosFor().single().filePath!!)
        assertTrue(file.isFile)

        ada.clock += 5_000
        assertTrue(ada.videos.delete(id))
        assertTrue(ada.videosFor().isEmpty())
        assertFalse(file.exists())
        ada.flush()
        bo.receive()

        assertTrue(bo.videosFor().isEmpty())
        assertEquals(1, blossom.deleted.size)
        assertTrue(blossom.blobs.isEmpty())
    }

    @Test
    fun `deleting a private upload sends nothing and removes the file`(): Unit = runBlocking {
        val id = ada.uploaded(shared = false)
        val file = File(ada.videosFor().single().filePath!!)
        assertTrue(ada.videos.delete(id))

        assertFalse(file.exists())
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).isEmpty())
        assertFalse(ada.videos.delete(id), "already gone")
    }

    @Test
    fun `deleting before the share ran uploads nothing and leaves no blob behind`(): Unit = runBlocking {
        val id = ada.uploaded()
        // The share job finds no row, and the withdrawal has no blob to delete.
        ada.clock += 5_000
        ada.videos.delete(id)
        ada.flush()

        assertEquals(0, blossom.uploads)
        assertTrue(blossom.blobs.isEmpty())
    }

    @Test
    fun `sharing again before a withdrawal ran keeps the blob the new share reuses`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()

        ada.clock += 5_000
        ada.videos.setShared(id, false)
        ada.clock += 5_000
        ada.videos.setShared(id, true)
        ada.flush()
        bo.clock += 20_000
        bo.receive(newestWrapFirst = true)

        assertEquals(id, bo.videosFor().single().id)
        assertTrue(blossom.deleted.isEmpty(), "the withdrawal stood down")
        assertEquals(1, blossom.blobs.size)
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList(), "and the friend can still play it")
    }

    @Test
    fun `sharing again while the withdrawal deletes the blob uploads afresh`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val first = ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.contentKey

        ada.clock += 5_000
        ada.videos.setShared(id, false)
        blossom.duringDelete = {
            ada.clock += 5_000
            ada.videos.setShared(id, true)
        }
        ada.flush()

        val row = ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!
        assertTrue(row.shared)
        assertNull(row.blobHash, "the deleted blob is forgotten though the row is shared again")
        ada.flush()
        bo.clock += 20_000
        bo.receive(newestWrapFirst = true)

        assertEquals(2, blossom.uploads)
        assertNotEquals(first, ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.contentKey, "a new key")
        assertEquals(video.toList(), File(bo.videos.fetch(ada.pubkey, id).path).readBytes().toList(), "and the friend can play it")
    }

    @Test
    fun `a share after a withdrawal re-uploads, under a new key`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        ada.clock += 5_000
        ada.videos.setShared(id, false)
        ada.flush()
        ada.clock += 5_000
        ada.videos.setShared(id, true)
        ada.flush()
        bo.clock += 20_000
        bo.receive(newestWrapFirst = true)

        assertEquals(2, blossom.uploads)
        assertEquals(id, bo.videosFor().single().id)
    }

    // ---- unfriending --------------------------------------------------------------------

    @Test
    fun `a friend removed since is not shown, their cached file goes, and it returns with them`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        bo.videos.fetch(ada.pubkey, id)
        assertEquals(1, bo.videosFor().size)

        bo.db.friendDao().markRemoved(ada.pubkey, 1)
        bo.videos.onFriendsChanged(emptySet<String>() + KeyGen.randomSigner().pubkeyHex)

        assertTrue(bo.videosFor().isEmpty(), "what a former friend shared is not shown")
        assertNull(bo.videos.observeReceived(ada.pubkey, id).first())
        assertTrue(bo.cachedFiles().isEmpty(), "the decrypted copy is deleted")
        assertNotNull(bo.db.tutorialVideoDao().byKey(bo.pubkey, ada.pubkey, id), "the row waits, hidden")
        assertFailsFetch(bo, ada.pubkey, id)

        bo.befriend(ada)
        assertEquals(1, bo.videosFor().size)
    }

    private suspend fun assertFailsFetch(phone: Phone, from: String, id: String) {
        val failure = runCatching { phone.videos.fetch(from, id) }.exceptionOrNull()
        assertIs<IOException>(failure)
    }

    // ---- "it worked for me" -------------------------------------------------------------

    @Test
    fun `a mark reaches the author only, shows on the tutorial, and is taken back`(): Unit = runBlocking {
        val id = ada.uploaded()
        val cy = Phone()
        ada.befriend(cy)
        cy.befriend(ada)
        bo.befriend(cy)
        ada.flush()
        bo.receive()
        cy.receive()
        val before = relay.events().size

        bo.clock += 5_000
        assertTrue(bo.videos.markWorked(ada.pubkey, id))
        assertNotNull(bo.videosFor().single().workedAt)
        bo.flush()

        val marks = relay.events().drop(before)
        assertEquals(1, marks.size, "one wrap")
        assertEquals(ada.pubkey, marks.single().tagValue("p"), "to the author, and to nobody else")
        ada.receive()
        cy.receive()
        assertEquals(listOf(bo.pubkey), ada.videos.observeMarks(id).first().map { it.fromPubkey })
        assertTrue(cy.videos.observeMarks(id).first().isEmpty())

        bo.clock += 5_000
        assertTrue(bo.videos.unmarkWorked(ada.pubkey, id))
        assertNull(bo.videosFor().single().workedAt)
        bo.flush()
        ada.clock += 10_000
        ada.receive()

        assertTrue(ada.videos.observeMarks(id).first().isEmpty())
    }

    @Test
    fun `marks are one per friend, and an older one never undoes a newer`(): Unit = runBlocking {
        val id = ada.uploaded()
        val key = TutorialWorked.address(ada.pubkey, id)
        val mark = { at: Long -> TutorialWorked(ada.pubkey, id).toUnsigned(at) }
        val unmark = { at: Long -> TutorialWorked.withdrawal(ada.pubkey, id).toUnsigned(at) }
        val t = NOW_MS / 1000

        assertTrue(ada.videos.onTutorialWorked(mark(t), bo.pubkey, ada.pubkey))
        assertTrue(ada.videos.onTutorialWorked(mark(t + 5), bo.pubkey, ada.pubkey))
        assertEquals(listOf(t + 5), ada.videos.observeMarks(id).first().map { it.at }, "one mark, the newer")
        assertTrue(ada.videos.onTutorialWorked(unmark(t + 3), bo.pubkey, ada.pubkey), "taken, and older, so ignored")
        assertEquals(1, ada.videos.observeMarks(id).first().size)
        assertTrue(ada.videos.onTutorialWorked(unmark(t + 9), bo.pubkey, ada.pubkey))
        assertTrue(ada.videos.observeMarks(id).first().isEmpty())
        assertEquals("30596:${ada.pubkey}:$id", key)
    }

    @Test
    fun `an un-mark opened before its mark still wins`(): Unit = runBlocking {
        val id = ada.uploaded()
        val t = NOW_MS / 1000

        // Relays hand wraps back in any order: the taking back (t + 9) is opened first.
        assertTrue(ada.videos.onTutorialWorked(TutorialWorked.withdrawal(ada.pubkey, id).toUnsigned(t + 9), bo.pubkey, ada.pubkey))
        assertTrue(ada.videos.onTutorialWorked(TutorialWorked(ada.pubkey, id).toUnsigned(t), bo.pubkey, ada.pubkey))

        assertTrue(ada.videos.observeMarks(id).first().isEmpty(), "the older mark loses to the newer un-mark")
        // A newer mark still brings it back.
        assertTrue(ada.videos.onTutorialWorked(TutorialWorked(ada.pubkey, id).toUnsigned(t + 20), bo.pubkey, ada.pubkey))
        assertEquals(listOf(t + 20), ada.videos.observeMarks(id).first().map { it.at })
    }

    @Test
    fun `a mark from a non-friend is held, and taken once they are a friend`(): Unit = runBlocking {
        val id = ada.uploaded()
        val cy = Phone()
        val wrap = Nip59.wrap(TutorialWorked(ada.pubkey, id).toUnsigned(NOW_MS / 1000), cy.signers.requireSigner(), ada.pubkey)
        ada.feed.receiveGiftWrap(wrap)

        assertTrue(ada.videos.observeMarks(id).first().isEmpty())
        assertFalse(ada.opened.has(ada.pubkey, wrap.id), "held: the friend list may just not be loaded yet")

        ada.befriend(cy)
        ada.feed.receiveGiftWrap(wrap)
        assertEquals(listOf(cy.pubkey), ada.videos.observeMarks(id).first().map { it.fromPubkey })
    }

    @Test
    fun `a mark from a non-friend is held, one for the wrong tutorial dropped`(): Unit = runBlocking {
        val id = ada.uploaded()
        val stranger = Phone()
        val cy = Phone()
        ada.befriend(cy)
        val at = NOW_MS / 1000

        // From somebody who is not a friend.
        val fromStranger = Nip59.wrap(TutorialWorked(ada.pubkey, id).toUnsigned(at), stranger.signers.requireSigner(), ada.pubkey)
        ada.feed.receiveGiftWrap(fromStranger)
        // From a friend, but naming a tutorial that is somebody else's.
        val elsewhere = Nip59.wrap(TutorialWorked(cy.pubkey, id).toUnsigned(at), bo.signers.requireSigner(), ada.pubkey)
        ada.feed.receiveGiftWrap(elsewhere)
        // From a friend, naming a tutorial of Ada's that does not exist.
        val nothing = Nip59.wrap(TutorialWorked(ada.pubkey, "no-such-tutorial").toUnsigned(at), bo.signers.requireSigner(), ada.pubkey)
        ada.feed.receiveGiftWrap(nothing)
        // From Ada herself, which is no friend's mark.
        val received = Nip59.wrap(TutorialWorked(ada.pubkey, id).toUnsigned(at), ada.signers.requireSigner(), ada.pubkey)
        ada.feed.receiveGiftWrap(received)

        assertTrue(ada.videos.observeMarks(id).first().isEmpty())
        assertEquals(0, ada.db.outboxDao().observeAll(100).first().count { it.type == OutboxJobType.PUBLISH_TUTORIAL_WORKED.name })
        for (wrap in listOf(elsewhere, nothing, received)) {
            assertTrue(ada.opened.has(ada.pubkey, wrap.id), "dropped for good: opening it again changes nothing")
        }
        assertFalse(ada.opened.has(ada.pubkey, fromStranger.id), "a non-friend's is held, not forgotten")
        assertFalse(ada.videos.onTutorialWorked(TutorialWorked(ada.pubkey, id).toUnsigned(at), stranger.pubkey, ada.pubkey))
        assertFalse(ada.videos.onTutorialWorked(TutorialWorked(cy.pubkey, id).toUnsigned(at), bo.pubkey, ada.pubkey))
    }

    @Test
    fun `a rider cannot mark their own tutorial, a stranger's, or one they do not hold`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()

        assertFalse(ada.videos.markWorked(ada.pubkey, id), "never on your own")
        assertFalse(bo.videos.markWorked(KeyGen.randomSigner().pubkeyHex, id), "not from a stranger")
        assertFalse(bo.videos.markWorked(ada.pubkey, "no-such-tutorial"))
        assertTrue(bo.jobs(OutboxJobType.PUBLISH_TUTORIAL_WORKED).isEmpty())
    }

    @Test
    fun `marks go with a deleted tutorial`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.videos.onTutorialWorked(TutorialWorked(ada.pubkey, id).toUnsigned(NOW_MS / 1000), bo.pubkey, ada.pubkey)
        assertEquals(1, ada.videos.observeMarks(id).first().size)

        ada.videos.delete(id)
        assertTrue(ada.videos.observeMarks(id).first().isEmpty())
    }

    // ---- reports ------------------------------------------------------------------------

    @Test
    fun `a report keyed by the address goes private to the author, never public`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val item = bo.videosFor().single()
        val address = "30596:${ada.pubkey}:$id"
        assertEquals(address, ReportItems.key(item))
        assertEquals(address, ReportItems.filterItem(item).itemKey)
        assertEquals(ada.pubkey, ReportItems.filterItem(item).authorPubkey)
        assertEquals(address, ReportItems.target(item).address)

        val preview = bo.publisher.previewReport(ReportItems.target(item))
        assertTrue(preview.isPrivate)
        assertFalse(preview.needsItem)

        val queued = assertIs<ReportResult.Queued>(bo.publisher.publishReport(ReportItems.target(item), ReportType.HARASSMENT, "not on"))
        assertTrue(queued.isPrivate)
        val before = relay.events().size
        bo.flush()
        assertTrue(relay.events().none { it.kind == 1984 }, "nothing public")
        ada.receive()

        assertEquals(1, relay.events().size - before, "one wrap, to the author")
        val row = ada.db.reportSeenDao().all(ada.pubkey).single()
        assertEquals(address, row.itemKey)
        assertTrue(row.isPrivate)
        assertEquals(bo.pubkey, row.reporterPubkey)
    }

    @Test
    fun `the u18 tag travels and reaches the filter item`(): Unit = runBlocking {
        ada.upload(notForU18 = true)
        ada.flush()
        bo.receive()

        val item = bo.videosFor().single()
        assertTrue(item.notForU18)
        assertTrue(ReportItems.filterItem(item).contentWarningU18)
    }

    // ---- saving: what is refused --------------------------------------------------------

    @Test
    fun `a cut over three minutes is refused before anything is transcoded`(): Unit = runBlocking {
        val result = ada.upload(startMs = 0, endMs = 180_001)

        assertEquals(SaveUploadResult.TooLong, result)
        assertTrue(ada.cuts.isEmpty())
        assertTrue(ada.videosFor().isEmpty())
        // Exactly three minutes is fine.
        assertIs<SaveUploadResult.Saved>(ada.upload(startMs = 0, endMs = 180_000))
    }

    @Test
    fun `a file over 200 MB after the transcode is refused and deleted`(): Unit = runBlocking {
        ada.cutSize = TutorialVideosRepository.MAX_UPLOAD_BYTES + 1

        assertEquals(SaveUploadResult.TooBig, ada.upload())

        assertTrue(ada.tutorialsDir.list().orEmpty().isEmpty(), "the file is deleted")
        assertTrue(ada.videosFor().isEmpty())
        assertTrue(ada.jobs(OutboxJobType.PUBLISH_TUTORIAL_VIDEO).isEmpty())
    }

    @Test
    fun `a failed cut leaves no row and no file, and a blank title or a bad id is refused`(): Unit = runBlocking {
        ada.cutFails = true
        val failed = assertIs<SaveUploadResult.Failed>(ada.upload())
        assertEquals("the codec said no", failed.message)
        assertTrue(ada.tutorialsDir.list().orEmpty().isEmpty())
        assertTrue(ada.videosFor().isEmpty())

        ada.cutFails = false
        assertIs<SaveUploadResult.Failed>(ada.upload(title = " ​ "))
        assertIs<SaveUploadResult.Failed>(ada.upload(trick = "oll,ie"))
        assertTrue(ada.cuts.size == 1, "neither got as far as a cut")
    }

    // ---- the upload failing reaches the screen ------------------------------------------

    @Test
    fun `a Blossom refusal is the job's lastError, which the screen reads for the row`(): Unit = runBlocking {
        val id = ada.uploaded()
        blossom.refuse = 503
        ada.flush()

        val job = ada.videos.observeJobs(id).first().single()
        assertEquals(OutboxJobType.PUBLISH_TUTORIAL_VIDEO, job.type)
        assertEquals(1, job.attempts)
        assertEquals(OutboxState.PENDING, job.state, "a 503 may pass: it is tried again")
        assertEquals(503, BlossomRefused.codeIn(job.lastError), job.lastError)
        assertNull(ada.db.tutorialVideoDao().byKey(ada.pubkey, "", id)!!.blobHash)
        assertEquals(0, relay.events().size)

        // A 413 will not pass: FAILED at once, with its code, waiting for Retry.
        blossom.refuse = BlossomRefused.TOO_LARGE
        val before = blossom.uploads
        ada.flush()
        val failed = ada.videos.observeJobs(id).first().single()
        assertEquals(OutboxState.FAILED, failed.state)
        assertEquals(2, failed.attempts)
        assertEquals(BlossomRefused.TOO_LARGE, BlossomRefused.codeIn(failed.lastError))
        ada.flush()
        assertEquals(before, blossom.uploads, "nothing more is uploaded until the rider retries")
        blossom.refuse = null
        RoomOutboxStore(ada.db).let { store -> OutboxProcessor(store, activePubkey = { ada.pubkey }, signerReachable = { true }) { _, _ -> } }
            .retry(ada.videos.observeJobs(id).first().single().id)
        ada.flush()
        bo.receive()
        assertEquals(1, bo.videosFor().size, "and a retry after the server relents goes through")
    }

    // ---- what a receiver will not take ---------------------------------------------------

    private suspend fun shareRumor(
        id: String = "d-1",
        at: Long = NOW_MS / 1000,
        title: String = "t",
        hash: String = "ab".repeat(32),
    ) = TutorialVideo(
        id = id, title = title, sport = "skate", trick = "ollie", context = "flat",
        url = "https://blossom.example/$hash",
        key = ClipCrypto.ClipKey(blobHash = hash, keyHex = "cd".repeat(32)),
        durationSeconds = 30,
    ).toUnsigned(at)

    @Test
    fun `a receiver drops oneself, a non-friend, an unknown sport and a bad rumor`(): Unit = runBlocking {
        assertFalse(bo.videos.ingest(shareRumor(), bo.pubkey, bo.pubkey), "never from oneself")
        assertFalse(bo.videos.ingest(shareRumor(), KeyGen.randomSigner().pubkeyHex, bo.pubkey), "never from a stranger")
        val unknownSport = TutorialVideo(
            id = "d-2", title = "t", sport = "quidditch", trick = "ollie",
            url = "https://blossom.example/${"ab".repeat(32)}",
            key = ClipCrypto.ClipKey(blobHash = "ab".repeat(32), keyHex = "cd".repeat(32)), durationSeconds = 30,
        ).toUnsigned(NOW_MS / 1000)
        assertFalse(bo.videos.ingest(unknownSport, ada.pubkey, bo.pubkey))
        val noKey = shareRumor().copy(content = "")
        assertFalse(bo.videos.ingest(noKey, ada.pubkey, bo.pubkey))
        assertTrue(bo.videosFor().isEmpty())
    }

    @Test
    fun `a friend cannot overwrite or withdraw a row of the rider's own`(): Unit = runBlocking {
        val mine = bo.uploaded(shared = false, title = "mine")
        assertTrue(bo.videos.ingest(shareRumor(id = mine, title = "theirs"), ada.pubkey, bo.pubkey))

        val rows = bo.videosFor()
        assertEquals(2, rows.size)
        assertEquals("mine", rows.single { it.isOwn }.tutorial.title)
        assertEquals("theirs", rows.single { !it.isOwn }.tutorial.title)

        bo.videos.ingest(TutorialVideo.withdrawal(mine).toUnsigned(NOW_MS / 1000 + 1), ada.pubkey, bo.pubkey)
        assertEquals("mine", bo.videosFor().single().tutorial.title)
    }

    @Test
    fun `arrival order does not matter, a newer share wins and a withdrawal leaves a tombstone`(): Unit = runBlocking {
        val t0 = NOW_MS / 1000 - 1_000
        // The withdrawal first: the older share stays out.
        bo.videos.ingest(TutorialVideo.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey)
        assertFalse(bo.videos.ingest(shareRumor(at = t0), ada.pubkey, bo.pubkey))
        assertTrue(bo.videosFor().isEmpty())
        // A newer share brings it back; the old withdrawal turning up again does not take it.
        assertTrue(bo.videos.ingest(shareRumor(at = t0 + 20, title = "back"), ada.pubkey, bo.pubkey))
        assertFalse(bo.videos.ingest(TutorialVideo.withdrawal("d-1").toUnsigned(t0 + 10), ada.pubkey, bo.pubkey))
        assertEquals("back", bo.videosFor().single().tutorial.title)
        // An older share does not replace a newer one.
        assertFalse(bo.videos.ingest(shareRumor(at = t0 + 5, title = "stale"), ada.pubkey, bo.pubkey))
        assertEquals("back", bo.videosFor().single().tutorial.title)
    }

    @Test
    fun `a share that points at a different video drops the cached copy of the old one`(): Unit = runBlocking {
        val first = "ab".repeat(32)
        val second = "ef".repeat(32)
        val t0 = NOW_MS / 1000 - 1_000
        bo.videos.ingest(shareRumor(hash = first, at = t0), ada.pubkey, bo.pubkey)
        // A cached file sits where the first video's fetch would have left it, named by the address and the blob.
        val cacheKey = Digests.sha256("30596:${ada.pubkey}:d-1|$first".toByteArray()).toHex()
        File(bo.feedDir, "$cacheKey.mp4").writeText("old video")
        bo.videos.ingest(shareRumor(hash = first, at = t0 + 5, title = "same video, new title"), ada.pubkey, bo.pubkey)
        assertEquals(listOf("$cacheKey.mp4"), bo.cachedFiles(), "the same video keeps its cached copy")

        bo.videos.ingest(shareRumor(hash = second, at = t0 + 10), ada.pubkey, bo.pubkey)

        assertTrue(bo.cachedFiles().isEmpty())
    }

    @Test
    fun `a new video landing during a fetch never gets the old one's copy`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val t = NOW_MS / 1000 + 60
        blossom.duringDownload = {
            assertTrue(bo.videos.ingest(shareRumor(id = id, at = t, title = "v2", hash = "ef".repeat(32)), ada.pubkey, bo.pubkey))
        }

        assertFailsFetch(bo, ada.pubkey, id)

        assertEquals("v2", bo.videosFor().single().tutorial.title)
        assertNull(bo.videos.cachedFile(ada.pubkey, id), "the first video is not served for the second")
        assertTrue(bo.cachedFiles().isEmpty(), "and its copy is not left behind")
    }

    @Test
    fun `a decrypted copy is only ever found for the blob it came from`(): Unit = runBlocking {
        val id = ada.uploaded()
        ada.flush()
        bo.receive()
        val first = File(bo.videos.fetch(ada.pubkey, id).path)
        // The row moves to another video and the eviction never runs: the process died between the two.
        val dao = bo.db.tutorialVideoDao()
        dao.upsert(dao.byKey(bo.pubkey, ada.pubkey, id)!!.copy(blobHash = "ef".repeat(32), updatedAt = NOW_MS / 1000 + 60))

        assertTrue(first.isFile)
        assertNull(bo.videos.cachedFile(ada.pubkey, id), "the old video's copy is not the new one's")
    }

    @Test
    fun `one friend cannot flood the table`(): Unit = runBlocking {
        repeat(TutorialsRepository.MAX_RECEIVED_PER_FRIEND) { i ->
            assertTrue(bo.videos.ingest(shareRumor(id = "d-$i"), ada.pubkey, bo.pubkey), "$i")
        }
        assertFalse(bo.videos.ingest(shareRumor(id = "one-too-many"), ada.pubkey, bo.pubkey))
        assertTrue(bo.videos.ingest(shareRumor(id = "d-0", at = NOW_MS / 1000 + 5, title = "new"), ada.pubkey, bo.pubkey), "an update still goes through")
    }

    @Test
    fun `a far-future rumor is held to the clock, with a day's allowance`(): Unit = runBlocking {
        bo.videos.ingest(shareRumor(at = NOW_MS / 1000 + 90 * 86_400L), ada.pubkey, bo.pubkey)

        assertEquals(NOW_MS / 1000 + TutorialsRepository.MAX_CLOCK_SKEW_SECONDS, bo.db.tutorialVideoDao().byKey(bo.pubkey, ada.pubkey, "d-1")!!.updatedAt)
    }

    private companion object {
        const val NOW_MS = 1_760_000_000_000L

        /** Between the buffers of a fake upload that reports its bytes. */
        const val PROGRESS_GAP_MS = 25L
    }
}
