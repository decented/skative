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
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BlossomAuth
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.ClipOffer
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.TrainChapter
import dev.forgesworn.skative.protocol.TrainChapters
import dev.forgesworn.skative.protocol.TrainSegments
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.hexToBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlin.test.assertTrue

/**
 * A train offer sends the whole train (§42), end to end on the sending side.
 *
 * Ada films a run: her own ollie, then Bo's kickflip. The whole-train clip was
 * cut from the source starting at one second, so every time on the wire has to
 * be the clip's own, not the source's. The offer to Bo and a Friends publish of
 * the same train must share one upload.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class WholeTrainOfferTest {

    private val trainId = "train-1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })

    private val adaSigners = loggedInSigners()
    private val boSigners = loggedInSigners()
    private val bo get() = boSigners.requirePubkey().lowercase()

    private lateinit var db: SkativeDatabase

    private val trainBytes = ByteArray(6_000) { (it * 11).toByte() }

    /** A Blossom that keeps what it is given, and says what kind of thing each upload was. */
    private val blossom = object : BlossomClient() {
        val blobs = mutableMapOf<String, ByteArray>()
        val types = mutableListOf<String>()

        override suspend fun upload(file: File, mimeType: String, signer: Signer, server: String, reason: String, onProgress: (sent: Long, total: Long) -> Unit): BlobDescriptor {
            val hash = file.inputStream().use { BlossomAuth.sha256(it) }
            blobs[hash] = file.readBytes()
            types += mimeType
            return BlobDescriptor(url = "https://blossom.example/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }
    }

    private val expectedChapters = listOf(
        TrainChapter(0, 4_000, "Ada", "ollie"),
        TrainChapter(4_000, 8_000, "Bo", "kickflip"),
    )

    @Before
    fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun close() {
        db.close()
        scope.cancel()
    }

    private fun publisher(): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = adaSigners,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("whole-train-test"),
            ownName = { "Ada" },
        )
    }

    private fun clip(id: String, file: File, start: Long, end: Long, sha: String) = ClipEntity(
        id = id,
        sourceVideoId = "source-1",
        trimStartMs = start,
        trimEndMs = end,
        filePath = file.absolutePath,
        thumbnailPath = file.absolutePath,
        stickerFrameMs = 0,
        stickerCropX = 0f,
        stickerCropY = 0f,
        stickerCropSize = 1f,
        sha256 = sha,
        createdAt = 1,
    )

    private fun segment(id: String, start: Long, end: Long, rider: String?, trick: String, state: String, clipId: String?) =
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
            clipId = clipId,
        )

    private suspend fun seed(wholeClip: Boolean = true) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val trainFile = File(context.cacheDir, "whole-train.mp4").apply { parentFile?.mkdirs(); writeBytes(trainBytes) }
        val boFile = File(context.cacheDir, "bo-segment.mp4").apply { writeBytes(ByteArray(900) { 1 }) }
        MediaStorage(context).stickerFile("clip-bo").apply { parentFile?.mkdirs(); writeBytes(ByteArray(64) { 2 }) }
        MediaStorage(context).stickerFile("clip-train").apply { writeBytes(ByteArray(64) { 3 }) }
        db.sourceVideoDao().upsert(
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
        // Cut from the source at 1 s: the source's 1000..9000 is the clip's 0..8000.
        db.clipDao().upsert(clip("clip-train", trainFile, 1_000, 9_000, "b".repeat(64)))
        db.clipDao().upsert(clip("clip-bo", boFile, 5_000, 9_000, "e".repeat(64)))
        db.trainDao().insert(
            TrainEntity(
                id = trainId,
                sourceVideoId = "source-1",
                sport = "skate",
                spotId = null,
                contextId = "flat",
                sessionId = "session-1",
                createdAt = 1_700_000_000,
                clipId = "clip-train".takeIf { wholeClip },
            ),
        )
        db.trainSegmentDao().upsert(segment("segment-1", 1_000, 5_000, null, "ollie", "OWN", null))
        db.trainSegmentDao().upsert(segment("segment-2", 5_000, 9_000, bo, "kickflip", "OFFERED", "clip-bo"))
        db.friendDao().upsert(
            FriendEntity(pubkey = bo, name = "Bo", nip05 = null, addedAt = 1, source = "QR", sharedSecret = null, localName = "Bobby"),
        )
    }

    private suspend fun drain(publisher: Publisher) {
        OutboxProcessor(
            RoomOutboxStore(db),
            activePubkey = { adaSigners.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }.runPending()
    }

    /** Every rumor on the relay that Bo can open. */
    private suspend fun bosRumors(): List<UnsignedEvent> = relay.events()
        .filter { it.kind == SkativeKinds.GIFT_WRAP }
        .mapNotNull { Nip59.unwrapOrNull(it, boSigners.requireSigner())?.first }

    private suspend fun offerThenPublish(offerFirst: Boolean): Pair<ClipOffer, UnsignedEvent> {
        seed()
        val publisher = publisher()
        pool.awaitReady()
        suspend fun offer() {
            publisher.offerClip("segment-2", "offer-1", bo, "Kickflip", null)
            drain(publisher)
        }
        suspend fun share() {
            publisher.publishTrain(trainId, Visibility.FRIENDS)
            drain(publisher)
        }
        if (offerFirst) { offer(); share() } else { share(); offer() }
        val rumors = bosRumors()
        val offer = rumors.mapNotNull { ClipOffer.parse(it) }.single()
        val video = rumors.single { it.kind == Nip71Video.KIND_NORMAL || it.kind == Nip71Video.KIND_SHORT }
        return offer to video
    }

    private fun assertOneUpload(offer: ClipOffer, video: UnsignedEvent) {
        assertEquals(1, blossom.types.count { it == "video/mp4" }, "the train went up once, for the offer and the publish")
        val train = runBlocking { requireNotNull(db.trainDao().byId(trainId)).train }
        assertEquals(train.blobHash, offer.blobHash, "the offer is the train's own blob")
        assertEquals(train.blobHash, Nip71Video.parse(video)!!.variants.single().sha256)
        // And it is the whole train, which the offer's own key opens.
        val blob = requireNotNull(blossom.blobs[offer.blobHash])
        assertContentEquals(trainBytes, ClipCrypto.decrypt(blob, offer.clipKey.keyHex.hexToBytes()))
    }

    @Test
    fun `an offer carries the whole train, the rider's range and every rider's chapter`() = runBlocking {
        val (offer, video) = offerThenPublish(offerFirst = true)

        assertEquals(TrainSegments.Span(4_000, 8_000), offer.segment, "the rider's part, in the clip's own time")
        assertEquals(expectedChapters, offer.chapters, "wire names -- Bo, not the local rename Bobby, and no keys")
        assertEquals(expectedChapters, TrainChapters.parse(video.tags), "the Friends train says the same")
        assertTrue(offer.isWholeTrain)
        assertOneUpload(offer, video)
    }

    @Test
    fun `Bo's phone stores the offer's chapters and his range in the whole train`() = runBlocking {
        offerThenPublish(offerFirst = true)
        val boDb = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), SkativeDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val ada = adaSigners.requirePubkey().lowercase()
            boDb.friendDao().upsert(FriendEntity(pubkey = ada, name = "Ada", nip05 = null, addedAt = 1, source = "QR", sharedSecret = null))
            val feed = FeedSync(
                db = boDb,
                friends = FriendsRepository(boDb, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
                signers = boSigners,
                pool = RelayPool(scope = scope, initialRelays = listOf("wss://nowhere.example"), transportFactory = { dev.forgesworn.skative.net.DeadTransport() }),
            )
            relay.events().filter { it.kind == SkativeKinds.GIFT_WRAP }.forEach { feed.receiveGiftWrap(it) }

            val row = requireNotNull(boDb.clipOfferDao().byId("offer-1"))
            assertEquals(4_000, row.startMs)
            assertEquals(8_000, row.endMs)
            assertEquals(expectedChapters, TrainChapters.decode(row.chapters))
            assertEquals(4_000L, AcceptedRange.of(row).fileStartMs, "accepting it will open at his part")
        } finally {
            boDb.close()
        }
    }

    @Test
    fun `a Friends publish first, then the offer, is still one upload`() = runBlocking {
        val (offer, video) = offerThenPublish(offerFirst = false)
        assertOneUpload(offer, video)
    }

    @Test
    fun `a train with no whole clip still offers the segment on its own`() = runBlocking {
        seed(wholeClip = false)
        val publisher = publisher()
        pool.awaitReady()
        publisher.offerClip("segment-2", "offer-1", bo, "Kickflip", null)
        drain(publisher)

        val offer = bosRumors().mapNotNull { ClipOffer.parse(it) }.single()
        assertTrue(offer.chapters.isEmpty(), "the pre-§42 shape")
        assertEquals(TrainSegments.Span(5_000, 9_000), offer.segment)
    }
}
