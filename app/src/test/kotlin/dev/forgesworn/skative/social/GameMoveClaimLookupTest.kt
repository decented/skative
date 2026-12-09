package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkateGameMode
import dev.forgesworn.skative.protocol.SkateMove
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * A move is sent out under the move it was actually queued for, not
 * whichever row of [dev.forgesworn.skative.data.db.GameMoveEntity] happens to
 * share its claim id (§19).
 *
 * `publishGameMoveClaim` used to look a move up by `claimId` alone within the
 * game. Nothing in the schema stops the same claim from sitting in two rows
 * of one game at two different indices -- a rider who re-sends after an
 * index shifts underneath them, say -- and picking the first match handed the
 * wrong `role`/`mode` to the rumor the opponent actually receives: a matcher's
 * answer could go out badged as a fresh set. The lookup has to name both the
 * claim and the move.
 */
class GameMoveClaimLookupTest : RoomTest() {

    private val rider = loggedInSigners()
    private val opponentSigners = loggedInSigners()
    private val me get() = rider.requirePubkey().lowercase()
    private val opponent get() = opponentSigners.requirePubkey().lowercase()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val relay = FakeRelayServer("wss://relay.example")
    private val pool = RelayPool(
        scope = scope,
        initialRelays = listOf(relay.url),
        transportFactory = { relay.newTransport() },
    )

    /** A Blossom that takes anything and answers with a url naming its hash. */
    private class TakingBlossom : dev.forgesworn.skative.net.BlossomClient() {
        override suspend fun upload(
            file: java.io.File,
            mimeType: String,
            signer: dev.forgesworn.skative.protocol.Signer,
            server: String,
            reason: String,
            onProgress: (sent: Long, total: Long) -> Unit,
        ): dev.forgesworn.skative.net.BlobDescriptor {
            val hash = file.inputStream().use { dev.forgesworn.skative.protocol.BlossomAuth.sha256(it) }
            return dev.forgesworn.skative.net.BlobDescriptor(url = "https://blossom.example/$hash", sha256 = hash, size = file.length(), type = mimeType)
        }
    }

    private fun publisher(blossom: dev.forgesworn.skative.net.BlossomClient = dev.forgesworn.skative.net.BlossomClient()): Publisher {
        val context = ApplicationProvider.getApplicationContext<Application>()
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = rider,
            pool = pool,
            blossom = blossom,
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("game-move-lookup-test"),
        )
    }

    /** One real claim and clip -- a real file on disk too, so the publish step finds it. */
    private suspend fun claimId(): String {
        val id = "clip-1"
        val context = ApplicationProvider.getApplicationContext<Application>()
        val media = MediaStorage(context)
        media.clipFile(id).apply { parentFile?.mkdirs() }.writeBytes(byteArrayOf(1, 2, 3))
        return ScrapbookRepository(db).saveNewClip(
            NewClipRequest(
                source = SourceVideo(
                    id = "source-$id",
                    sha256 = "a".repeat(64),
                    capturedAt = 1_757_400_000_000L,
                    durationMs = 4_000,
                    width = 1080,
                    height = 1920,
                ),
                clip = Clip(
                    id = id,
                    sourceVideoId = "source-$id",
                    trimStartMs = 0,
                    trimEndMs = 4_000,
                    filePath = media.clipFile(id).absolutePath,
                    thumbnailPath = media.thumbFile(id).absolutePath,
                    stickerFrameMs = 2_000,
                    stickerCropX = 0.2f,
                    stickerCropY = 0.2f,
                    stickerCropSize = 0.6f,
                    sha256 = "b".repeat(64),
                    createdAt = 1_757_400_000_000L,
                ),
                sport = Sport.fromId("skate"),
                trickId = "kickflip",
                contextId = "flat",
                modifierIds = emptyList(),
                label = "Kickflip",
                outcome = Outcome.LANDED,
                performedAt = 1_757_400_000_000L,
            ),
        )
    }

    /** The blob already "uploaded", so the run skips Blossom rather than reaching the network. */
    private suspend fun stubUpload(claimId: String) {
        db.claimPublicationDao().setBlob(
            id = claimId,
            blobSha256 = "c".repeat(64),
            blobUrl = "https://blossom.example/${"c".repeat(64)}.mp4",
            stickerUrl = null,
            contentKeyHex = Publisher.keyHex(ClipCrypto.randomKey()),
            publishedClipSha256 = "b".repeat(64),
        )
    }

    /** One row per move index, both carrying the same claim id -- the shape the bug needs. */
    private fun moveRow(gameId: String, claimId: String, index: Int, role: SkateMoveRole): GameMoveEntity =
        GameMoveEntity(
            gameId = gameId,
            claimAddress = "30580:$me:$claimId:$index",
            moveIndex = index,
            riderPubkey = me,
            role = role.tagValue,
            mode = SkateMoveMode.COLLECTION.tagValue,
            sport = "skate",
            trickId = "kickflip",
            contextId = "flat",
            modifierIds = "",
            label = "Kickflip",
            outcome = "landed",
            capturedAt = 1_757_400_000_000L,
            createdAt = 1_757_400_000L,
            claimId = claimId,
        )

    @AfterTest
    fun closeScope() {
        scope.cancel()
    }

    @Test
    fun `the move sent is the one the job named, not the first row sharing its claim`() = runBlocking {
        val gameId = "game-1"
        db.gameDao().upsert(
            GameEntity(
                id = gameId,
                challengerPubkey = me,
                opponentPubkey = opponent,
                sport = "skate",
                letters = "SKATE",
                tries = 3,
                mode = SkateGameMode.ANY.tagValue,
                createdAt = 1_757_400_000L,
                receivedAt = 1_757_400_000_000L,
                mine = true,
            ),
        )
        val claim = claimId()
        stubUpload(claim)
        // The same claim, filed at two different indices of the same game --
        // index 0 as the set, index 1 as the match to it.
        db.gameMoveDao().upsert(moveRow(gameId, claim, index = 0, role = SkateMoveRole.SET))
        db.gameMoveDao().upsert(moveRow(gameId, claim, index = 1, role = SkateMoveRole.MATCH))

        val publisher = publisher()
        pool.awaitReady()
        val jobId = publisher.publishGameMove(gameId, claim, moveIndex = 1)
        val job = db.outboxDao().byId(jobId)!!.toJob()
        publisher.run(job) {}

        val wrap = relay.events().last()
        val (rumor, sender) = assertNotNull(Nip59.unwrapOrNull(wrap, opponentSigners.requireSigner()))
        assertEquals(me, sender)
        val tags = assertNotNull(SkateMove.parse(rumor))
        assertEquals(1, tags.index)
        // The row at index 1 says MATCH; the bug picked whichever row of the
        // two `firstOrNull` found first, which was index 0's SET.
        assertEquals(SkateMoveRole.MATCH, tags.role)
    }

    @Test
    fun `a move made from a Public claim keeps its own blob and leaves the clear one named`() = runBlocking {
        val gameId = "game-2"
        db.gameDao().upsert(
            GameEntity(
                id = gameId,
                challengerPubkey = me,
                opponentPubkey = opponent,
                sport = "skate",
                letters = "SKATE",
                tries = 3,
                mode = SkateGameMode.ANY.tagValue,
                createdAt = 1_757_400_000L,
                receivedAt = 1_757_400_000_000L,
                mine = true,
            ),
        )
        val claim = claimId()
        // Published Public: a clear blob, no key, the only handle a later
        // Private or Delete has on the video anyone can fetch.
        val clearHash = "d".repeat(64)
        db.claimPublicationDao().setVisibility(claim, "PUBLIC")
        db.claimPublicationDao().setBlob(
            id = claim,
            blobSha256 = clearHash,
            blobUrl = "https://blossom.example/$clearHash",
            stickerUrl = null,
            contentKeyHex = null,
            publishedClipSha256 = "b".repeat(64),
        )
        db.gameMoveDao().upsert(moveRow(gameId, claim, index = 0, role = SkateMoveRole.SET))

        val publisher = publisher(TakingBlossom())
        pool.awaitReady()
        val jobId = publisher.publishGameMove(gameId, claim, moveIndex = 0)
        publisher.run(db.outboxDao().byId(jobId)!!.toJob()) {}

        val row = assertNotNull(db.claimPublicationDao().byId(claim))
        assertEquals(clearHash, row.blobSha256, "the clear blob is still named for a later withdrawal")
        kotlin.test.assertNull(row.contentKeyHex)
        val move = db.gameMoveDao().forGame(gameId).single()
        assertNotNull(move.contentKeyHex, "the move's own key is on the move")
        assertNotNull(move.blobSha256)
        kotlin.test.assertNotEquals(clearHash, move.blobSha256)
        assertEquals(move.blobSha256, move.clipHash)
    }
}
