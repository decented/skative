package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.DeletedGameEntity
import dev.forgesworn.skative.data.db.TutorialLinkEntity
import dev.forgesworn.skative.data.db.TutorialVideoEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.LineEntity
import dev.forgesworn.skative.data.db.LineSegmentEntity
import dev.forgesworn.skative.data.db.GameAngleRequestEntity
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.RemoteTrainEntity
import dev.forgesworn.skative.data.db.SessionAttendeeEntity
import dev.forgesworn.skative.data.db.SponsorshipEntity
import dev.forgesworn.skative.data.db.SpotEntity
import dev.forgesworn.skative.data.db.TrainEntity
import dev.forgesworn.skative.data.db.TrainSegmentEntity
import dev.forgesworn.skative.data.db.VouchEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What survives an export and a restore (decisions-v0.2 §7, review round 2).
 *
 * §7 makes export/restore MVP because "uninstall would otherwise destroy the
 * scrapbook". Three things it was destroying anyway: which train a claim came
 * from, which offer it was made by accepting, and whether the rider had said
 * the exact spot could go out on a Public claim -- that last one being a
 * *privacy* setting, which is exactly the sort of thing that must not come
 * back defaulted.
 *
 * And trains themselves were not exported at all, so a restored phone had the
 * claims but no record of the runs they were cut from: the chapter bars, the
 * offers, who accepted what, all gone.
 */
class ManifestRoundTripTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun roundTrip(manifest: ScrapbookManifest): ScrapbookManifest =
        json.decodeFromString(
            ScrapbookManifest.serializer(),
            json.encodeToString(ScrapbookManifest.serializer(), manifest),
        )

    private val claim = ClaimEntity(
        id = "claim-1",
        sport = "skate",
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "switch",
        variantKey = "skate/kickflip/ledge/switch",
        label = "Switch kickflip on the ledge",
        clipId = "clip-1",
        sessionId = "session-1",
        performedAt = 1_700_000_000,
        claimedAt = 1_700_000_100,
        publishedAt = null,
        visibility = "PRIVATE",
        spotId = "osm:way:123",
        filmedByPubkey = "b".repeat(64),
        caption = "one for the bag",
        outcome = "LANDED",
        showSpotPublicly = true,
        notForU18 = true,
        postToNostrFeed = true,
        noteEventId = "5".repeat(64),
        trainId = "train-1",
        offerId = "offer-1",
        nostrEventJson = """{"id":"deadbeef"}""",
        nostrEventId = "d".repeat(64),
        blobSha256 = "1".repeat(64),
        blobUrl = "https://blossom.example/1.mp4",
        stickerUrl = "https://blossom.example/1.jpg",
        contentKeyHex = "2".repeat(64),
        publishedClipSha256 = "3".repeat(64),
        videoEventId = "4".repeat(64),
        videoKind = 22,
        brandIds = "isle,vans",
        blobServer = "https://upload.example",
        stickerServer = "https://upload.example",
        videoEventJson = """{"id":"${"4".repeat(64)}"}""",
        noteEventJson = """{"id":"${"5".repeat(64)}"}""",
        sharedWith = "${"6".repeat(64)},${"7".repeat(64)}",
    )

    private val train = TrainEntity(
        id = "train-1",
        sourceVideoId = "source-1",
        sport = "skate",
        spotId = "osm:way:123",
        contextId = "ledge",
        sessionId = "session-1",
        createdAt = 1_700_000_000,
        clipId = "clip-1",
        visibility = "PRIVATE",
        publishedAt = 1_700_000_900,
        videoEventId = "5".repeat(64),
        videoKind = 21,
        brandIds = "isle",
        blobUrl = "https://blossom.example/train.mp4",
        blobHash = "6".repeat(64),
        contentKeyHex = "7".repeat(64),
        stickerUrl = "https://blossom.example/train.jpg",
        stickerHash = "8".repeat(64),
        publishedClipSha256 = "9".repeat(64),
        blobServer = "https://upload.example",
        stickerServer = "https://upload.example",
        videoEventJson = """{"id":"${"5".repeat(64)}"}""",
        sharedWith = "6".repeat(64),
    )

    private val segment = TrainSegmentEntity(
        id = "seg-1",
        trainId = "train-1",
        startMs = 0,
        endMs = 4_000,
        riderPubkey = "b".repeat(64),
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "switch",
        outcome = "LANDED",
        state = "ACCEPTED",
        offerId = "offer-1",
        offerContentHash = "1".repeat(64),
        acceptedContentHash = "1".repeat(64),
        clipId = "clip-1",
        claimAddress = "30580:${"b".repeat(64)}:claim-9",
    )

    @Test
    fun `a claim keeps its train, its offer and its spot consent`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, claims = listOf(claim.toManifest())))
            .claims.single().toEntity()

        assertEquals("train-1", restored.trainId)
        assertEquals("offer-1", restored.offerId)
        assertTrue(restored.showSpotPublicly, "a rider's consent to publish the spot is theirs, not a default")
        assertTrue(restored.notForU18, "the sharer's own not-for-under-18s is part of the claim, so it is backed up")
        assertEquals(claim, restored)
    }

    @Test
    fun `a train and its segments survive the round trip whole`() {
        val manifest = roundTrip(
            ScrapbookManifest(
                exportedAt = 1,
                trains = listOf(train.toManifest()),
                trainSegments = listOf(segment.toManifest()),
            ),
        )
        assertEquals(train, manifest.trains.single().toEntity())
        assertEquals(segment, manifest.trainSegments.single().toEntity())
    }

    private val game = GameEntity(
        id = "game-1",
        challengerPubkey = "b".repeat(64),
        opponentPubkey = "c".repeat(64),
        sport = "skate",
        letters = "SKATE",
        tries = 3,
        mode = "any",
        note = "you're on",
        createdAt = 1_700_000_000,
        receivedAt = 1_700_000_000_000,
        mine = true,
        hidden = false,
        leftByPubkey = "d".repeat(64),
        pick = "both-bags",
    )

    private val gameBag = dev.forgesworn.skative.data.db.GameBagEntity(
        gameId = "game-1",
        ownerPubkey = "c".repeat(64),
        variantsJson = """[{"t":"kickflip","c":"flat","b":true,"m":[]}]""",
        createdAt = 1_700_000_050,
        receivedAt = 1_700_000_060_000,
        beforeFirstMove = true,
    )

    private val gameMove = GameMoveEntity(
        gameId = "game-1",
        claimAddress = "30580:${"b".repeat(64)}:claim-1",
        moveIndex = 0,
        riderPubkey = "b".repeat(64),
        role = "set",
        mode = "collection",
        sport = "skate",
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "switch",
        label = "Switch kickflip on the ledge",
        outcome = "landed",
        capturedAt = 1_700_000_000,
        createdAt = 1_700_000_100,
        claimId = "claim-1",
        contentHash = "1".repeat(64),
        vouched = true,
        clipHash = "2".repeat(64),
        blobSha256 = "3".repeat(64),
        blobUrl = "https://cdn.example/3",
        stickerUrl = "https://cdn.example/4",
        contentKeyHex = "5".repeat(64),
        publishedClipSha256 = "6".repeat(64),
        blobServer = "https://upload.example",
        stickerServer = "https://upload.example",
    )

    private val gameAngleRequest = GameAngleRequestEntity(
        gameId = "game-1",
        moveIndex = 0,
        askerPubkey = "c".repeat(64),
        note = "the landing is off screen",
        createdAt = 1_700_000_200,
    )

    /**
     * `GameDao.all`, `GameMoveDao.all` and `GameAngleRequestDao.all` were each
     * marked "for the export" while nothing in this file's manifest carried
     * them, so a rider's game of SKATE by post (§19) backed up as if it had
     * never been played.
     */
    @Test
    fun `a game, its moves and its angle requests survive the round trip whole`() {
        val manifest = roundTrip(
            ScrapbookManifest(
                exportedAt = 1,
                games = listOf(game.toManifest()),
                gameMoves = listOf(gameMove.toManifest()),
                gameAngleRequests = listOf(gameAngleRequest.toManifest()),
                gameBags = listOf(gameBag.toManifest()),
            ),
        )
        assertEquals(gameBag, manifest.gameBags.single().toEntity())
        assertEquals(game, manifest.games.single().toEntity())
        assertEquals(gameMove, manifest.gameMoves.single().toEntity())
        assertEquals(gameAngleRequest, manifest.gameAngleRequests.single().toEntity())
    }

    @Test
    fun `the schema version says the shape moved`() {
        assertEquals(13, MANIFEST_SCHEMA_VERSION)
        assertEquals(13, ScrapbookManifest(exportedAt = 1).schemaVersion)
    }

    @Test
    fun `a version 1 backup still reads, with the new fields simply absent`() {
        // Backward-compatible reading is the point: a rider's existing zip is
        // the thing an uninstall was going to destroy.
        val v1 = """
            {
              "schemaVersion": 1,
              "exportedAt": 1700000000,
              "claims": [{
                "id": "claim-1", "sport": "skate", "trickId": "kickflip", "contextId": "ledge",
                "modifierIds": "", "variantKey": "k", "label": "Kickflip", "clipId": "clip-1",
                "sessionId": "session-1", "performedAt": 1, "claimedAt": 2,
                "visibility": "PRIVATE", "outcome": "LANDED"
              }]
            }
        """.trimIndent()
        val manifest = json.decodeFromString(ScrapbookManifest.serializer(), v1)

        assertEquals(1, manifest.schemaVersion)
        assertTrue(manifest.trains.isEmpty())
        assertTrue(manifest.trainSegments.isEmpty())
        assertTrue(manifest.games.isEmpty())
        assertTrue(manifest.gameMoves.isEmpty())
        assertTrue(manifest.gameAngleRequests.isEmpty())
        val claim = manifest.claims.single().toEntity()
        assertEquals(null, claim.trainId)
        assertEquals(null, claim.offerId)
        assertTrue(!claim.showSpotPublicly, "absent consent is no consent")
    }

    private val spot = SpotEntity(
        id = "spot-1",
        name = "The bank behind Tesco",
        geohash = "gcpuvz0",
        precision = 7,
        kind = "street",
        latitude = 51.5,
        longitude = -0.12,
        sports = "skate,bmx",
        features = "bank,ledge",
        surface = "concrete",
        areaM2 = 400,
        indoor = false,
        lit = true,
        access = "public",
        hours = "24/7",
        tz = "Europe/London",
        website = "https://example.invalid",
        description = "steep, and worth it",
        status = "open",
        source = "user",
        sourceRef = "note:1",
        prices = """[{"label":"Session","amount":"5","currency":"GBP"}]""",
        sessions = """[{"day":"mon","from":"18:00","to":"20:00"}]""",
        calendarUrl = "https://example.invalid/ics",
        phone = "+44 20 7946 0000",
        brands = "isle",
        carries = "isle,vans",
        onlineOnly = false,
        builtBy = "spot-9",
        builtYear = 2019,
        updatedAt = 1_700_000_000,
        updatedBy = "b".repeat(64),
        seedVersion = 3,
        editedLocally = true,
    )

    private val friend = FriendEntity(
        pubkey = "b".repeat(64),
        name = "Ollie",
        nip05 = "ollie@example.invalid",
        addedAt = 1_700_000_000,
        source = "QR",
        sharedSecret = "s".repeat(64),
        removedAt = 1_700_000_500,
        localName = "Big O",
    )

    private val remoteTrain = RemoteTrainEntity(
        id = "b".repeat(64) + ":" + "1".repeat(64),
        authorPubkey = "b".repeat(64),
        title = "session at the bank",
        sports = "skate",
        clipUrl = "https://blossom.example/train.blob",
        clipHash = "1".repeat(64),
        imageUrl = "https://blossom.example/train.jpg",
        contentKeyHex = "2".repeat(64),
        chunkSize = 65_536,
        durationSeconds = 42.5,
        brandIds = "isle",
        eventJson = """{"kind":1059}""",
        createdAt = 1_700_000_000,
        receivedAt = 1_700_000_050,
    )

    private val deletedGame = DeletedGameEntity(
        gameId = "game-9",
        deletedAt = 1_700_000_600,
    )

    private val tutorialLink = TutorialLinkEntity(
        id = "tut-1",
        ownerPubkey = "a".repeat(64),
        fromPubkey = "",
        url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90",
        kind = "VIDEO",
        title = "How to ollie",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "fakie,switch",
        shared = true,
        createdAt = 1_700_000_700,
        updatedAt = 1_700_000_800,
    )

    private val tutorialVideo = TutorialVideoEntity(
        id = "vid-1",
        ownerPubkey = "a".repeat(64),
        fromPubkey = "",
        title = "How to ollie",
        sport = "skate",
        trickId = "ollie",
        contextId = "flat",
        modifierIds = "fakie,switch",
        filePath = "/restored/tutorials/vid-1.mp4",
        durationMs = 62_000,
        width = 720,
        height = 1280,
        blobHash = "c".repeat(64),
        blobUrl = "https://blossom.example/${"c".repeat(64)}",
        contentKey = """{"v":1,"alg":"AES-256-GCM","x":"${"c".repeat(64)}","key":"${"d".repeat(64)}","chunk":65536}""",
        blobServer = "https://upload.example",
        shared = true,
        notForU18 = true,
        createdAt = 1_700_000_700,
        updatedAt = 1_700_000_800,
    )

    private val remoteClaim = RemoteClaimEntity(
        address = "30580:${"b".repeat(64)}:claim-9",
        authorPubkey = "b".repeat(64),
        claimId = "claim-9",
        eventId = "e".repeat(64),
        // A signed public claim has an event id; a restore rebuilds the flag from it.
        arrivedPublic = true,
        eventJson = """{"kind":30580}""",
        sport = "skate",
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "switch",
        label = "Switch kickflip",
        performed = "2026-09-01",
        caption = "got it",
        visibility = "FRIENDS",
        clipHash = "1".repeat(64),
        clipUrl = "https://blossom.example/1.blob",
        imageUrl = "https://blossom.example/1.jpg",
        contentHash = "2".repeat(64),
        contentKeyHex = "3".repeat(64),
        chunkSize = 65_536,
        geohash = "gcpuv",
        spotId = "spot-1",
        outcome = "bail",
        brandIds = "isle",
        createdAt = 1_700_000_000,
        receivedAt = 1_700_000_050,
    )

    private val vouch = VouchEntity(
        id = "vouch-1",
        claimAddress = "30580:${"b".repeat(64)}:claim-9",
        voucherPubkey = "c".repeat(64),
        claimantPubkey = "b".repeat(64),
        claimContentHash = "2".repeat(64),
        method = "in-person",
        clean = true,
        comment = "was there",
        createdAt = 1_700_000_200,
        eventJson = """{"kind":30078}""",
        role = "filmer",
    )

    private val sponsorship = SponsorshipEntity(
        riderPubkey = "b".repeat(64),
        brandId = "isle",
        level = "flow",
        since = "2026-01",
        proof = "ATTESTATION",
        proofEventId = "f".repeat(64),
        verifiedAt = 1_700_000_300,
    )

    /**
     * The columns a row has, by reflection.
     *
     * The point of comparing these against the manifest's is that adding a
     * column to an entity and forgetting the export is exactly how three
     * separate things came to be silently dropped from a rider's backup. This
     * test fails the next time, at the commit that adds the column rather than
     * on the phone that restores without it.
     */
    private fun columnsOf(type: Class<*>): Set<String> =
        type.declaredFields
            .filterNot { it.isSynthetic || Modifier.isStatic(it.modifiers) }
            .mapTo(mutableSetOf()) { it.name }

    @Test
    fun `the manifest carries every column a claim has`() {
        assertEquals(columnsOf(ClaimEntity::class.java), columnsOf(ManifestClaim::class.java))
    }

    @Test
    fun `the manifest carries every column a train has`() {
        assertEquals(columnsOf(TrainEntity::class.java), columnsOf(ManifestTrain::class.java))
    }

    /** Review 0.5.2, H2 and M8: a move's own blob, key and upload server are the game deletion's only handle on it. */
    @Test
    fun `the manifest carries every column a game move has`() {
        assertEquals(columnsOf(GameMoveEntity::class.java), columnsOf(ManifestGameMove::class.java))
    }

    /** Older backups carry none of the newer fields and still read, each simply absent. */
    @Test
    fun `a backup from before blob servers and pending events reads, with them absent`() {
        val newer = ScrapbookManifest(
            exportedAt = 1,
            claims = listOf(claim.toManifest()),
            trains = listOf(train.toManifest()),
            gameMoves = listOf(gameMove.toManifest()),
        )
        val dropped = setOf(
            "blobServer", "stickerServer", "videoEventJson", "noteEventJson",
            "blobSha256", "blobUrl", "stickerUrl", "contentKeyHex", "publishedClipSha256",
        )
        val tree = json.encodeToJsonElement(ScrapbookManifest.serializer(), newer).jsonObject
        fun strip(rows: String) = kotlinx.serialization.json.JsonArray(
            tree.getValue(rows).jsonArray.map { row -> kotlinx.serialization.json.JsonObject(row.jsonObject.filterKeys { it !in dropped }) },
        )
        val older = kotlinx.serialization.json.JsonObject(
            tree + mapOf("claims" to strip("claims"), "trains" to strip("trains"), "gameMoves" to strip("gameMoves")),
        )
        val read = json.decodeFromJsonElement(ScrapbookManifest.serializer(), older)
        assertNull(read.claims.single().blobServer)
        assertNull(read.claims.single().videoEventJson)
        assertNull(read.trains.single().stickerServer)
        assertNull(read.gameMoves.single().blobServer)
        assertNull(read.gameMoves.single().blobSha256)
    }

    @Test
    fun `the manifest carries every column a spot has`() {
        assertEquals(columnsOf(SpotEntity::class.java), columnsOf(ManifestSpot::class.java))
    }

    @Test
    fun `a published claim keeps the video, the key and the brands it went out with`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, claims = listOf(claim.toManifest())))
            .claims.single().toEntity()

        assertEquals("4".repeat(64), restored.videoEventId, "unpublish has to be able to name the video")
        assertEquals(22, restored.videoKind)
        assertEquals("2".repeat(64), restored.contentKeyHex, "a friend's blob key arrives once")
        assertEquals("3".repeat(64), restored.publishedClipSha256)
        assertEquals("isle,vans", restored.brandIds)
        assertEquals(claim, restored)
    }

    @Test
    fun `a user-created street spot comes back as itself, not as a default park`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, spots = listOf(spot.toManifest())))
            .spots.single().toEntity()

        assertEquals("street", restored.kind)
        assertEquals(51.5, restored.latitude)
        assertEquals("Europe/London", restored.tz)
        assertTrue(restored.editedLocally, "a seed upgrade must not treat the rider's own spot as its own")
        assertEquals(spot, restored)
    }

    @Test
    fun `the friends door survives the round trip`() {
        val manifest = roundTrip(
            ScrapbookManifest(
                exportedAt = 1,
                friends = listOf(friend.toManifest()),
                remoteClaims = listOf(remoteClaim.toManifest()),
                vouches = listOf(vouch.toManifest()),
                sponsorships = listOf(sponsorship.toManifest()),
            ),
        )

        val restoredFriend = manifest.friends.single().toEntity()
        assertEquals("s".repeat(64), restoredFriend.sharedSecret, "the in-person scan happens once")
        assertEquals(1_700_000_500, restoredFriend.removedAt, "a tombstone is what lets a re-add work")
        assertEquals(friend, restoredFriend)

        val restoredClaim = manifest.remoteClaims.single().toEntity()
        assertEquals("3".repeat(64), restoredClaim.contentKeyHex, "without this the clip can never be opened again")
        assertEquals(remoteClaim, restoredClaim)

        assertEquals(vouch, manifest.vouches.single().toEntity())
        assertEquals(sponsorship, manifest.sponsorships.single().toEntity())
    }

    /**
     * §35 session 4, item 7b: a rename used to vanish on restore, silently
     * falling back to whatever the friend's own profile said.
     */
    @Test
    fun `a friend's rename survives the round trip`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, friends = listOf(friend.toManifest())))
            .friends.single().toEntity()

        assertEquals("Big O", restored.localName)
        assertEquals(friend, restored)
    }

    /**
     * §35 session 4, item 7a: a friend's train key arrives once, in the wrap
     * that carried it, so a restore without this row could never be opened.
     */
    @Test
    fun `a friend's train survives the round trip`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, remoteTrains = listOf(remoteTrain.toManifest())))
            .remoteTrains.single().toEntity()

        assertEquals("2".repeat(64), restored.contentKeyHex, "the key arrives once")
        assertEquals(remoteTrain, restored)
    }

    /**
     * §35 session 4, item 7c: without the tombstone, a restore could bring a
     * deleted game straight back the moment a relay re-delivered it.
     */
    @Test
    fun `a game's tombstone survives the round trip`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, deletedGames = listOf(deletedGame.toManifest())))
            .deletedGames.single().toEntity()

        assertEquals(deletedGame, restored)
    }

    @Test
    fun `a saved tutorial link survives the round trip, with whether it was shared`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, tutorialLinks = listOf(tutorialLink.toManifest())))
            .tutorialLinks.single().toEntity()

        assertEquals(tutorialLink, restored)
        assertTrue(restored.shared)
    }

    @Test
    fun `a restored tutorial link is always the rider's own, whatever the file says`() {
        val tampered = tutorialLink.toManifest().toEntity()
        assertEquals("", tampered.fromPubkey)
    }

    @Test
    fun `an uploaded tutorial survives the round trip, blob and key included`() {
        val restored = roundTrip(ScrapbookManifest(exportedAt = 1, tutorialVideos = listOf(tutorialVideo.toManifest())))
            .tutorialVideos.single()

        assertEquals(tutorialVideo.copy(filePath = "/elsewhere/vid-1.mp4"), restored.toEntity("/elsewhere/vid-1.mp4"))
        assertEquals(tutorialVideo.contentKey, restored.contentKey, "the key travels, as a Friends clip's does")
    }

    @Test
    fun `a backup from before uploaded tutorials reads, with none`() {
        val v11 = """{"schemaVersion": 11, "exportedAt": 1}"""

        assertTrue(json.decodeFromString(ScrapbookManifest.serializer(), v11).tutorialVideos.isEmpty())
    }

    @Test
    fun `a backup from before tutorial links reads, with none`() {
        val v7 = """{"schemaVersion": 7, "exportedAt": 1}"""

        assertTrue(json.decodeFromString(ScrapbookManifest.serializer(), v7).tutorialLinks.isEmpty())
    }

    private val line = LineEntity(
        id = "line-1",
        sport = "skate",
        sourceVideoId = "source-1",
        spotId = "spot-1",
        sessionId = "session-1",
        createdAt = 1_700_000_900,
    )

    private val lineSegment = LineSegmentEntity(
        id = "line-seg-1",
        lineId = "line-1",
        idx = 1,
        startMs = 4_000,
        endMs = 7_500,
        trickId = "kickflip",
        contextId = "rail",
        modifierIds = "fakie,switch",
        outcome = "BAIL",
        claimId = "claim-1",
        clipId = "clip-1",
        lastError = "the cut failed",
    )

    @Test
    fun `the filmer's turn on a line and a train survives the round trip`() {
        val turnedLine = line.copy(rotation = 270)
        val turnedTrain = train.copy(rotation = 90)
        val back = roundTrip(
            ScrapbookManifest(exportedAt = 1, lines = listOf(turnedLine.toManifest()), trains = listOf(turnedTrain.toManifest())),
        )

        assertEquals(turnedLine, back.lines.single().toEntity())
        assertEquals(turnedTrain, back.trains.single().toEntity())
    }

    @Test
    fun `a line and its tricks survive the round trip, each with its own obstacle`() {
        val manifest = ScrapbookManifest(
            exportedAt = 1,
            lines = listOf(line.toManifest()),
            lineSegments = listOf(lineSegment.toManifest(), lineSegment.copy(id = "line-seg-2", idx = 0, contextId = "stairs").toManifest()),
        )
        val back = roundTrip(manifest)

        assertEquals(line, back.lines.single().toEntity())
        assertEquals(
            listOf(lineSegment, lineSegment.copy(id = "line-seg-2", idx = 0, contextId = "stairs")),
            back.lineSegments.map { it.toEntity() },
        )
    }

    @Test
    fun `a claim keeps the line it is a trick of`() {
        val claim = claim.copy(lineId = "line-1")

        assertEquals("line-1", roundTrip(ScrapbookManifest(exportedAt = 1, claims = listOf(claim.toManifest()))).claims.single().lineId)
    }

    @Test
    fun `a backup from before lines reads, with none and with claims that are part of none`() {
        val v9 = """{"schemaVersion": 9, "exportedAt": 1}"""
        val parsed = json.decodeFromString(ScrapbookManifest.serializer(), v9)

        assertTrue(parsed.lines.isEmpty())
        assertTrue(parsed.lineSegments.isEmpty())
    }

    @Test
    fun `the manifest carries every column a line and a line's trick have`() {
        assertEquals(columnsOf(LineEntity::class.java), columnsOf(ManifestLine::class.java))
        assertEquals(
            columnsOf(LineSegmentEntity::class.java) - "idx" + "index",
            columnsOf(ManifestLineSegment::class.java),
        )
    }

    @Test
    fun `a version 2 backup reads, with the friends door simply absent`() {
        val v2 = """
            {
              "schemaVersion": 2,
              "exportedAt": 1700000000,
              "spots": [{"id": "spot-1", "name": "Stockwell", "precision": 7}]
            }
        """.trimIndent()
        val manifest = json.decodeFromString(ScrapbookManifest.serializer(), v2)

        assertEquals(2, manifest.schemaVersion)
        assertTrue(manifest.friends.isEmpty())
        assertTrue(manifest.remoteClaims.isEmpty())
        assertTrue(manifest.vouches.isEmpty())
        assertTrue(manifest.sponsorships.isEmpty())
        val spot = manifest.spots.single().toEntity()
        assertEquals("Stockwell", spot.name)
        assertEquals("park", spot.kind, "a spot from before kinds existed reads as the default, not as a crash")
        assertTrue(!spot.editedLocally)
    }

    @Test
    fun `an answered offer and who was at a session survive the round trip`() {
        val offer = ClipOfferEntity(
            id = "offer-1",
            filmerPubkey = "b".repeat(64),
            sport = "skate",
            trickId = "kickflip",
            contextId = "ledge",
            modifierIds = "",
            label = "Kickflip",
            performed = "2026-09-01",
            spotId = "spot-1",
            trainId = "train-1",
            startMs = 0,
            endMs = 3_000,
            blobHash = "9".repeat(64),
            blobUrl = "https://blossom.example/9.blob",
            imageUrl = null,
            contentKeyHex = "8".repeat(64),
            chunkSize = null,
            caption = "",
            state = "ACCEPTED",
            createdAt = 1_700_000_000,
            receivedAt = 1_700_000_001,
            claimId = "claim-1",
            stickerPath = "/cache/offer-1-sticker.jpg",
        )
        val attendee = SessionAttendeeEntity(
            sessionId = "session-1",
            pubkey = "b".repeat(64),
            addedAt = 1_700_000_300,
        )

        val manifest = roundTrip(
            ScrapbookManifest(
                exportedAt = 1,
                clipOffers = listOf(offer.toManifest()),
                sessionAttendees = listOf(attendee.toManifest()),
            ),
        )

        val restored = manifest.clipOffers.single().toEntity()
        assertEquals("ACCEPTED", restored.state, "the answer the rider gave is the point of carrying the row")
        assertEquals("8".repeat(64), restored.contentKeyHex, "the key that opens the blob arrives once")
        assertEquals(offer.copy(stickerPath = null), restored)
        assertNull(restored.stickerPath, "the decrypted sticker is a cache file and is not in the zip")
        assertEquals(attendee, manifest.sessionAttendees.single().toEntity())
    }

    /**
     * §42: an accepted whole-train offer's clip is the whole train with the
     * claim a range inside it, and the offer and a friend's train keep their
     * chapters. All three have to survive a restore, or the player loses the
     * banners and the claim opens at the start of somebody else's trick.
     */
    @Test
    fun `a whole-train clip, its offer and a friend's train keep their chapters and range`() {
        val chapters = """["0|4000|Ada|ollie","4000|8000|Bo|kickflip"]"""
        val clip = ClipEntity(
            id = "clip-1",
            sourceVideoId = "source-1",
            trimStartMs = 4_000,
            trimEndMs = 8_000,
            filePath = "/scrapbook/clips/clip-1.mp4",
            thumbnailPath = "/scrapbook/thumbs/clip-1.jpg",
            stickerFrameMs = 6_000,
            stickerCropX = 0.2f,
            stickerCropY = 0.2f,
            stickerCropSize = 0.6f,
            sha256 = "c".repeat(64),
            createdAt = 1,
            fileStartMs = 4_000,
            chapters = chapters,
        )
        val offer = ClipOfferEntity(
            id = "offer-1",
            filmerPubkey = "b".repeat(64),
            sport = "skate",
            trickId = "kickflip",
            contextId = "flat",
            modifierIds = "",
            label = "Kickflip",
            performed = "2026-09-24",
            spotId = null,
            trainId = "train-1",
            startMs = 4_000,
            endMs = 8_000,
            blobHash = "9".repeat(64),
            blobUrl = "https://blossom.example/9",
            imageUrl = null,
            contentKeyHex = "8".repeat(64),
            chunkSize = null,
            caption = "",
            state = "ACCEPTED",
            createdAt = 1,
            receivedAt = 2,
            claimId = "claim-1",
            chapters = chapters,
        )
        val manifest = roundTrip(
            ScrapbookManifest(
                exportedAt = 1,
                clips = listOf(clip.toManifest()),
                clipOffers = listOf(offer.toManifest()),
                remoteTrains = listOf(remoteTrain.copy(chapters = chapters).toManifest()),
            ),
        )

        // Paths are re-derived by the importer for its own install; every
        // other column, the two new ones included, comes back as it went.
        val restoredClip = manifest.clips.single()
        assertEquals(clip.toManifest(), restoredClip)
        assertEquals(4_000, restoredClip.fileStartMs)
        assertEquals(chapters, restoredClip.chapters)
        assertEquals(offer, manifest.clipOffers.single().toEntity())
        assertEquals(chapters, manifest.remoteTrains.single().toEntity().chapters)
    }

    @Test
    fun `a version 6 clip reads as an ordinary clip whose file is the claim`() {
        val v6 = """
            {"schemaVersion":6,"exportedAt":1,"clips":[{"id":"clip-1","sourceVideoId":"s","trimStartMs":0,
             "trimEndMs":3000,"stickerFrameMs":1500,"stickerCropX":0.2,"stickerCropY":0.2,"stickerCropSize":0.6,
             "sha256":"cc","createdAt":1}]}
        """.trimIndent()
        val clip = json.decodeFromString(ScrapbookManifest.serializer(), v6).clips.single()
        assertNull(clip.fileStartMs)
        assertNull(clip.chapters)
    }

    @Test
    fun `a version 4 backup reads, with the offers inbox simply absent`() {
        val v4 = """
            {
              "schemaVersion": 4,
              "exportedAt": 1700000000,
              "spots": [{"id": "spot-1", "name": "Stockwell", "precision": 7}]
            }
        """.trimIndent()
        val manifest = json.decodeFromString(ScrapbookManifest.serializer(), v4)

        assertEquals(4, manifest.schemaVersion)
        assertTrue(manifest.clipOffers.isEmpty())
        assertTrue(manifest.sessionAttendees.isEmpty())
    }

    @Test
    fun `a version 3 backup reads, with the game of SKATE simply absent`() {
        val v3 = """
            {
              "schemaVersion": 3,
              "exportedAt": 1700000000,
              "spots": [{"id": "spot-1", "name": "Stockwell", "precision": 7}]
            }
        """.trimIndent()
        val manifest = json.decodeFromString(ScrapbookManifest.serializer(), v3)

        assertEquals(3, manifest.schemaVersion)
        assertTrue(manifest.games.isEmpty())
        assertTrue(manifest.gameMoves.isEmpty())
        assertTrue(manifest.gameAngleRequests.isEmpty())
    }

    @Test
    fun `a version 5 backup reads, with a friend's trains, their rename and any tombstone simply absent`() {
        val v5 = """
            {
              "schemaVersion": 5,
              "exportedAt": 1700000000,
              "friends": [{
                "pubkey": "${"b".repeat(64)}", "addedAt": 1700000000, "source": "QR"
              }],
              "games": [{
                "id": "game-1", "challengerPubkey": "${"b".repeat(64)}",
                "opponentPubkey": "${"c".repeat(64)}", "sport": "skate", "letters": "S",
                "tries": 3, "mode": "any", "createdAt": 1700000000, "receivedAt": 1700000000000,
                "mine": true
              }]
            }
        """.trimIndent()
        val manifest = json.decodeFromString(ScrapbookManifest.serializer(), v5)

        assertEquals(5, manifest.schemaVersion)
        assertTrue(manifest.remoteTrains.isEmpty())
        assertTrue(manifest.deletedGames.isEmpty())
        assertEquals(null, manifest.friends.single().toEntity().localName)
        assertEquals(null, manifest.games.single().toEntity().leftByPubkey, "absent reads as nobody having left")
    }

    @Test
    fun `the manifest carries every column a friend has`() {
        assertEquals(columnsOf(FriendEntity::class.java), columnsOf(ManifestFriend::class.java))
    }

    @Test
    fun `the manifest carries every column a game has`() {
        assertEquals(columnsOf(GameEntity::class.java), columnsOf(ManifestGame::class.java))
    }

    @Test
    fun `the manifest carries every column a friend's train has`() {
        assertEquals(columnsOf(RemoteTrainEntity::class.java), columnsOf(ManifestRemoteTrain::class.java))
    }

    @Test
    fun `the manifest carries every column a tutorial link has, bar the sender, who is never exported`() {
        assertEquals(
            columnsOf(TutorialLinkEntity::class.java) - "fromPubkey",
            columnsOf(ManifestTutorialLink::class.java),
        )
    }

    @Test
    fun `the manifest carries every column an uploaded tutorial has, bar the three it must not`() {
        assertEquals(
            columnsOf(TutorialVideoEntity::class.java) - setOf("fromPubkey", "workedAt", "filePath"),
            columnsOf(ManifestTutorialVideo::class.java),
        )
    }

    @Test
    fun `the manifest carries every column a deleted-game tombstone has`() {
        assertEquals(columnsOf(DeletedGameEntity::class.java), columnsOf(ManifestDeletedGame::class.java))
    }
    @Test
    fun `Nostr note fields restore and old manifests default off`() {
        val encoded = json.encodeToString(ManifestClaim.serializer(), claim.toManifest())
        val restored = json.decodeFromString(ManifestClaim.serializer(), encoded).toEntity()
        assertTrue(restored.postToNostrFeed)
        assertEquals("5".repeat(64), restored.noteEventId)
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(encoded) as kotlinx.serialization.json.JsonObject
        val legacy = kotlinx.serialization.json.JsonObject(parsed.filterKeys { it !in setOf("postToNostrFeed", "noteEventId") }).toString()
        val old = json.decodeFromString(ManifestClaim.serializer(), legacy).toEntity()
        assertEquals(false, old.postToNostrFeed); assertNull(old.noteEventId)
    }

}
