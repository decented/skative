package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.RoomTest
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
import dev.forgesworn.skative.protocol.KeyGen
import dev.forgesworn.skative.protocol.Signer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What "Private" does to a train that has already gone out (§9, §14, §15).
 *
 * Before this, nothing. `publishTrainClip` answered `Visibility.PRIVATE` with
 * `progress(100); return`, there was no unpublish job of any kind, the clear
 * blobs were never even written down, and the train view went on saying
 * Public while the app told the rider "Kept to this phone." A train is several
 * people's riding, so it is the last thing that should be harder to take back
 * than one rider's clip.
 *
 * Room-backed, and so not in `TrainsTest`, which is pure and is about what the
 * timeline editor refuses.
 */
class TrainPublishTest : RoomTest() {

    private val trainId = "train-1"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val relay = FakeRelayServer("wss://relay.example")

    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf(relay.url),
        transportFactory = { relay.newTransport() },
    )

    /** A Blossom that stores nothing and remembers everything it was asked. */
    private val blossom = object : BlossomClient() {
        val uploaded = mutableListOf<String>()
        val deleted = mutableListOf<Pair<String, String>>()

        /** Runs in the middle of every upload: where a tap during one lands. */
        var duringUpload: suspend () -> Unit = {}

        /** The host the server answers urls on, where that is not where it takes uploads (a CDN). */
        var answerHost: String? = null

        override suspend fun upload(
            file: File,
            mimeType: String,
            signer: Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): BlobDescriptor {
            duringUpload()
            val hash = file.inputStream().use { BlossomAuth.sha256(it) }
            uploaded += hash
            return BlobDescriptor(url = "${answerHost ?: server}/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }

        override suspend fun delete(sha256: String, server: String, signer: Signer, reason: String) {
            deleted += sha256 to server
        }
    }

    private val signers = loggedInSigners()

    private fun publisher(
        publicPolicy: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true),
    ): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("train-publish-test"),
            publicSharing = publicPolicy,
        )
    }

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private suspend fun seedTrain() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val clipFile = File(context.cacheDir, "train-clip.mp4").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { it.toByte() })
        }
        // The sticker lives where MediaStorage looks for it, so the Public
        // branch uploads two blobs and the withdrawal has two to take down.
        MediaStorage(context).stickerFile("clip-1").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(512) { (it * 3).toByte() })
        }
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
        db.clipDao().upsert(
            ClipEntity(
                id = "clip-1",
                sourceVideoId = "source-1",
                trimStartMs = 0,
                trimEndMs = 4_000,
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
        db.trainDao().insert(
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
        db.trainSegmentDao().upsert(
            TrainSegmentEntity(
                id = "segment-1",
                trainId = trainId,
                startMs = 0,
                endMs = 4_000,
                riderPubkey = null,
                trickId = "ollie",
                contextId = "flat",
                modifierIds = "",
                outcome = "LANDED",
                state = "OWN",
            ),
        )
    }

    /** A friend with a real secp256k1 key, so a gift wrap can actually be sealed to them. */
    private suspend fun addFriend() {
        db.friendDao().upsert(
            FriendEntity(
                pubkey = KeyGen.randomSigner().pubkeyHex,
                name = "Ada",
                nip05 = null,
                addedAt = 1,
                source = "QR",
                sharedSecret = null,
            ),
        )
    }

    /** Works the queue until it is empty, as the outbox service would. */
    private suspend fun drain(publisher: Publisher) {
        OutboxProcessor(
            RoomOutboxStore(db),
            activePubkey = { signers.activePubkey.value },
            signerReachable = { true },
        ) { job, progress -> publisher.run(job, progress) }.runPending()
    }

    /**
     * The finding, end to end: a Public train, then Private, and the video and
     * the bytes both have to go.
     */
    @Test
    fun `Private on a published train withdraws the video and drops the blobs`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        pool.awaitReady()

        publisher.publishTrain(trainId, Visibility.PUBLIC)
        drain(publisher)
        val video = relay.events().single { it.kind != 5 }
        assertEquals(
            video.id,
            db.trainDao().byId(trainId)?.train?.videoEventId,
            "the video's id is the only handle a withdrawal has",
        )
        assertEquals(2, blossom.uploaded.size, "the clip and its sticker went up in the clear")

        publisher.publishTrain(trainId, Visibility.PRIVATE)
        assertEquals(
            Visibility.PRIVATE.name,
            db.trainDao().byId(trainId)?.train?.visibility,
            "the tier is written on the tap, not when the relays answer",
        )
        drain(publisher)

        val deletion = relay.events().single { it.kind == 5 }
        assertTrue(
            deletion.tags.any { it.firstOrNull() == "e" && it.getOrNull(1) == video.id },
            "the kind 5 names the video, since a NIP-71 video has no addressable coordinate",
        )
        assertEquals(
            blossom.uploaded.toSet(),
            blossom.deleted.map { it.first }.toSet(),
            "every blob that went up in the clear comes back down",
        )
        assertNull(db.trainDao().byId(trainId)?.train?.videoEventId, "nothing left claiming it is up")
    }

    /**
     * Review 0.5.2, M7: a Public train's video is named on the row before it
     * is sent, and the retry after a lost OK sends that same event.
     */
    @Test
    fun `a Public train whose OK was lost sends the same signed video again`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        pool.awaitReady()
        val sent = mutableListOf<String>()
        var lose = true
        relay.rejectIf = { event -> if (event.kind != 5) { sent += event.id; if (lose) "lost" else null } else null }
        val job = requireNotNull(publisher.publishTrain(trainId, Visibility.PUBLIC))

        assertTrue(runCatching { publisher.run(db.outboxDao().byId(job)!!.toJob()) {} }.isFailure)
        val pending = db.trainDao().byId(trainId)!!.train
        assertEquals(sent.single(), pending.videoEventId, "named before any relay answered")
        assertTrue(pending.videoEventJson != null)
        assertNull(pending.publishedAt)

        lose = false
        publisher.run(db.outboxDao().byId(job)!!.toJob()) {}
        assertEquals(listOf(sent[0], sent[0]), sent, "the same signed video, not a second one")
        val published = db.trainDao().byId(trainId)!!.train
        assertEquals(sent[0], published.videoEventId)
        assertNull(published.videoEventJson)
        assertTrue(published.publishedAt != null)
        assertTrue(db.outboxDao().runnable().none { UnpublishPlan.isRetiredVideo(it.payload) })
    }

    /** Review 0.5.2, M8: the train's blobs are deleted where they were uploaded, not at the url's host. */
    @Test
    fun `Private deletes a train's blobs from the server they were uploaded to`() = runBlocking {
        seedTrain()
        blossom.answerHost = "https://cdn.example"
        val publisher = publisher()
        pool.awaitReady()
        val context = ApplicationProvider.getApplicationContext<Application>()
        val uploadServer = NetworkSettings(context).blossomServer.first()

        publisher.publishTrain(trainId, Visibility.PUBLIC)
        drain(publisher)
        publisher.publishTrain(trainId, Visibility.PRIVATE)
        drain(publisher)

        assertEquals(2, blossom.deleted.size)
        assertEquals(setOf(uploadServer), blossom.deleted.map { it.second }.toSet())
    }

    /** Nothing published, nothing to withdraw: no kind 5 and no delete. */
    @Test
    fun `Private on a train that never went out asks the relays for nothing`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        pool.awaitReady()

        assertNull(publisher.publishTrain(trainId, Visibility.PRIVATE))
        drain(publisher)

        assertTrue(relay.events().isEmpty())
        assertTrue(blossom.deleted.isEmpty())
    }

    /**
     * Re-sharing a Public train to Friends used to blank `videoEventId`, so
     * even once a withdrawal existed there was nothing left to name in the `e`
     * tag. The withdrawal is queued *before* the Friends publish, exactly as a
     * claim's is, and the publish that follows must not blank what it does not
     * know about.
     */
    @Test
    fun `Public then Friends keeps the video's handle until a relay has taken the withdrawal`() = runBlocking {
        seedTrain()
        addFriend()
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        drain(publisher)
        val videoId = db.trainDao().byId(trainId)?.train?.videoEventId
        assertTrue(videoId != null)

        publisher.publishTrain(trainId, Visibility.FRIENDS)
        val queued = db.outboxDao().runnable().map { it.toJob().type }
        assertEquals(
            listOf(OutboxJobType.UNPUBLISH_TRAIN, OutboxJobType.PUBLISH_TRAIN),
            queued,
            "the wider audience loses what it was given before the narrower one is served",
        )
        // The withdrawal's payload captured the id, so the Friends publish that
        // follows cannot strand it whatever it writes to the row.
        val payload = db.outboxDao().runnable().first().payload
        assertTrue(payload.contains(videoId!!), "the video's id, captured while the row still said it")

        drain(publisher)
        assertEquals(
            Visibility.FRIENDS.name,
            db.trainDao().byId(trainId)?.train?.visibility,
        )
        assertTrue(
            relay.events().any { event -> event.kind == 5 && event.tags.any { it.getOrNull(1) == videoId } },
            "the public video really was asked for back",
        )
    }

    /**
     * The row's own half of the same finding: `TrainDao.setPublication` writes
     * `videoEventId` unconditionally, and the Friends branch called it with
     * three arguments -- so a Friends publish that ran before its withdrawal
     * (the withdrawal is retried; the publish behind it is not held back)
     * nulled the only record of the video's id.
     */
    @Test
    fun `a Friends publish does not blank the video id it knows nothing about`() = runBlocking {
        seedTrain()
        addFriend()
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        drain(publisher)
        val videoId = db.trainDao().byId(trainId)?.train?.videoEventId
        assertTrue(videoId != null)

        // The Friends publish on its own, with no withdrawal in front of it.
        db.trainDao().setVisibility(trainId, Visibility.FRIENDS.name)
        publisher.run(
            OutboxJob(
                id = "friends-publish",
                type = OutboxJobType.PUBLISH_TRAIN,
                claimId = null,
                payload = """{"trainId":"$trainId","visibility":"FRIENDS"}""",
                state = OutboxState.PENDING,
                attempts = 0,
                lastError = null,
                progress = 0,
                createdAt = 1,
                updatedAt = 1,
            ),
        ) {}

        assertEquals(
            videoId,
            db.trainDao().byId(trainId)?.train?.videoEventId,
            "the video is still up, so the handle that could take it down has to survive",
        )
    }

    private suspend fun publishJob(): OutboxJob =
        db.outboxDao().runnable().map { it.toJob() }.single { it.type == OutboxJobType.PUBLISH_TRAIN }

    /** Review D P1-1: a guardian who narrows the stage after the tap stops the queued train. */
    @Test
    fun `a Public train job re-checks the gate when it runs`() = runBlocking {
        seedTrain()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val publisher = publisher(policy)
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        policy.value = false

        publisher.run(publishJob()) {}

        assertTrue(blossom.uploaded.isEmpty(), "nothing went up in the clear")
        assertTrue(relay.events().isEmpty())
    }

    @Test
    fun `a gate closed during the upload takes the clear blobs back down and signs nothing`() = runBlocking {
        seedTrain()
        val policy = kotlinx.coroutines.flow.MutableStateFlow(true)
        val publisher = publisher(policy)
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        blossom.duringUpload = { policy.value = false }

        publisher.run(publishJob()) {}

        assertEquals(2, blossom.uploaded.size)
        assertEquals(blossom.uploaded.toSet(), blossom.deleted.map { it.first }.toSet())
        assertTrue(relay.events().isEmpty())
        assertNull(db.trainDao().byId(trainId)?.train?.videoEventId)
    }

    /** Review A P3-4: a Delete during the upload sends nothing, and a waiting publish goes with the train. */
    @Test
    fun `a train deleted during its upload publishes nothing`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        val job = publishJob()
        blossom.duringUpload = { publisher.deleteTrain(trainId) }

        publisher.run(job) {}

        assertTrue(relay.events().isEmpty())
        assertEquals(blossom.uploaded.toSet(), blossom.deleted.map { it.first }.toSet())
    }

    @Test
    fun `deleting a train drops its waiting publish`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        publisher.publishTrain(trainId, Visibility.PUBLIC)

        publisher.deleteTrain(trainId)

        assertTrue(db.outboxDao().runnable().none { it.toJob().type == OutboxJobType.PUBLISH_TRAIN })
    }

    @Test
    fun `a train moved to Private while it waited is not published`() = runBlocking {
        seedTrain()
        val publisher = publisher()
        pool.awaitReady()
        publisher.publishTrain(trainId, Visibility.PUBLIC)
        val stale = publishJob()
        db.trainDao().setVisibility(trainId, Visibility.PRIVATE.name)

        publisher.run(stale) {}

        assertTrue(blossom.uploaded.isEmpty())
        assertTrue(relay.events().isEmpty())
    }
}
