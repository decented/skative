package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SourceVideoEntity
import dev.forgesworn.skative.data.db.TrainEntity
import dev.forgesworn.skative.data.db.TrainSegmentEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlobDescriptor
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.hexToBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A Friends train, from the filmer's outbox to the friend's feed (§15, §35 item 2).
 *
 * The finding: `Publisher.publishTrainClip` gift-wraps a NIP-71 video rumor to
 * every friend, and `FeedSync.onGiftWrap` had no branch for kinds 21 and 22 --
 * so every wrap was opened, recognised as nothing, and dropped. A shipped
 * feature reached nobody's screen.
 *
 * Nothing here is built by hand. Ada's real publisher encrypts, uploads (to a
 * Blossom that keeps the bytes) and seals one wrap per recipient onto a fake
 * relay; Bo's real [FeedSync] opens whatever the relay holds through the same
 * door a subscription uses. The only thing this proves nothing about is
 * whether a real relay would carry the wraps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FriendsTrainDeliveryTest {

    private val trainId = "train-1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val adaPool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })

    private val adaSigners = loggedInSigners()
    private val boSigners = loggedInSigners()
    private val ada get() = adaSigners.requirePubkey().lowercase()
    private val bo get() = boSigners.requirePubkey().lowercase()

    /** A third rider in the run, and one of Ada's friends. */
    private val cass = KeyGen.randomSigner().pubkeyHex.lowercase()

    private lateinit var adaDb: SkativeDatabase
    private lateinit var boDb: SkativeDatabase

    /** A Blossom that keeps what it is given, so the key can be tried on it. */
    private val blossom = object : BlossomClient() {
        val blobs = mutableMapOf<String, ByteArray>()

        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): BlobDescriptor {
            val hash = file.inputStream().use { BlossomAuth.sha256(it) }
            blobs[hash] = file.readBytes()
            return BlobDescriptor(url = "https://blossom.example/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }
    }

    private val clipBytes = ByteArray(4096) { (it * 7).toByte() }
    private val stickerBytes = ByteArray(512) { (it * 3).toByte() }

    @Before
    fun open() {
        adaDb = inMemory()
        boDb = inMemory()
    }

    @After
    fun close() {
        adaDb.close()
        boDb.close()
        scope.cancel()
    }

    private fun inMemory(): SkativeDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SkativeDatabase::class.java,
    ).allowMainThreadQueries().build()

    private fun friend(pubkey: String, name: String) = FriendEntity(
        pubkey = pubkey,
        name = name,
        nip05 = null,
        addedAt = 1,
        source = "QR",
        sharedSecret = null,
    )

    private fun adaPublisher(): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = adaDb,
            scrapbook = ScrapbookRepository(adaDb),
            friends = FriendsRepository(adaDb, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = adaSigners,
            pool = adaPool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("friends-train-test"),
            ownName = { "Ada" },
        )
    }

    /** A receiving side whose relay never connects: wraps are handed to it directly. */
    private fun feedSync(db: SkativeDatabase, signers: SignerProvider) = FeedSync(
        db = db,
        friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
        signers = signers,
        pool = RelayPool(scope = scope, initialRelays = listOf("wss://nowhere.example"), transportFactory = { DeadTransport() }),
    )

    /** Ada's run: her own ollie, then Cass's kickflip, both at the Friends tier. */
    private suspend fun seedAdasTrain() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val clipFile = File(context.cacheDir, "friends-train-clip.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(clipBytes)
        }
        MediaStorage(context).stickerFile("clip-1").apply {
            parentFile?.mkdirs()
            writeBytes(stickerBytes)
        }
        adaDb.sourceVideoDao().upsert(
            SourceVideoEntity(
                id = "source-1",
                sha256 = "a".repeat(64),
                capturedAt = 1_700_000_000,
                durationMs = 12_000,
                width = 1080,
                height = 1920,
                deviceMake = null,
                deviceModel = null,
                contentUri = "content://media/external/video/media/1",
                origin = "IMPORTED",
            ),
        )
        adaDb.clipDao().upsert(
            ClipEntity(
                id = "clip-1",
                sourceVideoId = "source-1",
                trimStartMs = 0,
                trimEndMs = 8_000,
                filePath = clipFile.absolutePath,
                thumbnailPath = clipFile.absolutePath,
                stickerFrameMs = 0,
                stickerCropX = 0f,
                stickerCropY = 0f,
                stickerCropSize = 1f,
                sha256 = "b".repeat(64),
                createdAt = 1,
            ),
        )
        adaDb.trainDao().insert(
            TrainEntity(
                id = trainId,
                sourceVideoId = "source-1",
                sport = "skate",
                spotId = null,
                contextId = "flat",
                sessionId = "session-1",
                createdAt = 1_700_000_000,
                clipId = "clip-1",
            ),
        )
        adaDb.trainSegmentDao().upsert(segment("segment-1", 0, 4_000, rider = null, trick = "ollie", state = "OWN"))
        adaDb.trainSegmentDao().upsert(segment("segment-2", 4_000, 8_000, rider = cass, trick = "kickflip", state = "ACCEPTED"))
        adaDb.friendDao().upsert(friend(bo, "Bo"))
        adaDb.friendDao().upsert(friend(cass, "Cass"))
    }

    private fun segment(id: String, start: Long, end: Long, rider: String?, trick: String, state: String) =
        TrainSegmentEntity(
            id = id,
            trainId = trainId,
            startMs = start,
            endMs = end,
            riderPubkey = rider,
            trickId = trick,
            contextId = "flat",
            modifierIds = "",
            outcome = "LANDED",
            state = state,
        )

    /** Ada shares the train with her friends, and the outbox runs dry. */
    private suspend fun adaPublishesToFriends(): List<NostrEvent> {
        seedAdasTrain()
        val publisher = adaPublisher()
        adaPool.awaitReady()
        publisher.publishTrain(trainId, Visibility.FRIENDS)
        OutboxProcessor(
            RoomOutboxStore(adaDb),
            activePubkey = { adaSigners.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }.runPending()
        val wraps = relay.events().filter { it.kind == SkativeKinds.GIFT_WRAP }
        assertTrue(wraps.size >= 3, "one wrap each to Bo, Cass and Ada herself; got ${wraps.size}")
        return wraps
    }

    @Test
    fun `a Friends train reaches the friend's feed with every rider named`() = runBlocking {
        val wraps = adaPublishesToFriends()
        boDb.friendDao().upsert(friend(ada, "Ada"))
        val bosFeed = feedSync(boDb, boSigners)

        // Every wrap on the relay, as a subscription would hand them over:
        // the ones sealed to somebody else simply do not open.
        wraps.forEach { bosFeed.receiveGiftWrap(it) }

        val train = bosFeed.observeFeed().first().single()
        assertTrue(train.isTrain)
        assertEquals(ada, train.authorPubkey)
        assertEquals("Ada · ollie, Cass · kickflip", train.title, "both riders credited, the filmer by name")
        assertEquals(
            listOf(
                dev.forgesworn.skative.protocol.TrainChapter(0, 4_000, "Ada", "ollie"),
                dev.forgesworn.skative.protocol.TrainChapter(4_000, 8_000, "Cass", "kickflip"),
            ),
            train.chapters,
            "§42: who is on screen when, stored with the train",
        )

        // The key that arrived opens the blob that went up, and the blob is the run.
        val sent = requireNotNull(adaDb.trainDao().byId(trainId)).train
        assertEquals(sent.blobHash, train.clipHash)
        assertEquals(sent.contentKeyHex, train.contentKeyHex)
        val blob = requireNotNull(blossom.blobs[train.clipHash])
        val key = requireNotNull(train.contentKeyHex).hexToBytes()
        assertContentEquals(clipBytes, ClipCrypto.decrypt(blob, key))

        // The sticker came too, encrypted under the same key, and it opens.
        val stickerUrl = requireNotNull(train.imageUrl) { "the sticker came too" }
        val sticker = requireNotNull(blossom.blobs[stickerUrl.substringAfterLast('/')])
        assertContentEquals(stickerBytes, ClipCrypto.decrypt(sticker, key))

        // And the player can find it by the address the feed gave it.
        assertEquals(train, bosFeed.observeClaim(train.address).first())
    }

    @Test
    fun `the same train delivered by every relay is one card`() = runBlocking {
        val wraps = adaPublishesToFriends()
        boDb.friendDao().upsert(friend(ada, "Ada"))
        val bosFeed = feedSync(boDb, boSigners)

        repeat(3) { wraps.forEach { bosFeed.receiveGiftWrap(it) } }

        assertEquals(1, bosFeed.observeFeed().first().size)
    }

    /**
     * A slow relay handing over an older copy of the same run must not put
     * back what the filmer has since changed; a newer copy does replace it.
     */
    @Test
    fun `an older re-delivery does not overwrite a newer train`() = runBlocking {
        val wraps = adaPublishesToFriends()
        boDb.friendDao().upsert(friend(ada, "Ada"))
        val bosFeed = feedSync(boDb, boSigners)
        wraps.forEach { bosFeed.receiveGiftWrap(it) }
        val delivered = bosFeed.observeFeed().first().single()

        // The rumor Bo actually opened, re-sealed by Ada with another title
        // and another date, exactly as a later or earlier publish would be.
        val rumor = wraps.firstNotNullOf { Nip59.unwrapOrNull(it, boSigners.requireSigner()) }.first
        suspend fun resend(title: String, createdAt: Long) {
            val tags = rumor.tags.map { if (it.firstOrNull() == "title") listOf("title", title) else it }
            val wrap = Nip59.wrap(rumor.copy(tags = tags, createdAt = createdAt), adaSigners.requireSigner(), bo)
            bosFeed.receiveGiftWrap(wrap)
        }

        resend("An older title", rumor.createdAt - 100)
        assertEquals(delivered.title, bosFeed.observeFeed().first().single().title, "the older copy is ignored")

        resend("A newer title", rumor.createdAt + 100)
        assertEquals("A newer title", bosFeed.observeFeed().first().single().title, "the newer copy wins")
    }

    @Test
    fun `a train from somebody who is not a friend is not shown`() = runBlocking {
        val wraps = adaPublishesToFriends()
        val bosFeed = feedSync(boDb, boSigners)

        wraps.forEach { bosFeed.receiveGiftWrap(it) }

        assertTrue(bosFeed.observeFeed().first().isEmpty())
        val blobHash = requireNotNull(adaDb.trainDao().byId(trainId)?.train?.blobHash)
        assertNull(boDb.remoteTrainDao().byId("$ada:$blobHash"), "not even stored")
    }

    @Test
    fun `the filmer's own copy is kept but stays out of her own feed`() = runBlocking {
        val wraps = adaPublishesToFriends()
        val adasFeed = feedSync(adaDb, adaSigners)

        wraps.forEach { adasFeed.receiveGiftWrap(it) }

        val blobHash = requireNotNull(adaDb.trainDao().byId(trainId)?.train?.blobHash)
        assertNotNull(adaDb.remoteTrainDao().byId("$ada:$blobHash"), "the key survives for a second device")
        assertTrue(adasFeed.observeFeed().first().none { it.isTrain }, "§33: her own run is not in her Friends feed")
    }

    /**
     * Review 0.5.2, M9: taking the train back reaches everyone it went to, as
     * recorded at the share -- Cass, dropped from Kin since, already holds it
     * -- and needs no contact list to do it.
     */
    @Test
    fun `withdrawing a Friends train reaches everyone it went to, a friend dropped since included`() = runBlocking {
        adaPublishesToFriends()
        assertEquals(setOf(bo, cass), UnpublishPlan.recipients(adaDb.trainDao().byId(trainId)?.train?.sharedWith).toSet())
        adaDb.friendDao().upsert(friend(cass, "Cass").copy(removedAt = 2))
        val before = relay.events().size
        val publisher = adaPublisher()
        publisher.publishTrain(trainId, Visibility.PRIVATE)
        OutboxProcessor(
            RoomOutboxStore(adaDb),
            activePubkey = { adaSigners.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }.runPending()

        val told = relay.events().drop(before).filter { it.kind == SkativeKinds.GIFT_WRAP }
            .flatMap { it.tags }.filter { it[0] == "p" }.map { it[1].lowercase() }.toSet()
        assertEquals(setOf(bo, cass, ada), told)
        assertNull(adaDb.trainDao().byId(trainId)?.train?.sharedWith)
    }
}
