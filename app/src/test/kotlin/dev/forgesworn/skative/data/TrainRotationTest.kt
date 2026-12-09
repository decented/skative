package dev.forgesworn.skative.data

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.ClipRotation
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.Connectivity
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.OutboxProcessor
import dev.forgesworn.skative.social.OutboxService
import dev.forgesworn.skative.social.Publisher
import dev.forgesworn.skative.social.RoomOutboxStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A filmer's train has a rotate control (decisions-v0.2 §25g).
 *
 * Before this, a run filmed on a phone that guessed its orientation wrong
 * produced sideways segments for every rider in the train, with no way to fix
 * any of them -- only the single-clip flow had a rotate button. The fix is one
 * control on the add-train flow, applied to every segment at save the way the
 * single-clip flow applies its own -- a filmer's own segments and a friend's
 * offered one alike, since [TrainSaver] cuts each down a separate path
 * ([TrainSaver.saveOwnSegment], [TrainSaver.offerSegment]) that both call
 * [TrainSaver.writeClip] on their own. [TrainSaver.save] cannot be watched
 * doing that through [dev.forgesworn.skative.media.ClipTrimmer] directly --
 * Media3 Transformer needs a real device to export anything -- so this
 * substitutes a recording fake for [TrainSaver]'s trim seam and watches what
 * every one of its calls, the whole-train clip's included, was asked for.
 */
class TrainRotationTest : RoomTest() {

    private val trainId = "train-1"
    private val sourceUri: Uri = Uri.fromFile(File("/videos/run.mp4"))
    private val friendPubkey = "b".repeat(64)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf(relay.url),
        transportFactory = { relay.newTransport() },
    )

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    private fun context() = ApplicationProvider.getApplicationContext<Application>()

    /** What one call to the trim seam was asked to do. */
    private data class TrimCall(val startMs: Long, val endMs: Long, val rotationDegrees: Int)

    /** Records every call, and writes a placeholder file so the caller has something to hash. */
    private inner class RecordingTrim(private val failOn: Long? = null) {
        val calls = mutableListOf<TrimCall>()

        val trim: suspend (
            sourceUri: Uri,
            startMs: Long,
            endMs: Long,
            output: File,
            sourceWidth: Int,
            sourceHeight: Int,
            rotationDegrees: Int,
            onProgress: (Float) -> Unit,
        ) -> File = { _, startMs, endMs, output, _, _, rotationDegrees, onProgress ->
            calls += TrimCall(startMs, endMs, rotationDegrees)
            if (startMs == failOn) error("the encoder gave up")
            output.parentFile?.mkdirs()
            output.writeBytes(ByteArray(16) { it.toByte() })
            onProgress(1f)
            output
        }
    }

    private fun saver(trim: RecordingTrim): TrainSaver {
        val context = context()
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        return TrainSaver(
            context = context,
            trains = TrainsRepository(db),
            scrapbook = ScrapbookRepository(db),
            catalogue = CatalogueRepository(context.assets),
            media = MediaStorage(context),
            db = db,
            publisher = Publisher(
                db = db,
                scrapbook = ScrapbookRepository(db),
                friends = FriendsRepository(db, identity),
                signers = loggedInSigners(identity),
                pool = pool,
                blossom = BlossomClient(),
                media = MediaStorage(context),
                settings = NetworkSettings(context),
                cacheDir = context.cacheDir.resolve("train-rotation-test"),
            ),
            outbox = OutboxService(
                scope = scope,
                processor = OutboxProcessor(
                    RoomOutboxStore(db),
                    activePubkey = { null },
                    signerReachable = { false },
                ) { _, _ -> },
                online = Connectivity(context).online,
                activePubkey = kotlinx.coroutines.flow.MutableStateFlow(null),
                signerReachable = kotlinx.coroutines.flow.MutableStateFlow(false),
                waitingCount = { kotlinx.coroutines.flow.flowOf(0) },
            ),
            trim = trim.trim,
            // A decoder is a device's: without these a cut ends at its sticker.
            writeStickers = { _, _, _, thumbnail, sticker ->
                thumbnail.parentFile?.mkdirs()
                thumbnail.writeBytes(byteArrayOf(1))
                sticker.writeBytes(byteArrayOf(2))
            },
            measure = { 1920 to 1080 },
        )
    }

    /**
     * Two own segments, one offered to a friend, and a source wide enough
     * that the train clip is cut too.
     *
     * The offered segment matters on its own: [TrainSaver.offerSegment]
     * (TrainSaver.kt) is a separate code path from [TrainSaver.saveOwnSegment]
     * with its own call to [TrainSaver.writeClip] -- a fix that only threaded
     * `rotationDegrees` through the own-segment path would turn a filmer's
     * own segments and leave a friend's sideways.
     */
    private suspend fun seedTrain(rotation: Int? = null): SourceVideo {
        val source = SourceVideo(
            id = "source-1",
            sha256 = UUID.randomUUID().toString().replace("-", "").repeat(2).take(64),
            durationMs = 6_000,
            width = 1920,
            height = 1080,
        )
        val train = Train(
            id = trainId,
            sourceVideoId = source.id,
            sport = Sport.SKATE,
            contextId = "flat",
            sessionId = "session-1",
            createdAt = 1_700_000_000_000,
            rotation = rotation,
        )
        val segments = listOf(
            TrainSegment(
                id = "segment-1",
                trainId = trainId,
                startMs = 0,
                endMs = 2_000,
                riderPubkey = null,
                trickId = "ollie",
                contextId = "flat",
            ),
            TrainSegment(
                id = "segment-2",
                trainId = trainId,
                startMs = 3_000,
                endMs = 5_000,
                riderPubkey = null,
                trickId = "kickflip",
                contextId = "flat",
            ),
            TrainSegment(
                id = "segment-3",
                trainId = trainId,
                startMs = 5_000,
                endMs = 6_000,
                riderPubkey = friendPubkey,
                trickId = "shove-it",
                contextId = "flat",
                state = TrainSegmentState.OFFERED,
            ),
        )
        TrainsRepository(db).save(train, segments, source)
        return source
    }

    @Test
    fun `the rotate control's turn reaches every segment's trim, own and offered, and the train clip's`() = runBlocking {
        val source = seedTrain()
        val trim = RecordingTrim()

        saver(trim).save(
            trainId = trainId,
            sourceUri = sourceUri,
            source = source,
            me = "filmer",
            performedAt = 1_700_000_000_000,
            rotationDegrees = 90,
        )

        // The whole-train clip (0..6000, covering all three segments) plus
        // the three segments themselves: one trim per span, all under the
        // one turn the filmer chose.
        assertEquals(4, trim.calls.size, "the train clip and all three segments were each cut once")
        assertTrue(trim.calls.all { it.rotationDegrees == 90 }, "every span was cut with the filmer's own turn")
        assertEquals(
            setOf(0L to 2_000L, 3_000L to 5_000L, 5_000L to 6_000L, 0L to 6_000L),
            trim.calls.map { it.startMs to it.endMs }.toSet(),
            "the spans cut are the train's own span plus all three segments', nothing more and nothing less",
        )

        // The offered segment specifically (TrainSaver.offerSegment is a
        // separate path from the own segments' TrainSaver.saveOwnSegment,
        // both calling TrainSaver.writeClip on their own) -- its trim must
        // carry the same turn as the filmer's own segments did.
        val offered = trim.calls.single { it.startMs == 5_000L && it.endMs == 6_000L }
        assertEquals(90, offered.rotationDegrees, "the friend's offered segment is turned the same as the filmer's own")
    }

    @Test
    fun `no rotation is the default, same as the single-clip flow's`() = runBlocking {
        val source = seedTrain()
        val trim = RecordingTrim()

        saver(trim).save(
            trainId = trainId,
            sourceUri = sourceUri,
            source = source,
            me = "filmer",
            performedAt = 1_700_000_000_000,
        )

        assertEquals(4, trim.calls.size)
        assertTrue(trim.calls.all { it.rotationDegrees == ClipRotation.NONE })
    }

    @Test
    fun `a retried segment keeps the turn the first save gave its siblings`() = runBlocking {
        val source = seedTrain()
        saver(RecordingTrim(failOn = 3_000L)).save(
            trainId = trainId,
            sourceUri = sourceUri,
            source = source,
            me = "filmer",
            performedAt = 1_700_000_000_000,
            rotationDegrees = 90,
        )
        val retry = RecordingTrim()

        // The train screen's Retry passes no rotation: it is not asking the filmer again.
        saver(retry).save(
            trainId = trainId,
            sourceUri = sourceUri,
            source = source,
            me = "filmer",
            performedAt = 1_700_000_000_000,
        )

        assertEquals(listOf(3_000L to 5_000L), retry.calls.map { it.startMs to it.endMs }, "only the failed segment is owed")
        assertEquals(90, retry.calls.single().rotationDegrees, "cut with the turn its siblings were given, not unrotated")
    }

    @Test
    fun `a retry when nothing was cut before the crash still has the filmer's turn`() = runBlocking {
        // No sibling clip exists to read the turn off, so the train row holds it.
        val source = seedTrain(rotation = 90)
        val retry = RecordingTrim()

        saver(retry).save(
            trainId = trainId,
            sourceUri = sourceUri,
            source = source,
            me = "filmer",
            performedAt = 1_700_000_000_000,
        )

        assertEquals(4, retry.calls.size)
        assertTrue(retry.calls.all { it.rotationDegrees == 90 }, "turned, not left upright: ${retry.calls}")
    }
}
