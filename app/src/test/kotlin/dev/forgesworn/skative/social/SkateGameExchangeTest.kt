package dev.forgesworn.skative.social

import dev.forgesworn.skative.identity.loggedInSigners
import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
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
import dev.forgesworn.skative.ui.home.BagSections
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.SkateGame as WireGame
import dev.forgesworn.skative.protocol.SkateGameMode
import dev.forgesworn.skative.protocol.SkateMove as WireMove
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import dev.forgesworn.skative.protocol.SkativeClaim
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Visibility as WireVisibility
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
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
 * A game of SKATE played end to end between two identities, over the real
 * gift wrap (decisions-v0.2 §19).
 *
 * Two databases, two signers, two repositories: everything that crosses
 * between them is a NIP-59 wrap that is actually sealed by one and actually
 * opened by the other. Nothing is handed over in the clear, and neither side
 * is told anything the wire does not carry -- which is the property worth
 * testing, because the whole feature is one phone's reading of what another
 * phone sent.
 *
 * The relay is a dead one, so nothing is published: the wraps are built here
 * exactly as [Publisher] builds them and delivered by hand. That is the
 * deliberate limit of this test and it is stated in STATUS -- what is proved
 * is that the two devices agree on the game, not that a relay would carry it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SkateGameExchangeTest {

    private lateinit var adaDb: SkativeDatabase
    private lateinit var boDb: SkativeDatabase

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val adaSigners = loggedInSigners()
    private val boSigners = loggedInSigners()

    private val ada get() = adaSigners.requirePubkey().lowercase()
    private val bo get() = boSigners.requirePubkey().lowercase()

    private lateinit var adaGames: GamesRepository
    private lateinit var boGames: GamesRepository
    private lateinit var adaScrapbook: ScrapbookRepository
    private lateinit var boScrapbook: ScrapbookRepository

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        adaDb = inMemory()
        boDb = inMemory()
        adaScrapbook = ScrapbookRepository(adaDb)
        boScrapbook = ScrapbookRepository(boDb)
        adaGames = GamesRepository(adaDb, adaScrapbook, adaSigners, publisher(adaDb, adaSigners, context))
        boGames = GamesRepository(boDb, boScrapbook, boSigners, publisher(boDb, boSigners, context))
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

    /** A publisher whose one relay never connects: the queue fills, nothing goes out. */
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
        cacheDir = context.cacheDir.resolve("skate-game-test"),
    )

    // ---- the wire, exactly as the publisher builds it -----------------------

    /** The challenge Ada's outbox would send, sealed to Bo and opened by Bo. */
    private suspend fun deliverChallenge(gameId: String): Pair<UnsignedEvent, String> {
        val row = requireNotNull(adaDb.gameDao().byId(gameId))
        val challenge = WireGame(
            id = row.id,
            opponentPubkey = row.opponentPubkey,
            sport = row.sport,
            letters = row.letters,
            tries = row.tries,
            mode = SkateGameMode.fromTag(row.mode),
            note = row.note,
        )
        return unwrapFor(challenge.toUnsigned(NOW), adaSigners.requireSigner(), boSigners.requireSigner(), bo)
    }

    private suspend fun unwrapFor(
        rumor: UnsignedEvent,
        from: Signer,
        to: Signer,
        recipient: String,
    ): Pair<UnsignedEvent, String> {
        val wrap = Nip59.wrap(rumor, from, recipient, NOW)
        return requireNotNull(Nip59.unwrapOrNull(wrap, to)) { "the wrap would not open" }
    }

    // ---- the fixtures -------------------------------------------------------

    private suspend fun saveClip(
        scrapbook: ScrapbookRepository,
        trickId: String,
        outcome: Outcome = Outcome.LANDED,
        capturedAt: Long = CAPTURE,
        sport: Sport = Sport.fromId("skate"),
    ): String {
        val id = "clip-" + trickId + "-" + capturedAt
        return scrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(
                    id = "source-$id",
                    sha256 = "a".repeat(64),
                    capturedAt = capturedAt,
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
                    createdAt = capturedAt,
                ),
                sport = sport,
                trickId = trickId,
                contextId = "flat",
                modifierIds = emptyList(),
                label = trickId.replaceFirstChar { it.uppercase() },
                outcome = outcome,
                performedAt = capturedAt,
            ),
            now = capturedAt,
        )
    }

    /**
     * One move, sealed by its maker and opened by the opponent, then filed.
     *
     * The rumor is the Friends-tier claim rumor with §19's four tags on it --
     * [Publisher.publishGameMoveClaim]'s output, minus the Blossom upload,
     * which is why the key here is a fresh one over a hash nobody fetches.
     */
    private suspend fun deliverMove(
        gameId: String,
        moveIndex: Int,
        claimId: String,
        from: ScrapbookRepository,
        fromSigner: Signer,
        to: GamesRepository,
        toSigner: Signer,
        role: SkateMoveRole,
        mode: SkateMoveMode = SkateMoveMode.COLLECTION,
        /**
         * The receiving device's mirror of other people's claims, when the
         * test needs it. [FeedSync] always stores the claim before it files it
         * as a move -- a move is an ordinary claim first -- and the only test
         * that depends on the row being there is the one about a move that
         * arrives before its game.
         */
        toDb: SkativeDatabase? = null,
    ) {
        val detail = requireNotNull(from.claim(claimId))
        val clip = requireNotNull(detail.clip)
        val key = ClipCrypto.randomKey()
        val blobHash = "c".repeat(64)
        val wire = ClaimMapping.toWire(
            claim = detail.claim.copy(visibility = dev.forgesworn.skative.core.Visibility.FRIENDS),
            clip = clip,
            spot = null,
            blobHash = blobHash,
            blobUrls = listOf("https://example.test/$blobHash"),
            stickerUrl = null,
        )
        val rumor = WireMove.decorate(
            ClipCrypto.wrapKeyForFriend(wire, key, blobHash, createdAt = NOW),
            WireMove.Move(gameId, moveIndex, role, mode),
        )
        val (opened, sender) = unwrapFor(rumor, fromSigner, toSigner, toSigner.pubkeyHex)
        val (parsedClaim, _) = requireNotNull(ClipCrypto.parseFriendRumor(opened))
        val tags = requireNotNull(WireMove.parse(opened))
        assertEquals(moveIndex, tags.index)
        toDb?.remoteClaimDao()?.upsert(
            RemoteClaimEntity(
                address = parsedClaim.address(sender),
                authorPubkey = sender.lowercase(),
                claimId = parsedClaim.id,
                eventId = null,
                // The rumor with its author on it, which is exactly what
                // FeedSync keeps: it is the only copy of the move's tags this
                // device will ever hold.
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
        to.ingestMove(parsedClaim, tags, sender, opened.createdAt)
    }

    // ---- the game -----------------------------------------------------------

    @Test
    fun `a challenge crosses the wrap and opens the same game on both phones`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))

        val (rumor, sender) = deliverChallenge(gameId)
        assertTrue(boGames.ingestGame(rumor, sender, rumor.createdAt))

        val onBo = assertNotNull(boGames.game(gameId))
        val onAda = assertNotNull(adaGames.game(gameId))
        assertEquals(onAda.game.letters, onBo.game.letters)
        assertEquals(onAda.game.tries, onBo.game.tries)
        assertEquals(ada, onBo.game.challengerPubkey)
        assertEquals(bo, onBo.game.opponentPubkey)
        // The challenger sets first, on both readings of the same game.
        assertEquals(ada, onBo.state.turn)
        assertEquals(ada, onAda.state.turn)
        assertEquals(MoveRole.SET, onBo.state.turnRole)
    }

    // ---- the word (decisions-v0.2 §19b) -------------------------------------

    @Test
    fun `a challenge defaults to its sport's own word`() = runTest {
        val skate = adaGames.startGame(opponentPubkey = bo, sport = Sport.SKATE)
        val scooter = adaGames.startGame(opponentPubkey = bo, sport = Sport.SCOOTER)
        val bmx = adaGames.startGame(opponentPubkey = bo, sport = Sport.BMX)

        assertEquals("SKATE", assertNotNull(adaGames.game(skate)).game.letters)
        assertEquals("SCOOT", assertNotNull(adaGames.game(scooter)).game.letters)
        assertEquals("BIKE", assertNotNull(adaGames.game(bmx)).game.letters)
    }

    @Test
    fun `a blank word is the sport's own, not SKATE`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.BMX, letters = "  ")

        assertEquals("BIKE", assertNotNull(adaGames.game(gameId)).game.letters)
    }

    @Test
    fun `a chosen word crosses the wrap and spells the same game on both phones`() = runTest {
        for ((sport, word) in listOf(
            Sport.SCOOTER to "SCOOT",
            Sport.BMX to "BIKE",
            Sport.SKATE to "SKATIVE",
            Sport.SCOOTER to "SHOPNAME",
        )) {
            val gameId = adaGames.startGame(opponentPubkey = bo, sport = sport, letters = word)

            val (rumor, sender) = deliverChallenge(gameId)
            assertTrue(boGames.ingestGame(rumor, sender, rumor.createdAt))

            val onBo = assertNotNull(boGames.game(gameId))
            assertEquals(word, onBo.game.letters)
            assertEquals(word, assertNotNull(adaGames.game(gameId)).game.letters)
            assertEquals(List(word.length) { "_" }.joinToString(" "), onBo.state.scoreboardFor(ada))
        }
    }

    @Test
    fun `a clip challenge defaults to the clip's own sport's word`() = runTest {
        val clip = saveClip(adaScrapbook, "kickflip")

        val gameId = adaGames.startGameFromClip(opponentPubkey = bo, claimId = clip)

        assertEquals("SKATE", assertNotNull(adaGames.game(gameId)).game.letters)

        val scooterClip = saveClip(adaScrapbook, "tailwhip", sport = Sport.SCOOTER, capturedAt = CAPTURE + 1)
        val scooterGame = adaGames.startGameFromClip(opponentPubkey = bo, claimId = scooterClip)
        assertEquals("SCOOT", assertNotNull(adaGames.game(scooterGame)).game.letters)

        val own = adaGames.startGameFromClip(opponentPubkey = bo, claimId = scooterClip, letters = "SKATIVE")
        assertEquals("SKATIVE", assertNotNull(adaGames.game(own)).game.letters)
    }

    /**
     * The move arrives first, which is not a freak ordering.
     *
     * A gift wrap is backdated by up to two days (NIP-59), so the relay has no
     * way to hand two of them over in the order they were made -- and "Set
     * this as a SKATE challenge" queues the challenge and the first move back
     * to back, so the two go out together and arrive in whichever order the
     * randomised timestamps fall in. The move is refused as a move (there is
     * no game yet) and kept as an ordinary friends claim, which is right. What
     * was wrong is that it stayed one for good: the challenge landed, the game
     * opened empty, and Bo was invited to answer a set that was already on
     * their phone and not in the game.
     */
    @Test
    fun `a move that got here before its challenge is filed when the challenge lands`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val adaClip = saveClip(adaScrapbook, "kickflip")
        assertEquals(0, adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION))

        // Ada's set reaches Bo before the challenge does.
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET, toDb = boDb,
        )
        assertNull(boGames.game(gameId), "there is no game yet, so there is nothing to file it in")
        assertTrue(boDb.gameMoveDao().forGame(gameId).isEmpty())

        val (challenge, challengeSender) = deliverChallenge(gameId)
        assertTrue(boGames.ingestGame(challenge, challengeSender, challenge.createdAt))

        val onBo = assertNotNull(boGames.game(gameId))
        assertEquals(1, onBo.state.moves.size, "Ada's set is in the game Bo just opened")
        assertEquals(ada, onBo.state.moves.single().move.riderPubkey)
        assertEquals(bo, onBo.state.turn, "and it is Bo's move, which is the whole point of a challenge")
        assertEquals(MoveRole.MATCH, onBo.state.turnRole)
    }

    @Test
    fun `a move delivered twice does not ask for the vouch again`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, challengeSender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, challengeSender, challenge.createdAt)
        val adaClip = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        // Bo answers, which accepts Ada's set and vouches for it (§19).
        val boClip = saveClip(boScrapbook, "kickflip", capturedAt = CAPTURE + 600_000)
        boGames.makeMove(gameId, boClip, MoveMode.COLLECTION)
        val vouched = requireNotNull(boDb.gameMoveDao().forGame(gameId).firstOrNull { it.moveIndex == 0 })
        assertTrue(vouched.vouched, "answering a move vouches for it")

        // The second relay hands Ada's set over again.
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        val again = requireNotNull(boDb.gameMoveDao().forGame(gameId).firstOrNull { it.moveIndex == 0 })
        assertTrue(again.vouched, "the vouch has already gone out; a re-delivery must not offer it a second time")
    }

    @Test
    fun `a challenge addressed to somebody else is not this rider's game`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = "d".repeat(64), sport = Sport.fromId("skate"))
        val (rumor, sender) = deliverChallenge(gameId)

        assertTrue(!boGames.ingestGame(rumor, sender, rumor.createdAt))
        assertNull(boGames.game(gameId))
    }

    @Test
    fun `a set and a missed match reach the same scoreboard on both phones`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, challengeSender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, challengeSender, challenge.createdAt)

        // Ada sets a kickflip.
        val adaClip = saveClip(adaScrapbook, "kickflip")
        assertEquals(0, adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION))
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        // Bo tries it and fails.
        val boClip = saveClip(boScrapbook, "kickflip", outcome = Outcome.FAIL, capturedAt = CAPTURE + 600_000)
        assertEquals(1, boGames.makeMove(gameId, boClip, MoveMode.COLLECTION))
        deliverMove(
            gameId, 1, boClip, boScrapbook, boSigners.requireSigner(),
            adaGames, adaSigners.requireSigner(), SkateMoveRole.MATCH,
        )

        val onAda = assertNotNull(adaGames.game(gameId)).state
        val onBo = assertNotNull(boGames.game(gameId)).state
        assertEquals(1, onAda.lettersFor(bo))
        assertEquals(1, onBo.lettersFor(bo))
        assertEquals("S _ _ _ _", onAda.scoreboardFor(bo))
        assertEquals(onAda.scoreboardFor(bo), onBo.scoreboardFor(bo))
        assertEquals(ada, onAda.turn)
        assertEquals(ada, onBo.turn)
        assertEquals(2, onAda.moves.size)
        assertTrue(onAda.moves.all { it.counted })
    }

    @Test
    fun `answering the opponent's move queues the watched-video vouch, once`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        val adaClip = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        val boClip = saveClip(boScrapbook, "kickflip", capturedAt = CAPTURE + 600_000)
        boGames.makeMove(gameId, boClip, MoveMode.COLLECTION)

        val vouches = boDb.outboxDao().runnable().filter { it.type == OutboxJobType.PUBLISH_VOUCH.name }
        assertEquals(1, vouches.size, "one vouch for the move that was answered")
        assertTrue(vouches.single().payload.contains("watched-video"))
        assertTrue(vouches.single().payload.contains("\"wrapped\":true"))
        // And the move is marked, so a second answer does not vouch again.
        val move = boDb.gameMoveDao().forGame(gameId).first { it.moveIndex == 0 }
        assertTrue(move.vouched)
    }

    @Test
    fun `a move on the wrong trick is refused before it is ever sent`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        val adaClip = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, adaClip, MoveMode.COLLECTION)
        deliverMove(
            gameId, 0, adaClip, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        val wrong = saveClip(boScrapbook, "heelflip", capturedAt = CAPTURE + 600_000)
        val failure = runCatching { boGames.makeMove(gameId, wrong, MoveMode.COLLECTION) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("match"), failure.message.orEmpty())
        assertTrue(boDb.gameMoveDao().forGame(gameId).none { it.claimId == wrong })
    }

    @Test
    fun `a live-only game refuses a clip out of the bag`() = runTest {
        val gameId = adaGames.startGame(
            opponentPubkey = bo,
            sport = Sport.fromId("skate"),
            mode = dev.forgesworn.skative.core.GameMode.LIVE,
        )
        val clip = saveClip(adaScrapbook, "kickflip")

        val failure = runCatching { adaGames.makeMove(gameId, clip, MoveMode.COLLECTION) }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(failure.message.orEmpty().contains("live only"), failure.message.orEmpty())
    }

    @Test
    fun `show me another angle crosses the wrap and lands on the move it names`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        val ask = dev.forgesworn.skative.protocol.AngleRequest(gameId, 0, "the landing is off screen")
        val (rumor, from) = unwrapFor(
            ask.toUnsigned(NOW),
            boSigners.requireSigner(),
            adaSigners.requireSigner(),
            ada,
        )
        assertTrue(adaGames.ingestAngleRequest(rumor, from, rumor.createdAt))

        val stored = adaDb.gameAngleRequestDao().all().single()
        assertEquals(0, stored.moveIndex)
        assertEquals(bo, stored.askerPubkey)
        assertEquals("the landing is off screen", stored.note)
    }

    @Test
    fun `a stranger's move is not filed into somebody else's game`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        val stranger = loggedInSigners()
        val claim = SkativeClaim(
            id = "stray",
            sport = "skate",
            trick = "kickflip",
            context = "flat",
            visibility = WireVisibility.FRIENDS,
        )
        val filed = boGames.ingestMove(
            claim,
            WireMove.Move(gameId, 0, SkateMoveRole.SET, SkateMoveMode.COLLECTION),
            stranger.requirePubkey(),
            NOW,
        )

        assertTrue(!filed)
        assertTrue(boDb.gameMoveDao().forGame(gameId).isEmpty())
    }

    @Test
    fun `two devices derive the same game from the same moves`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        // Five sets, five misses: Ada takes the game.
        repeat(5) { round ->
            val set = saveClip(adaScrapbook, "kickflip", capturedAt = CAPTURE + round * 2_000_000L)
            adaGames.makeMove(gameId, set, MoveMode.COLLECTION)
            deliverMove(
                gameId, round * 2, set, adaScrapbook, adaSigners.requireSigner(),
                boGames, boSigners.requireSigner(), SkateMoveRole.SET,
            )
            val miss = saveClip(
                boScrapbook,
                "kickflip",
                outcome = Outcome.BAIL,
                capturedAt = CAPTURE + round * 2_000_000L + 600_000,
            )
            boGames.makeMove(gameId, miss, MoveMode.COLLECTION)
            deliverMove(
                gameId, round * 2 + 1, miss, boScrapbook, boSigners.requireSigner(),
                adaGames, adaSigners.requireSigner(), SkateMoveRole.MATCH,
            )
        }

        val onAda = assertNotNull(adaGames.game(gameId)).state
        val onBo = assertNotNull(boGames.game(gameId)).state
        assertTrue(onAda.finished)
        assertTrue(onBo.finished)
        assertEquals(ada, onAda.winner)
        assertEquals(ada, onBo.winner)
        assertEquals(onAda.scoreboardFor(bo), onBo.scoreboardFor(bo))
        assertEquals("S K A T E", onAda.scoreboardFor(bo))
    }

    @Test
    fun `a bail on a match is an ordinary claim, and lands in Fails and Bails`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val (challenge, sender) = deliverChallenge(gameId)
        boGames.ingestGame(challenge, sender, challenge.createdAt)

        val set = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, set, MoveMode.COLLECTION)
        deliverMove(
            gameId, 0, set, adaScrapbook, adaSigners.requireSigner(),
            boGames, boSigners.requireSigner(), SkateMoveRole.SET,
        )

        val miss = saveClip(boScrapbook, "kickflip", outcome = Outcome.BAIL, capturedAt = CAPTURE + 600_000)
        boGames.makeMove(gameId, miss, MoveMode.COLLECTION)

        // §19: "a missed match is a bail clip and lands in Fails & Bails on
        // its own". Nothing in the game does that -- the move is an ordinary
        // claim, and the Bag's own section is what puts it there.
        val bag = boScrapbook.observeClaims(Sport.fromId("skate")).first()
        val bails = BagSections.bails(bag).map { it.claim.id }
        assertTrue(miss in bails, "the missed match should be in Fails & Bails: $bails")
    }

    @Test
    fun `a live move is filed as live and a bag move as from the bag`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val set = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, set, MoveMode.LIVE)

        val row = adaDb.gameMoveDao().forGame(gameId).single()
        assertEquals(SkateMoveMode.LIVE.tagValue, row.mode)
        assertEquals(MoveMode.LIVE, assertNotNull(adaGames.game(gameId)).state.moves.single().move.mode)
    }

    @Test
    fun `the pure rules and the stored rows agree`() = runTest {
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = Sport.fromId("skate"))
        val clip = saveClip(adaScrapbook, "kickflip")
        adaGames.makeMove(gameId, clip, MoveMode.COLLECTION)

        val stored = assertNotNull(adaGames.game(gameId))
        val rows = adaDb.gameMoveDao().forGame(gameId)
        val direct = GameState.derive(stored.game, rows.map { it.toDomain(stored.game.sport) })

        assertEquals(direct.turn, stored.state.turn)
        assertEquals(direct.turnRole, stored.state.turnRole)
        assertEquals(direct.setVariant, stored.state.setVariant)
    }

    private companion object {
        const val NOW: Long = 1_757_400_000L
        const val CAPTURE: Long = 1_757_400_000_000L
    }
}
