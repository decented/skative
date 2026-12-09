package dev.forgesworn.skative.social

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.forgesworn.skative.core.BothBags
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveFlag
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.PickRule
import dev.forgesworn.skative.core.PickStatus
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.NewClipRequest
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.ui.game.blockedByPick
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.identity.loggedInSigners
import dev.forgesworn.skative.media.MediaStorage
import dev.forgesworn.skative.net.BlossomClient
import dev.forgesworn.skative.net.DeadTransport
import dev.forgesworn.skative.net.FakeRelayServer
import dev.forgesworn.skative.net.NetworkSettings
import dev.forgesworn.skative.net.RelayPool
import dev.forgesworn.skative.protocol.BagVariant
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.GameBag
import dev.forgesworn.skative.protocol.Nip59
import dev.forgesworn.skative.protocol.Signer
import dev.forgesworn.skative.protocol.SkateGameMode
import dev.forgesworn.skative.protocol.SkateMoveMode
import dev.forgesworn.skative.protocol.SkateMoveRole
import dev.forgesworn.skative.protocol.SkatePickRule
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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
import kotlin.time.Duration.Companion.minutes
import dev.forgesworn.skative.protocol.SkateGame as WireGame
import dev.forgesworn.skative.protocol.SkateMove as WireMove

/**
 * A random trick from both bags, played between two identities over the real
 * gift wrap (decisions-v0.2 §19a).
 *
 * Built the way [SkateGameExchangeTest] is: two databases, two signers, and
 * every rumor sealed by one and opened by the other, exactly as [Publisher]
 * builds it. What is proved is §19's property with §19a's new inputs -- the
 * challenger's snapshot on the challenge, the opponent's in kind 30592, and
 * each move's clip hash -- that both phones derive the same game, including
 * the same next trick.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BothBagsExchangeTest {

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

    /** Each phone's clock, in millis. */
    private var adaClock = NOW * 1000
    private var boClock = NOW * 1000

    private val skate = Sport.fromId("skate")

    /**
     * runTest's default 60 s timeout is wall-clock, and nothing here waits on
     * virtual time: the cost is the first test's Robolectric start-up, Room and
     * crypto warm-up, which a loaded machine stretches past a minute (49 s
     * measured for one test alone under load). So the bound is generous; a
     * test that really hangs still ends, just later.
     */
    private fun bounded(body: suspend TestScope.() -> Unit) = runTest(timeout = 5.minutes, testBody = body)

    @Before
    fun open() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        adaDb = inMemory()
        boDb = inMemory()
        adaScrapbook = ScrapbookRepository(adaDb)
        boScrapbook = ScrapbookRepository(boDb)
        adaGames = GamesRepository(adaDb, adaScrapbook, adaSigners, publisher(adaDb, adaSigners, context), now = { adaClock })
        boGames = GamesRepository(boDb, boScrapbook, boSigners, publisher(boDb, boSigners, context), now = { boClock })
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
        cacheDir = context.cacheDir.resolve("both-bags-test"),
    )

    // ---- the wire, exactly as the publisher builds it -----------------------

    private suspend fun unwrapFor(rumor: UnsignedEvent, from: Signer, to: Signer): Pair<UnsignedEvent, String> {
        val wrap = Nip59.wrap(rumor, from, to.pubkeyHex, NOW)
        return requireNotNull(Nip59.unwrapOrNull(wrap, to)) { "the wrap would not open" }
    }

    /** [Publisher.publishGameChallenge]: the row's terms, and the challenger's bag row as `v` tags. */
    private suspend fun deliverChallenge(gameId: String) {
        val row = requireNotNull(adaDb.gameDao().byId(gameId))
        val pick = SkatePickRule.fromTag(row.pick)
        val bag = if (pick == SkatePickRule.BOTH_BAGS) {
            GameBags.decode(adaDb.gameBagDao().forGame(gameId).single { it.ownerPubkey == ada }.variantsJson)
        } else {
            emptyList()
        }
        val challenge = WireGame(
            id = row.id,
            opponentPubkey = row.opponentPubkey,
            sport = row.sport,
            letters = row.letters,
            tries = row.tries,
            mode = SkateGameMode.fromTag(row.mode),
            note = row.note,
            pick = pick,
            bag = bag,
        )
        val (opened, sender) = unwrapFor(challenge.toUnsigned(NOW), adaSigners.requireSigner(), boSigners.requireSigner())
        assertTrue(boGames.ingestGame(opened, sender, opened.createdAt))
    }

    /** [Publisher.publishGameBagRumor]: Bo's row, with the row's own time. */
    private suspend fun bagRumor(gameId: String, createdAt: Long? = null): UnsignedEvent {
        val row = boDb.gameBagDao().forGame(gameId).single { it.ownerPubkey == bo }
        return GameBag(gameId, ada, GameBags.decode(row.variantsJson)).toUnsigned(createdAt ?: row.createdAt)
    }

    private suspend fun deliverBag(rumor: UnsignedEvent): Boolean {
        val (opened, sender) = unwrapFor(rumor, boSigners.requireSigner(), adaSigners.requireSigner())
        return adaGames.ingestGameBag(opened, sender, opened.createdAt)
    }

    /**
     * One move: [Publisher.publishGameMoveClaim] minus the upload. The blob
     * hash is distinct per claim, recorded on the mover's row as the
     * publisher does just before delivering, and read off `x` by the other.
     */
    private suspend fun deliverMove(
        gameId: String,
        moveIndex: Int,
        claimId: String,
        fromAda: Boolean,
        role: SkateMoveRole,
        /** The rumor's time: the sender's clock when its outbox ran, by default. */
        rumorAt: Long = (if (fromAda) adaClock else boClock) / 1000,
    ): String {
        val (fromScrapbook, fromDb, fromSigner) =
            if (fromAda) Triple(adaScrapbook, adaDb, adaSigners.requireSigner())
            else Triple(boScrapbook, boDb, boSigners.requireSigner())
        val (to, toSigner) = if (fromAda) boGames to boSigners.requireSigner() else adaGames to adaSigners.requireSigner()
        val detail = requireNotNull(fromScrapbook.claim(claimId))
        val blobHash = blobHashOf(claimId)
        val wire = ClaimMapping.toWire(
            claim = detail.claim.copy(visibility = dev.forgesworn.skative.core.Visibility.FRIENDS),
            clip = requireNotNull(detail.clip),
            spot = null,
            blobHash = blobHash,
            blobUrls = listOf("https://example.test/$blobHash"),
            stickerUrl = null,
        )
        val rumor = WireMove.decorate(
            ClipCrypto.wrapKeyForFriend(wire, ClipCrypto.randomKey(), blobHash, createdAt = rumorAt),
            WireMove.Move(gameId, moveIndex, role, SkateMoveMode.COLLECTION),
        )
        val stored = fromDb.gameMoveDao().forGame(gameId).single { it.claimId == claimId && it.moveIndex == moveIndex }
        fromDb.gameMoveDao().setClipHash(gameId, stored.claimAddress, blobHash)

        val (opened, sender) = unwrapFor(rumor, fromSigner, toSigner)
        val (parsedClaim, _) = requireNotNull(ClipCrypto.parseFriendRumor(opened))
        assertTrue(to.ingestMove(parsedClaim, requireNotNull(WireMove.parse(opened)), sender, opened.createdAt))
        return blobHash
    }

    private fun blobHashOf(claimId: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(claimId.toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ---- the fixtures -------------------------------------------------------

    /** Three distinct landed clips of each trick: three sources, hours apart. */
    private suspend fun bagOf(scrapbook: ScrapbookRepository, vararg tricks: String) {
        tricks.forEachIndexed { t, trick ->
            repeat(3) { n -> saveClip(scrapbook, trick, CAPTURE + (t * 10 + n) * 3_600_000L) }
        }
    }

    private suspend fun saveClip(
        scrapbook: ScrapbookRepository,
        trickId: String,
        capturedAt: Long,
        outcome: Outcome = Outcome.LANDED,
        /** A real file, for a move the publisher will actually send. */
        onDisk: Boolean = false,
    ): String {
        val id = "clip-$trickId-$capturedAt-${outcome.name}"
        val media = MediaStorage(ApplicationProvider.getApplicationContext<Application>())
        val path = if (onDisk) {
            media.clipFile(id).apply { parentFile?.mkdirs() }.also { it.writeBytes(byteArrayOf(1, 2, 3)) }.absolutePath
        } else {
            "/dev/null/$id.mp4"
        }
        return scrapbook.saveNewClip(
            NewClipRequest(
                source = SourceVideo(
                    id = "source-$id",
                    sha256 = "%064x".format(capturedAt + outcome.ordinal),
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
                    filePath = path,
                    thumbnailPath = "/dev/null/$id.jpg",
                    stickerFrameMs = 2_000,
                    stickerCropX = 0.2f,
                    stickerCropY = 0.2f,
                    stickerCropSize = 0.6f,
                    sha256 = "%064x".format(capturedAt + 7 + outcome.ordinal),
                    createdAt = capturedAt,
                ),
                sport = skate,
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

    /** A fresh claim of [variant] for the move, filmed after everything so far. */
    private var filmed = 0L

    private suspend fun clipFor(
        scrapbook: ScrapbookRepository,
        variant: TrickVariantKey,
        outcome: Outcome = Outcome.LANDED,
        onDisk: Boolean = false,
    ): String {
        filmed += 1
        return saveClip(scrapbook, variant.trickId, CAPTURE + 500 * 3_600_000L + filmed * 60_000L, outcome, onDisk)
    }

    private fun assertSameGame(onAda: GameWithState, onBo: GameWithState) {
        val a = onAda.state
        val b = onBo.state
        assertEquals(a.pickStatus, b.pickStatus, "pick status")
        assertEquals(a.pickPool, b.pickPool, "pool")
        assertEquals(a.pickedVariant, b.pickedVariant, "the next trick")
        assertEquals(a.pickRepeatCount, b.pickRepeatCount)
        assertEquals(a.lettersByRider, b.lettersByRider)
        assertEquals(a.turn, b.turn)
        assertEquals(a.turnRole, b.turnRole)
        assertEquals(a.moves.map { Triple(it.move.index, it.counted, it.flags) }, b.moves.map { Triple(it.move.index, it.counted, it.flags) })
        assertEquals(a.moves.map { it.pick }, b.moves.map { it.pick })
    }

    // ---- the game -----------------------------------------------------------

    @Test
    fun `challenge, accept and share, and moves, and both phones pick the same tricks`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip", "ollie", "pop-shuvit")
        bagOf(boScrapbook, "kickflip", "heelflip", "ollie", "pop-shuvit", "tre-flip")

        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        assertEquals(PickStatus.AWAITING_BAG, adaGames.game(gameId)!!.state.pickStatus)
        deliverChallenge(gameId)

        val waiting = assertNotNull(boGames.game(gameId))
        assertEquals(PickStatus.AWAITING_BAG, waiting.state.pickStatus)
        assertNull(boGames.refuseShare(waiting, bo))
        assertEquals(BothBags.Tier.BAG, boGames.previewShare(waiting)?.tier)

        boClock += 60_000
        boGames.shareBag(gameId)
        assertTrue(deliverBag(bagRumor(gameId)))

        var onAda = assertNotNull(adaGames.game(gameId))
        var onBo = assertNotNull(boGames.game(gameId))
        assertEquals(PickStatus.ACTIVE, onAda.state.pickStatus)
        assertSameGame(onAda, onBo)
        val pool = assertNotNull(onAda.state.pickPool)
        assertEquals(BothBags.Tier.BAG, pool.tier)
        assertEquals(4, pool.variants.size, "tre flip is only Bo's")
        assertEquals(BothBags.pick(pool, gameId, 0), onAda.state.pickedVariant)

        // Ada sets the pick; Bo matches it.
        val set0 = clipFor(adaScrapbook, onAda.state.pickedVariant!!)
        assertEquals(0, adaGames.makeMove(gameId, set0, MoveMode.COLLECTION))
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)
        onBo = boGames.game(gameId)!!
        val match1 = clipFor(boScrapbook, onBo.state.setVariant!!)
        assertEquals(1, boGames.makeMove(gameId, match1, MoveMode.COLLECTION))
        val boHash = deliverMove(gameId, 1, match1, fromAda = false, role = SkateMoveRole.MATCH)

        onAda = adaGames.game(gameId)!!
        onBo = boGames.game(gameId)!!
        assertSameGame(onAda, onBo)
        assertEquals(ada, onAda.state.turn)
        assertEquals(BothBags.pick(pool, boHash, 2), onAda.state.pickedVariant, "seeded from Bo's clip")

        // Ada sets again; Bo misses: a letter.
        val set2 = clipFor(adaScrapbook, onAda.state.pickedVariant!!)
        adaGames.makeMove(gameId, set2, MoveMode.COLLECTION)
        deliverMove(gameId, 2, set2, fromAda = true, role = SkateMoveRole.SET)
        onBo = boGames.game(gameId)!!
        val miss3 = clipFor(boScrapbook, onBo.state.setVariant!!, Outcome.BAIL)
        boGames.makeMove(gameId, miss3, MoveMode.COLLECTION)
        deliverMove(gameId, 3, miss3, fromAda = false, role = SkateMoveRole.MATCH)

        onAda = adaGames.game(gameId)!!
        onBo = boGames.game(gameId)!!
        assertSameGame(onAda, onBo)
        assertEquals(1, onAda.state.lettersFor(bo))
        assertTrue(onAda.state.moves.none { MoveFlag.OFF_PICK in it.flags })
        assertNotNull(onAda.state.pickedVariant)
    }

    @Test
    fun `this phone will not set anything but the pick, nor let the opponent play before sharing`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        deliverBag(bagRumor(gameId))

        val state = adaGames.game(gameId)!!.state
        val other = state.pickPool!!.variants.first { it != state.pickedVariant }
        assertEquals("The game picked a different trick.", adaGames.refuseMove(state, other, MoveMode.COLLECTION, ada))
        assertNull(adaGames.refuseMove(state, state.pickedVariant!!, MoveMode.COLLECTION, ada))
    }

    @Test
    fun `an older Skative never shares, and the game is setter's choice exactly as today`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)

        // Ada does not wait: she sets her own trick.
        val set0 = saveClip(adaScrapbook, "tre-flip", CAPTURE + 900 * 3_600_000L)
        assertEquals(0, adaGames.makeMove(gameId, set0, MoveMode.COLLECTION))
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)

        // Bo's older app matches without a bag (nothing on his side refuses it).
        val match1 = saveClip(boScrapbook, "tre-flip", CAPTURE + 901 * 3_600_000L, Outcome.BAIL)
        boDb.gameMoveDao().upsert(
            requireNotNull(adaDb.gameMoveDao().forGame(gameId).single()).copy(
                claimAddress = "30580:$bo:$match1", moveIndex = 1, riderPubkey = bo, role = "match",
                outcome = "bail", claimId = match1, clipHash = null,
            ),
        )
        deliverMove(gameId, 1, match1, fromAda = false, role = SkateMoveRole.MATCH)

        val onAda = adaGames.game(gameId)!!
        assertEquals(PickStatus.DECLINED, onAda.state.pickStatus)
        val today = GameState.derive(onAda.game.copy(pick = PickRule.SETTERS_CHOICE), onAda.state.moves.map { it.move })
        assertEquals(today.copy(game = onAda.game, pickStatus = PickStatus.DECLINED), onAda.state)
        assertEquals(1, onAda.state.lettersFor(bo))
    }

    @Test
    fun `a bag shared after the opponent's first move leaves setter's choice`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        val set0 = saveClip(adaScrapbook, "kickflip", CAPTURE + 900 * 3_600_000L)
        adaGames.makeMove(gameId, set0, MoveMode.COLLECTION)
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)

        // Bo's first move is made at NOW; a bag that says it was shared a
        // minute later is not one he shared before playing.
        val match1 = saveClip(boScrapbook, "kickflip", CAPTURE + 901 * 3_600_000L)
        boDb.gameMoveDao().upsert(
            adaDb.gameMoveDao().forGame(gameId).single().copy(
                claimAddress = "30580:$bo:$match1", moveIndex = 1, riderPubkey = bo, role = "match", claimId = match1,
            ),
        )
        deliverMove(gameId, 1, match1, fromAda = false, role = SkateMoveRole.MATCH, rumorAt = NOW)
        val lateBag = GameBag(gameId, ada, GameBags.asSent(boGames.mySnapshot(skate))).toUnsigned(NOW + 60)
        assertTrue(deliverBag(lateBag))

        val onAda = adaGames.game(gameId)!!
        assertEquals(PickStatus.DECLINED, onAda.state.pickStatus)
        assertNull(onAda.state.pickedVariant)
        assertFalse(adaDb.gameBagDao().forGame(gameId).single { it.ownerPubkey == bo }.beforeFirstMove)
    }

    @Test
    fun `a bag delivered after the move it preceded still counts, on both phones alike`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip", "ollie")
        bagOf(boScrapbook, "kickflip", "heelflip", "ollie")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId) // at NOW
        val heldBag = bagRumor(gameId)

        // Ada does not see the bag in time and sets her own trick.
        val pool = BothBags.pool(adaGames.game(gameId)!!.challengerBag!!, boGames.game(gameId)!!.opponentBag!!)
        val pick0 = BothBags.pick(pool, gameId, 0)!!
        val off = pool.variants.first { it != pick0 }
        val set0 = clipFor(adaScrapbook, off)
        adaGames.makeMove(gameId, set0, MoveMode.COLLECTION)
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)

        // Bo matches an hour later; the relay hands Ada the match first.
        boClock += 3_600_000
        val match1 = clipFor(boScrapbook, off)
        boGames.makeMove(gameId, match1, MoveMode.COLLECTION)
        deliverMove(gameId, 1, match1, fromAda = false, role = SkateMoveRole.MATCH, rumorAt = NOW + 3_600)
        assertEquals(PickStatus.DECLINED, adaGames.game(gameId)!!.state.pickStatus, "no bag yet")

        assertTrue(deliverBag(heldBag))
        val onAda = adaGames.game(gameId)!!
        val onBo = boGames.game(gameId)!!
        assertEquals(PickStatus.ACTIVE, onAda.state.pickStatus)
        assertSameGame(onAda, onBo)
        assertEquals(setOf(MoveFlag.OFF_PICK), onAda.state.moves[0].flags, "Ada's set was not the pick")
        assertTrue(onAda.state.moves[0].counted)
    }

    @Test
    fun `a bag for a game this phone does not hold yet is held until it does`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)

        // Ada's phone loses the game (a reinstall, say) before the bag lands.
        val gameRow = adaDb.gameDao().byId(gameId)!!
        val adaBagRow = adaDb.gameBagDao().forGame(gameId).single()
        adaDb.gameBagDao().deleteForGame(gameId)
        adaDb.gameDao().delete(gameId)

        assertTrue(deliverBag(bagRumor(gameId)), "held, not dropped")
        assertNull(adaGames.game(gameId))

        // The restore brings the game back.
        adaDb.gameDao().upsert(gameRow)
        adaDb.gameBagDao().upsert(adaBagRow)
        assertSameGame(adaGames.game(gameId)!!, boGames.game(gameId)!!)
        assertEquals(PickStatus.ACTIVE, adaGames.game(gameId)!!.state.pickStatus)
    }

    @Test
    fun `a bag from anybody but the opponent, or a second copy, is not taken`() = bounded {
        bagOf(adaScrapbook, "kickflip")
        bagOf(boScrapbook, "kickflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)

        val stranger = loggedInSigners().requireSigner()
        val (opened, sender) = unwrapFor(bagRumor(gameId), stranger, adaSigners.requireSigner())
        assertFalse(adaGames.ingestGameBag(opened, sender, opened.createdAt))

        assertTrue(deliverBag(bagRumor(gameId)))
        assertFalse(deliverBag(bagRumor(gameId, createdAt = NOW + 999)), "a snapshot is fixed once shared")
        assertEquals(NOW, adaDb.gameBagDao().forGame(gameId).single { it.ownerPubkey == bo }.createdAt)
    }

    @Test
    fun `with nothing landed in common the opponent cannot accept, and is told why`() = bounded {
        bagOf(adaScrapbook, "kickflip")
        bagOf(boScrapbook, "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        val waiting = boGames.game(gameId)!!
        assertTrue(boGames.previewShare(waiting)!!.isEmpty)
        val failure = runCatching { boGames.shareBag(gameId) }.exceptionOrNull()
        assertEquals("You two have nothing landed in common yet.", failure?.message)
        assertTrue(boDb.gameBagDao().forGame(gameId).none { it.ownerPubkey == bo })
    }

    @Test
    fun `the core sort key is the storage key`() {
        val variant = TrickVariantKey.of(skate, "kickflip", "flat", listOf("switch", "fakie"))
        assertEquals(variant.storageKey(), BothBags.key(variant))
    }

    // ---- a bag that has to reach the challenger (review P2-1) ---------------

    private val relay = FakeRelayServer("wss://relay.example")

    /** Bo's outbox against a relay that keeps what it is sent, as the phone's own would. */
    private fun livePublisher(db: SkativeDatabase, signers: SignerProvider): Pair<Publisher, RelayPool> {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val pool = RelayPool(scope = scope, initialRelays = listOf(relay.url), transportFactory = { relay.newTransport() })
        return Publisher(
            db = db,
            scrapbook = ScrapbookRepository(db),
            friends = FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())),
            signers = signers,
            pool = pool,
            blossom = BlossomClient(),
            media = MediaStorage(context),
            settings = NetworkSettings(context),
            cacheDir = context.cacheDir.resolve("both-bags-live"),
        ) to pool
    }

    private suspend fun runOutbox(db: SkativeDatabase, signers: SignerProvider, publisher: Publisher) {
        OutboxProcessor(RoomOutboxStore(db), activePubkey = { signers.activePubkey.value }, signerReachable = { true }) { job, progress ->
            publisher.run(job, progress)
        }.runPending()
    }

    private suspend fun bagJobStates(gameId: String): List<String> =
        boDb.outboxDao().ofType(OutboxJobType.PUBLISH_GAME_BAG.name, bo, OutboxState.entries.map { it.name })
            .filter { gameId in it.payload }
            .map { it.state }

    private fun wrapsFor(pubkey: String) =
        relay.events().filter { it.kind == SkativeKinds.GIFT_WRAP && it.tagValue("p") == pubkey }

    @Test
    fun `sharing keeps the bag and queues it together, or neither`() = bounded {
        bagOf(adaScrapbook, "kickflip")
        bagOf(boScrapbook, "kickflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)

        // A publisher that cannot queue (nobody logged in on it): the row must not stay behind.
        val context = ApplicationProvider.getApplicationContext<Application>()
        val loggedOut = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
        val broken = GamesRepository(boDb, boScrapbook, boSigners, publisher(boDb, loggedOut, context), now = { boClock })
        assertTrue(runCatching { broken.shareBag(gameId) }.isFailure)
        assertTrue(boDb.gameBagDao().forGame(gameId).none { it.ownerPubkey == bo }, "no bag without its job")
        assertEquals(PickStatus.AWAITING_BAG, boGames.game(gameId)!!.state.pickStatus)

        boGames.shareBag(gameId)
        assertEquals(listOf("PENDING"), bagJobStates(gameId))
    }

    /** Opens a wrap the relay holds, as Ada. */
    private fun openForAda(wrap: dev.forgesworn.skative.protocol.NostrEvent): Pair<UnsignedEvent, String>? =
        runBlocking { Nip59.unwrapOrNull(wrap, adaSigners.requireSigner()) }

    /**
     * Ada sets the pick; Bo's match is queued as the app queues it, with its
     * clip already "uploaded" so the job runs without Blossom. Returns the
     * move job, alone in a store of its own.
     */
    private suspend fun boMatchQueued(gameId: String): FakeOutboxStore {
        // Bo's phone holds both bags, so it knows the pick whether or not Ada's does yet.
        val pick0 = boGames.game(gameId)!!.state.pickedVariant!!
        val set0 = clipFor(adaScrapbook, pick0)
        adaGames.makeMove(gameId, set0, MoveMode.COLLECTION)
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)
        val match1 = clipFor(boScrapbook, boGames.game(gameId)!!.state.setVariant!!, onDisk = true)
        val sha = requireNotNull(boScrapbook.claim(match1)?.clip).sha256
        boGames.makeMove(gameId, match1, MoveMode.COLLECTION)
        boDb.claimPublicationDao().setBlob(
            id = match1,
            blobSha256 = "c".repeat(64),
            blobUrl = "https://blossom.example/${"c".repeat(64)}.mp4",
            stickerUrl = null,
            contentKeyHex = Publisher.keyHex(ClipCrypto.randomKey()),
            publishedClipSha256 = sha,
        )
        val moveJob = boDb.outboxDao()
            .ofType(OutboxJobType.PUBLISH_GAME_MOVE.name, bo, listOf(OutboxState.PENDING.name)).single().toJob()
        return FakeOutboxStore().apply { save(moveJob) }
    }

    private suspend fun runMoveJob(store: FakeOutboxStore, publisher: Publisher) {
        OutboxProcessor(store, activePubkey = { bo }, signerReachable = { true }) { job, progress ->
            publisher.run(job, progress)
        }.runPending()
    }

    @Test
    fun `no relay takes the bag, so the move waits to retry`() = runBlocking {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        assertTrue(deliverBag(bagRumor(gameId)))
        val store = boMatchQueued(gameId)

        val (live, pool) = livePublisher(boDb, boSigners)
        pool.awaitReady()
        relay.rejectIf = { wrap -> if (openForAda(wrap)?.first?.kind == GameBag.KIND) "blocked: no bags" else null }
        runMoveJob(store, live)

        val job = store.jobs.values.single()
        assertEquals(OutboxState.PENDING, job.state, "retried, not failed")
        assertEquals(1, job.attempts)
        assertTrue(relay.events().isEmpty(), "the move did not go out without its bag")
        assertEquals(listOf("PENDING"), bagJobStates(gameId), "the bag job is untouched")
    }

    @Test
    fun `the move job sends the same bag rumor first, and both phones agree`() = runBlocking {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        // Bo's bag job never reached Ada: it rides ahead of his move instead.
        val store = boMatchQueued(gameId)
        assertEquals(PickStatus.AWAITING_BAG, adaGames.game(gameId)!!.state.pickStatus)

        val (live, pool) = livePublisher(boDb, boSigners)
        pool.awaitReady()
        runMoveJob(store, live)
        assertEquals(OutboxState.DONE, store.jobs.values.single().state)

        val opened = relay.events().map { requireNotNull(openForAda(it)) }
        assertEquals(listOf(GameBag.KIND, SkativeKinds.CLAIM), opened.map { it.first.kind }, "the bag first, then the move")
        val (bag, sender) = opened[0]
        assertEquals(bo, sender)
        assertEquals(bagRumor(gameId).id(bo), bag.id(bo), "the same rumor, so the same event id")
        assertEquals(listOf("PENDING"), bagJobStates(gameId), "the bag job goes on retrying by itself")

        // Ada opens them in the other order; the game is the same on both phones.
        val (move, moveSender) = opened[1]
        val (claim, _) = requireNotNull(ClipCrypto.parseFriendRumor(move))
        assertTrue(adaGames.ingestMove(claim, requireNotNull(WireMove.parse(move)), moveSender, move.createdAt))
        assertTrue(adaGames.ingestGameBag(bag, sender, bag.createdAt))
        assertEquals(PickStatus.ACTIVE, adaGames.game(gameId)!!.state.pickStatus)
        assertSameGame(adaGames.game(gameId)!!, boGames.game(gameId)!!)

        // The challenger's own moves carry nothing extra.
        val (adaLive, adaPool) = livePublisher(adaDb, adaSigners)
        adaPool.awaitReady()
        adaLive.sendBagAheadOfMove(gameId, adaSigners.requireSigner())
        assertEquals(2, relay.events().size)
    }

    @Test
    fun `a failed bag job leaves the game picking, and moves still carry the bag`() = runBlocking {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)

        val (live, pool) = livePublisher(boDb, boSigners)
        pool.awaitReady()
        relay.rejectPublishes = "blocked: test"
        repeat(OutboxProcessor.DEFAULT_MAX_ATTEMPTS) { runOutbox(boDb, boSigners, live) }
        assertEquals(listOf("FAILED"), bagJobStates(gameId))
        // A failed job is not proof the bag never landed (an OK can be lost).
        assertEquals(PickStatus.ACTIVE, boGames.game(gameId)!!.state.pickStatus)
        assertNotNull(boGames.game(gameId)!!.state.pickedVariant)

        relay.rejectPublishes = null
        live.sendBagAheadOfMove(gameId, boSigners.requireSigner())
        val (bag, _) = requireNotNull(openForAda(wrapsFor(ada).single()))
        assertEquals(bagRumor(gameId).id(bo), bag.id(bo))
    }

    // ---- two bags from one opponent (review P2-2) ---------------------------

    @Test
    fun `of two bags from the opponent the earliest is kept, whichever arrives first`() = bounded {
        bagOf(adaScrapbook, "kickflip", "ollie")
        bagOf(boScrapbook, "kickflip", "ollie")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        val first = bagRumor(gameId) // at NOW
        val other = GameBag(gameId, ada, listOf(BagVariant("ollie", "flat", inTheBag = true)))
        val second = other.toUnsigned(NOW + 60)

        suspend fun kept() = adaDb.gameBagDao().forGame(gameId).single { it.ownerPubkey == bo }

        // The later one first, then the earlier one: the earlier replaces it.
        assertTrue(deliverBag(second))
        assertTrue(deliverBag(first))
        assertEquals(NOW, kept().createdAt)
        val keptJson = kept().variantsJson
        assertFalse(deliverBag(second))
        assertEquals(keptJson, kept().variantsJson)

        // The same second: the lower rumor id wins, in either order.
        val tieA = other.toUnsigned(NOW)
        val winner = listOf(first, tieA).minBy { it.id(bo) }
        val loser = if (winner === first) tieA else first
        adaDb.gameBagDao().deleteForGame(gameId)
        assertTrue(deliverBag(loser))
        assertTrue(deliverBag(winner))
        val forward = kept().variantsJson
        adaDb.gameBagDao().deleteForGame(gameId)
        assertTrue(deliverBag(winner))
        assertFalse(deliverBag(loser))
        assertEquals(forward, kept().variantsJson)
        assertEquals(GameBags.encode(requireNotNull(GameBag.parse(winner)).variants), forward)
    }

    // ---- held bags (deviation 6) --------------------------------------------

    @Test
    fun `bags held for games this phone does not know are capped per sender, oldest out`() = bounded {
        bagOf(adaScrapbook, "kickflip")
        bagOf(boScrapbook, "kickflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        assertTrue(deliverBag(bagRumor(gameId)))

        val variants = listOf(BagVariant("kickflip", "flat", inTheBag = true))
        repeat(GamesRepository.MAX_HELD_BAGS + 1) { i ->
            adaClock += 1_000
            assertTrue(deliverBag(GameBag("held-$i", ada, variants).toUnsigned(NOW + i)))
        }
        val fromBo = adaDb.gameBagDao().all().filter { it.ownerPubkey == bo }
        assertEquals(GamesRepository.MAX_HELD_BAGS, fromBo.count { it.gameId.startsWith("held-") })
        assertTrue(fromBo.none { it.gameId == "held-0" }, "the oldest went")
        assertTrue(fromBo.any { it.gameId == gameId }, "a bag for a game this phone holds is not held, and stays")
    }

    // ---- a seed that never comes (review P3-5) ------------------------------

    @Test
    fun `a set seeded by an opponent's move with no clip hash is setter's choice, not a dead end`() = bounded {
        bagOf(adaScrapbook, "kickflip", "heelflip")
        bagOf(boScrapbook, "kickflip", "heelflip")
        val gameId = adaGames.startGame(opponentPubkey = bo, sport = skate, pick = PickRule.BOTH_BAGS)
        deliverChallenge(gameId)
        boGames.shareBag(gameId)
        deliverBag(bagRumor(gameId))

        val pick0 = adaGames.game(gameId)!!.state.pickedVariant!!
        val set0 = clipFor(adaScrapbook, pick0)
        adaGames.makeMove(gameId, set0, MoveMode.COLLECTION)
        deliverMove(gameId, 0, set0, fromAda = true, role = SkateMoveRole.SET)
        val match1 = clipFor(boScrapbook, pick0)
        boGames.makeMove(gameId, match1, MoveMode.COLLECTION)
        deliverMove(gameId, 1, match1, fromAda = false, role = SkateMoveRole.MATCH)
        // Bo's move came from a client that sends no `x`.
        val boMove = adaDb.gameMoveDao().forGame(gameId).single { it.riderPubkey == bo }
        adaDb.gameMoveDao().upsert(boMove.copy(clipHash = null))

        val game = adaGames.game(gameId)!!
        assertEquals(ada, game.state.turn)
        assertTrue(game.state.pickWaitingOnUpload)
        assertFalse(blockedByPick(game, ada))
        val any = game.state.pickPool!!.variants.last()
        assertNull(adaGames.refuseMove(game.state, any, MoveMode.COLLECTION, ada))
    }

    companion object {
        const val NOW: Long = 1_757_400_000L
        const val CAPTURE: Long = 1_757_400_000_000L
    }
}
