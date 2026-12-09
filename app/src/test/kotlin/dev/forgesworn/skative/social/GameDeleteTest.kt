package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.GameLeft
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkateGame as WireGame
import dev.forgesworn.skative.protocol.SkateMove as WireMove
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deleting a game outright, not only hiding it (§40, §35 session 3).
 *
 * Built on the same two-identity fixture [SkateGameExchangeTest] uses: Ada's
 * own move is a real claim in her own scrapbook, and Bo's move reaches Ada
 * exactly the way [FeedSync] would leave it -- a `remote_claims` row -- so
 * what "delete" does to each is a fact about real rows, not a story about
 * them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class GameDeleteTest {

    private lateinit var adaDb: SkativeDatabase
    private lateinit var boDb: SkativeDatabase

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val adaSigners = loggedInSigners()
    private val boSigners = loggedInSigners()
    private val ada get() = adaSigners.requirePubkey().lowercase()
    private val bo get() = boSigners.requirePubkey().lowercase()

    private lateinit var adaGames: GamesRepository
    private lateinit var adaScrapbook: ScrapbookRepository

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        adaDb = inMemory()
        boDb = inMemory()
        adaScrapbook = ScrapbookRepository(adaDb)
        adaGames = GamesRepository(adaDb, adaScrapbook, adaSigners, publisher(adaDb, adaSigners, context))
    }

    @After
    fun close() {
        adaDb.close()
        boDb.close()
    }

    private fun inMemory(): SkativeDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        SkativeDatabase::class.java,
    ).allowMainThreadQueries().build()

    private fun publisher(db: SkativeDatabase, signers: SignerProvider, context: Application) = Publisher(
        db = db,
        scrapbook = ScrapbookRepository(db),
        friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
        signers = signers,
        pool = RelayPool(
            scope = scope,
            initialRelays = listOf("wss://nowhere.example"),
            transportFactory = { DeadTransport() },
        ),
        blossom = BlossomClient(),
        media = MediaStorage(context),
        settings = NetworkSettings(context),
        cacheDir = context.cacheDir.resolve("game-delete-test"),
    )

    private suspend fun saveClip(trickId: String): String {
        val id = "clip-$trickId"
        return adaScrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(
                    id = "source-$id",
                    sha256 = "a".repeat(64),
                    capturedAt = CAPTURE,
                    durationMs = 4_000,
                    width = 1080,
                    height = 1920,
                ),
                clip = Clip(
                    id = id,
                    sourceVideoId = "source-$id",
                    trimStartMs = 0,
                    trimEndMs = 4_000,
                    filePath = "/dev/null/$id.mp4",
                    thumbnailPath = "/dev/null/$id.jpg",
                    stickerFrameMs = 2_000,
                    stickerCropX = 0.2f,
                    stickerCropY = 0.2f,
                    stickerCropSize = 0.6f,
                    sha256 = "b".repeat(64),
                    createdAt = CAPTURE,
                ),
                sport = Sport.fromId("skate"),
                trickId = trickId,
                contextId = "flat",
                modifierIds = emptyList(),
                label = trickId.replaceFirstChar { it.uppercase() },
                outcome = Outcome.LANDED,
                performedAt = CAPTURE,
            ),
            now = CAPTURE,
        )
    }

    /** Bo's move, filed on Ada's phone exactly as [FeedSync] would leave it. */
    private suspend fun deliverBoMove(gameId: String, moveIndex: Int, trickId: String): String {
        val key = ClipCrypto.randomKey()
        val blobHash = "c".repeat(64)
        val claim = dev.forgesworn.skative.protocol.SkativeClaim(
            id = "bo-$trickId",
            sport = "skate",
            trick = trickId,
            context = "flat",
            modifiers = emptyList(),
            label = trickId,
            performed = "2026-09-20",
            caption = "",
            visibility = dev.forgesworn.skative.protocol.Visibility.FRIENDS,
            clipHash = blobHash,
            urls = listOf("https://example.test/$blobHash"),
            image = null,
        )
        val rumor = WireMove.decorate(
            ClipCrypto.wrapKeyForFriend(claim, key, blobHash, createdAt = NOW),
            WireMove.Move(gameId, moveIndex, SkateMoveRole.MATCH, SkateMoveMode.COLLECTION),
        )
        val wrap = Nip59.wrap(rumor, boSigners.requireSigner(), ada, NOW)
        val (opened, sender) = requireNotNull(Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()))
        val (parsedClaim, _) = requireNotNull(ClipCrypto.parseFriendRumor(opened))
        val tags = requireNotNull(WireMove.parse(opened))
        val address = parsedClaim.address(sender)
        adaDb.remoteClaimDao().upsert(
            RemoteClaimEntity(
                address = address,
                authorPubkey = sender.lowercase(),
                claimId = parsedClaim.id,
                eventId = null,
                eventJson = opened.toRumorJson(sender).toString(),
                sport = parsedClaim.sport,
                trickId = parsedClaim.trick,
                contextId = parsedClaim.context,
                modifierIds = parsedClaim.modifiers.joinToString(","),
                label = parsedClaim.label,
                performed = parsedClaim.performed,
                caption = parsedClaim.caption,
                visibility = parsedClaim.visibility.tagValue,
                clipHash = parsedClaim.clipHash,
                clipUrl = parsedClaim.urls.firstOrNull(),
                imageUrl = parsedClaim.image,
                contentHash = parsedClaim.contentHash(),
                contentKeyHex = null,
                chunkSize = null,
                createdAt = opened.createdAt,
                receivedAt = opened.createdAt,
            ),
        )
        adaGames.ingestMove(parsedClaim, tags, sender, opened.createdAt)
        return address
    }

    /**
     * The same move rumor [deliverBoMove] delivers, but re-shared plainly --
     * no game tags at all -- as if Bo had also published the claim to the
     * ordinary Friends feed. Files nothing as a move; only overwrites the
     * `remote_claims` row, exactly as a real re-delivery would.
     */
    private suspend fun deliverBoClaimPlainly(trickId: String): String {
        val key = ClipCrypto.randomKey()
        val blobHash = "f".repeat(64)
        val claim = dev.forgesworn.skative.protocol.SkativeClaim(
            id = "bo-$trickId",
            sport = "skate",
            trick = trickId,
            context = "flat",
            modifiers = emptyList(),
            label = trickId,
            performed = "2026-09-21",
            caption = "",
            visibility = dev.forgesworn.skative.protocol.Visibility.FRIENDS,
            clipHash = blobHash,
            urls = listOf("https://example.test/$blobHash"),
            image = null,
        )
        val rumor = ClipCrypto.wrapKeyForFriend(claim, key, blobHash, createdAt = NOW)
        val wrap = Nip59.wrap(rumor, boSigners.requireSigner(), ada, NOW)
        val (opened, sender) = requireNotNull(Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()))
        val (parsedClaim, _) = requireNotNull(ClipCrypto.parseFriendRumor(opened))
        val address = parsedClaim.address(sender)
        adaDb.remoteClaimDao().upsert(
            RemoteClaimEntity(
                address = address,
                authorPubkey = sender.lowercase(),
                claimId = parsedClaim.id,
                eventId = null,
                eventJson = opened.toRumorJson(sender).toString(),
                sport = parsedClaim.sport,
                trickId = parsedClaim.trick,
                contextId = parsedClaim.context,
                modifierIds = parsedClaim.modifiers.joinToString(","),
                label = parsedClaim.label,
                performed = parsedClaim.performed,
                caption = parsedClaim.caption,
                visibility = parsedClaim.visibility.tagValue,
                clipHash = parsedClaim.clipHash,
                clipUrl = parsedClaim.urls.firstOrNull(),
                imageUrl = parsedClaim.image,
                contentHash = parsedClaim.contentHash(),
                contentKeyHex = null,
                chunkSize = null,
                createdAt = opened.createdAt,
                receivedAt = opened.createdAt,
            ),
        )
        return address
    }

    /** Bo's challenge, sealed to Ada and opened on her phone, exactly as [FeedSync] would leave it. */
    private suspend fun boChallengeRumor(gameId: String): Pair<UnsignedEvent, String> {
        val challenge = WireGame(id = gameId, opponentPubkey = ada, sport = "skate")
        val wrap = Nip59.wrap(challenge.toUnsigned(NOW), boSigners.requireSigner(), ada, NOW)
        return requireNotNull(Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()))
    }

    @Test
    fun `deleting a running game clears local rows but keeps the rider's own clip`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val adaClip = saveClip("kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        val boAddress = deliverBoMove(gameId, 1, "heelflip")

        assertNotNull(adaDb.gameDao().byId(gameId))
        assertEquals(2, adaDb.gameMoveDao().forGame(gameId).size)
        assertNotNull(adaDb.remoteClaimDao().byAddress(boAddress))

        val summary = adaGames.delete(gameId)

        assertEquals(1, summary.ownMovesKept)
        assertEquals(1, summary.opponentMovesRemoved)
        assertNull(adaDb.gameDao().byId(gameId), "the game itself should be gone")
        assertTrue(adaDb.gameMoveDao().forGame(gameId).isEmpty(), "its moves should be gone")
        assertNull(adaDb.remoteClaimDao().byAddress(boAddress), "the opponent's cached move video should be gone")
        assertNotNull(adaScrapbook.claim(adaClip), "the rider's own move clip is a claim already, and stays in the Bag")

        val jobs = adaDb.outboxDao().runnable().filter { it.type == OutboxJobType.DELETE_GAME.name }
        assertEquals(1, jobs.size, "one delete-game job should be queued")
        val payload = Json.parseToJsonElement(jobs.single().payload).jsonObject
        assertEquals(bo, payload["opponent"]?.jsonPrimitive?.content, "still running, so the opponent gets a left-the-game notice")
    }

    @Test
    fun `deleting a game already left by the opponent sends no second notice`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        adaDb.gameDao().markLeft(gameId, bo)

        adaGames.delete(gameId)

        val jobs = adaDb.outboxDao().runnable().filter { it.type == OutboxJobType.DELETE_GAME.name }
        val payload = Json.parseToJsonElement(jobs.single().payload).jsonObject
        assertTrue(payload["opponent"] == null, "the game was already over, so there is nobody left to notify")
    }

    @Test
    fun `a move's blob is queued for BUD-02 delete only when never published on its own`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val adaClip = saveClip("kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        // The move's own blob, as [Publisher.publishGameMoveClaim] would have recorded it.
        adaDb.claimPublicationDao().setBlob(
            id = adaClip,
            blobSha256 = "d".repeat(64),
            blobUrl = "https://example.test/" + "d".repeat(64),
            stickerUrl = null,
            contentKeyHex = "e".repeat(64),
            publishedClipSha256 = "b".repeat(64),
        )

        adaGames.delete(gameId)

        val jobs = adaDb.outboxDao().runnable().filter { it.type == OutboxJobType.DELETE_GAME.name }
        val blobs = Json.parseToJsonElement(jobs.single().payload).jsonObject["blobs"]?.jsonArray.orEmpty()
        assertEquals(1, blobs.size, "the move's own blob should be queued for deletion")
        assertEquals("d".repeat(64), blobs.single().jsonObject["hash"]?.jsonPrimitive?.content)
    }

    // ---- review 2026-09-23, P1-1: a deleted game stays deleted -----------

    @Test
    fun `a deleted game's challenge re-delivered by a relay does not come back`() = runTest {
        val gameId = "bo-challenge-1"
        val (challenge, sender) = boChallengeRumor(gameId)
        assertTrue(adaGames.ingestGame(challenge, sender, challenge.createdAt), "the challenge opens the game the first time")
        assertNotNull(adaDb.gameDao().byId(gameId))

        adaGames.delete(gameId)
        assertNull(adaDb.gameDao().byId(gameId))

        val reopened = adaGames.ingestGame(challenge, sender, challenge.createdAt)

        assertFalse(reopened, "a tombstoned game must refuse to open again")
        assertNull(adaDb.gameDao().byId(gameId), "it must not come back")
    }

    @Test
    fun `a move re-delivered for a deleted game is not re-filed`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val boAddress = deliverBoMove(gameId, 1, "heelflip")
        adaGames.delete(gameId)

        // The same move, redelivered by a relay after the game is gone.
        val key = ClipCrypto.randomKey()
        val blobHash = "c".repeat(64)
        val wireClaim = dev.forgesworn.skative.protocol.SkativeClaim(
            id = "bo-heelflip",
            sport = "skate",
            trick = "heelflip",
            context = "flat",
            modifiers = emptyList(),
            label = "heelflip",
            performed = "2026-09-20",
            caption = "",
            visibility = dev.forgesworn.skative.protocol.Visibility.FRIENDS,
            clipHash = blobHash,
            urls = listOf("https://example.test/$blobHash"),
            image = null,
        )
        val rumor = WireMove.decorate(
            ClipCrypto.wrapKeyForFriend(wireClaim, key, blobHash, createdAt = NOW),
            WireMove.Move(gameId, 1, SkateMoveRole.MATCH, SkateMoveMode.COLLECTION),
        )
        val wrap = Nip59.wrap(rumor, boSigners.requireSigner(), ada, NOW)
        val (opened, sender) = requireNotNull(Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()))
        val (parsedClaim, _) = requireNotNull(ClipCrypto.parseFriendRumor(opened))
        val tags = requireNotNull(WireMove.parse(opened))

        val refiled = adaGames.ingestMove(parsedClaim, tags, sender, opened.createdAt)

        assertFalse(refiled, "a move for a tombstoned game must be refused")
        assertNull(adaDb.gameDao().byId(gameId), "ingesting the move must not resurrect the game")
        assertNull(adaDb.remoteClaimDao().byAddress(boAddress), "the deleted cache row must stay gone")
    }

    // ---- review 2026-09-23, P1-2: a claim still in play keeps its blob ---

    @Test
    fun `deleting a game clears the ClaimPublication blob it queued for BUD-02 delete`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val adaClip = saveClip("kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        adaDb.claimPublicationDao().setBlob(
            id = adaClip,
            blobSha256 = "d".repeat(64),
            blobUrl = "https://example.test/" + "d".repeat(64),
            stickerUrl = null,
            contentKeyHex = "e".repeat(64),
            publishedClipSha256 = "b".repeat(64),
        )

        adaGames.delete(gameId)

        val published = assertNotNull(adaDb.claimPublicationDao().byId(adaClip))
        assertNull(published.blobSha256, "a hash the server no longer has must not be left for PublishGate to reuse")
        assertNull(published.contentKeyHex)
    }

    @Test
    fun `a claim still played as a move in another game keeps its blob, cleared and undeleted`() = runTest {
        val gameA = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val gameB = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val adaClip = saveClip("kickflip")
        adaGames.makeMove(gameA, adaClip, MoveMode.COLLECTION)
        adaGames.makeMove(gameB, adaClip, MoveMode.COLLECTION)
        adaDb.claimPublicationDao().setBlob(
            id = adaClip,
            blobSha256 = "d".repeat(64),
            blobUrl = "https://example.test/" + "d".repeat(64),
            stickerUrl = null,
            contentKeyHex = "e".repeat(64),
            publishedClipSha256 = "b".repeat(64),
        )

        adaGames.delete(gameA)

        val published = assertNotNull(adaDb.claimPublicationDao().byId(adaClip))
        assertEquals("d".repeat(64), published.blobSha256, "game B still needs this exact blob")

        val jobs = adaDb.outboxDao().runnable().filter { it.type == OutboxJobType.DELETE_GAME.name }
        val gameAPayload = jobs.map { Json.parseToJsonElement(it.payload).jsonObject }
            .single { it["gameId"]?.jsonPrimitive?.content == gameA }
        assertTrue(
            gameAPayload["blobs"]?.jsonArray.orEmpty().isEmpty(),
            "the blob is still in play elsewhere, so game A's delete must not touch it",
        )
    }

    // ---- review 2026-09-23, P2: a remote_claims row shared elsewhere -----

    @Test
    fun `an opponent move still current in another game is not dropped from remote_claims`() = runTest {
        val gameA = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val gameB = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        deliverBoMove(gameA, 0, "heelflip")
        // The same clip, replayed as Bo's move in a second game: overwrites
        // the one remote_claims row this address has.
        val address = deliverBoMove(gameB, 0, "heelflip")

        adaGames.delete(gameA)

        assertNotNull(
            adaDb.remoteClaimDao().byAddress(address),
            "game B is still using this exact cached video",
        )
    }

    @Test
    fun `an opponent claim re-shared plainly is not taken out of the Friends feed by a game delete`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        deliverBoMove(gameId, 0, "heelflip")
        // Bo later shares the same claim to the ordinary Friends feed too.
        val address = deliverBoClaimPlainly("heelflip")

        adaGames.delete(gameId)

        assertNotNull(
            adaDb.remoteClaimDao().byAddress(address),
            "it is no longer only a move -- the Friends feed still needs it",
        )
    }

    // ---- review 2026-09-23, P3: a stranger cannot forfeit someone else's game ---

    @Test
    fun `a left notice from someone who is not in the game is ignored`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val stranger = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        val strangerSigners = loggedInSigners(stranger)
        val rumor = GameLeft(gameId).toUnsigned(NOW)
        val wrap = Nip59.wrap(rumor, strangerSigners.requireSigner(), ada, NOW)
        val (opened, sender) = requireNotNull(Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()))

        adaGames.onGameLeft(opened, sender, opened.createdAt)

        assertNull(adaDb.gameDao().byId(gameId)?.leftByPubkey, "a stranger cannot forfeit someone else's game")
    }

    private companion object {
        const val NOW: Long = 1_757_400_000L
        const val CAPTURE: Long = 1_757_400_000_000L
    }
}
