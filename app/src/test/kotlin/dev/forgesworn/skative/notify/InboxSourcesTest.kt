package dev.forgesworn.skative.notify

import dev.forgesworn.skative.core.Catalogue
import dev.forgesworn.skative.core.CatalogueSport
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.GameState
import dev.forgesworn.skative.core.MoveMode
import dev.forgesworn.skative.core.MoveRole
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.SkateGame
import dev.forgesworn.skative.core.SkateMove
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.HeldGiftWrapEntity
import dev.forgesworn.skative.data.db.RoomTest
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.protocol.Nip19
import dev.forgesworn.skative.social.ClipOfferState
import dev.forgesworn.skative.social.FriendSource
import dev.forgesworn.skative.social.FriendsRepository
import dev.forgesworn.skative.social.GameWithState
import dev.forgesworn.skative.social.acceptedClaimRequest
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The three sources the inbox check reads today (§25d), against a real in-memory database. */
class InboxSourcesTest : RoomTest() {

    private val me = "a".repeat(64)
    private val sam = "5".repeat(64)
    private val stranger = "9".repeat(64)
    private val now = 1_800_000_100_000L

    private val friends by lazy { FriendsRepository(db, IdentityStore(FakeKeyValueStore(), FakeKeyVault())) }

    private suspend fun befriendSam() = db.friendDao().upsert(
        FriendEntity(pubkey = sam, name = "Sam", nip05 = null, addedAt = 1L, source = FriendSource.QR.name, sharedSecret = null),
    )

    // ---- offers -----------------------------------------------------------

    private fun offer(id: String, state: ClipOfferState = ClipOfferState.PENDING, createdAt: Long = 1_800_000_000) = ClipOfferEntity(
        id = id, filmerPubkey = sam, sport = "skate", trickId = "kickflip", contextId = "flat", modifierIds = "",
        label = "Kickflip on Flat ground", performed = null, spotId = null, trainId = "t", startMs = 0, endMs = 3_000,
        blobHash = "a".repeat(64), blobUrl = null, imageUrl = null, contentKeyHex = null, chunkSize = null,
        caption = "", state = state.name, createdAt = createdAt, receivedAt = createdAt,
    )

    @Test
    fun `a pending offer says who sent a clip, and an answered or lapsed one says nothing`() = runBlocking {
        befriendSam()
        db.clipOfferDao().upsert(offer("fresh"))
        db.clipOfferDao().upsert(offer("accepted", ClipOfferState.ACCEPTED))
        db.clipOfferDao().upsert(offer("lapsed", createdAt = 1_000_000_000))

        val items = OffersSource(db, friends).items(me, now)

        assertEquals(listOf(InboxItem("offer:fresh", "Sam sent you a clip", InboxTarget.Friends)), items)
    }

    // ---- vouches ----------------------------------------------------------

    private val book = Catalogue(
        schemaVersion = 1,
        sport = CatalogueSport(id = "skate", name = "Skateboarding", catalogueVersion = 1, emoji = "🛹"),
        contexts = emptyList(), modifiers = emptyList(), tricks = emptyList(), progressions = emptyList(),
    )

    private suspend fun myClaim(suffix: String): String {
        val sourceId = "source-$suffix"
        val clipId = "clip-$suffix"
        return ScrapbookRepository(db).saveNewClip(
            acceptedClaimRequest(
                row = offer("o-$suffix"),
                source = SourceVideo(sourceId, "c".repeat(64), 1_700_000_000, 3_000, 0, 0, null),
                clip = Clip(
                    id = clipId, sourceVideoId = sourceId, trimStartMs = 0, trimEndMs = 3_000, filePath = "/c/$clipId.mp4",
                    thumbnailPath = "/c/$clipId.jpg", stickerFrameMs = 1_500, stickerCropX = 0.2f, stickerCropY = 0.2f,
                    stickerCropSize = 0.6f, sha256 = "d".repeat(64), createdAt = 1_800_000_002,
                ),
                sport = Sport.fromId("skate"), book = book, contextId = "flat", modifierIds = emptyList(), performedAt = 1_700_000_000,
            ),
        )
    }

    private fun vouch(id: String, claimId: String, voucher: String, claimant: String = me) = VouchEntity(
        id = id, claimAddress = "30580:$me:$claimId", voucherPubkey = voucher, claimantPubkey = claimant,
        claimContentHash = "1".repeat(64), method = "watched-video", clean = true, comment = "", createdAt = 1_800_000_000, eventJson = null,
    )

    @Test
    fun `a vouch on my claim names the voucher and the trick, ignoring my own and other people's`() = runBlocking {
        befriendSam()
        val claimId = myClaim("one")
        val label = db.claimDao().byId(claimId)!!.claim.label
        db.vouchDao().upsert(vouch("from-sam", claimId, sam))
        db.vouchDao().upsert(vouch("from-stranger", claimId, stranger))
        db.vouchDao().upsert(vouch("by-me", claimId, me))
        db.vouchDao().upsert(vouch("someone-elses-claim", claimId, sam, claimant = sam))

        val items = VouchesSource(db, friends).items(me, now).associateBy { it.key }

        assertEquals(setOf("vouch:from-sam", "vouch:from-stranger"), items.keys)
        assertEquals("Sam vouched your $label", items.getValue("vouch:from-sam").title)
        assertEquals(InboxTarget.Friends, items.getValue("vouch:from-sam").target)
        assertEquals(
            "${Nip19.encodeNpub(stranger).take(12)}… vouched your $label",
            items.getValue("vouch:from-stranger").title,
            "a stranger's public vouch gets the short npub",
        )
    }

    @Test
    fun `a vouch on a game move or a vanished claim is skipped`() = runBlocking {
        befriendSam()
        val moveClaim = myClaim("move")
        db.gameMoveDao().upsert(
            GameMoveEntity(
                gameId = "g1", claimAddress = "30580:$me:$moveClaim", moveIndex = 0, riderPubkey = me, role = "set", mode = "collection",
                sport = "skate", trickId = "kickflip", contextId = "flat", modifierIds = "", label = "Kickflip", outcome = "landed",
                capturedAt = null, createdAt = 1, claimId = moveClaim,
            ),
        )
        db.vouchDao().upsert(vouch("accepting-move", moveClaim, sam))
        db.vouchDao().upsert(vouch("gone", "no-such-claim", sam))

        assertTrue(VouchesSource(db, friends).items(me, now).isEmpty())
    }

    // ---- held wraps -------------------------------------------------------

    @Test
    fun `held wraps are counted per login without opening any`() = runBlocking {
        db.heldGiftWrapDao().hold(HeldGiftWrapEntity(id = "w1", recipientPubkey = me, eventJson = "{}", heldAt = 1))
        db.heldGiftWrapDao().hold(HeldGiftWrapEntity(id = "w2", recipientPubkey = me, eventJson = "{}", heldAt = 2))
        db.heldGiftWrapDao().hold(HeldGiftWrapEntity(id = "w3", recipientPubkey = sam, eventJson = "{}", heldAt = 3))

        assertEquals(2, db.heldGiftWrapDao().countFor(me))
        assertEquals(2, db.heldGiftWrapDao().countFor(me.uppercase()))
        assertEquals(0, db.heldGiftWrapDao().countFor(stranger))
    }

    // ---- games ------------------------------------------------------------

    private fun game(id: String, challenger: String, opponent: String, sport: Sport = Sport.fromId("skate"), letters: String = "SKATE") =
        SkateGame(id = id, challengerPubkey = challenger, opponentPubkey = opponent, sport = sport, letters = letters, createdAt = 1_800_000_000)

    private fun setMove(game: SkateGame, index: Int, rider: String) = SkateMove(
        gameId = game.id, index = index, claimAddress = "30580:$rider:${game.id}-$index", riderPubkey = rider, role = MoveRole.SET,
        mode = MoveMode.COLLECTION, variant = TrickVariantKey.of(game.sport, "kickflip", "flat", emptyList()),
        outcome = Outcome.LANDED, label = "Kickflip", capturedAt = 1_800_000_000, createdAt = 1_800_000_000_000L + index,
    )

    private fun entry(game: SkateGame, vararg moves: SkateMove, over: Boolean = false): GameWithState {
        val state = GameState.derive(game, moves.toList())
        return GameWithState(game, state, mine = game.challengerPubkey == me, lastActivityAt = 0, leftByPubkey = if (over) sam else null)
    }

    @Test
    fun `my move in a game that has been played names the friend and changes key with each move`() = runBlocking {
        befriendSam()
        val theirs = game("theirs", challenger = sam, opponent = me)
        val mine = game("mine", challenger = me, opponent = sam)
        val awaiting = game("awaiting", challenger = sam, opponent = me)
        val finished = game("finished", challenger = sam, opponent = me)

        val source = GamesSource(
            games = {
                listOf(
                    entry(theirs, setMove(theirs, 0, sam)),
                    entry(mine),
                    entry(awaiting),
                    entry(finished, setMove(finished, 0, sam), over = true),
                )
            },
            friends = friends,
        )

        assertEquals(
            listOf(InboxItem("game:theirs:1", "Your move in SKATE with Sam", InboxTarget.Game("theirs"))),
            source.items(me, now),
        )
    }

    @Test
    fun `my move names the game's own word, not SKATE`() = runBlocking {
        befriendSam()
        val scoot = game("scoot", challenger = sam, opponent = me, sport = Sport.SCOOTER, letters = "SCOOT")
        val bike = game("bike", challenger = sam, opponent = me, sport = Sport.BMX, letters = "BIKE")
        val own = game("own", challenger = sam, opponent = me, letters = "SKATIVE")

        val source = GamesSource(
            games = {
                listOf(
                    entry(scoot, setMove(scoot, 0, sam)),
                    entry(bike, setMove(bike, 0, sam)),
                    entry(own, setMove(own, 0, sam)),
                )
            },
            friends = friends,
        )

        assertEquals(
            listOf(
                "Your move in SCOOT with Sam",
                "Your move in BIKE with Sam",
                "Your move in SKATIVE with Sam",
            ),
            source.items(me, now).map { it.title },
        )
    }
}
