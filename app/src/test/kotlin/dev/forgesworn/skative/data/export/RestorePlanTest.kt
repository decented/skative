package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A backup zip can be truncated, hand-edited, or written by an older build.
 * The plan decides what of it can be inserted without leaving the scrapbook
 * with rows pointing at nothing.
 */
class RestorePlanTest {

    private fun sourceVideo(id: String) = ManifestSourceVideo(
        id = id,
        sha256 = "a".repeat(64),
        capturedAt = 1,
        durationMs = 1,
        width = 1,
        height = 1,
    )

    private fun clip(id: String, sourceVideoId: String) = ManifestClip(
        id = id,
        sourceVideoId = sourceVideoId,
        trimStartMs = 0,
        trimEndMs = 1,
        stickerFrameMs = 0,
        stickerCropX = 0f,
        stickerCropY = 0f,
        stickerCropSize = 0.6f,
        sha256 = "b".repeat(64),
        createdAt = 1,
    )

    private fun session(id: String) = ManifestSession(id = id, date = "2026-09-05", createdAt = 1)

    private fun claim(id: String, clipId: String, sessionId: String) = ManifestClaim(
        id = id,
        sport = "skate",
        trickId = "kickflip",
        contextId = "flat",
        modifierIds = "",
        variantKey = "skate|kickflip|flat|",
        label = "Kickflip",
        clipId = clipId,
        sessionId = sessionId,
        performedAt = 1,
        claimedAt = 1,
        visibility = "PRIVATE",
        outcome = "LANDED",
    )

    private fun manifest(
        sourceVideos: List<ManifestSourceVideo> = listOf(sourceVideo("src-1")),
        clips: List<ManifestClip> = listOf(clip("clip-1", "src-1")),
        sessions: List<ManifestSession> = listOf(session("session-1")),
        claims: List<ManifestClaim> = listOf(claim("claim-1", "clip-1", "session-1")),
    ) = ScrapbookManifest(
        exportedAt = 1,
        sourceVideos = sourceVideos,
        clips = clips,
        sessions = sessions,
        claims = claims,
    )

    @Test
    fun `a whole manifest is restored when everything it references is there`() {
        val plan = RestorePlan.of(manifest(), RestorePlan.Existing())

        assertEquals(listOf("clip-1"), plan.clips.map { it.id })
        assertEquals(listOf("claim-1"), plan.claims.map { it.id })
        assertEquals(setOf("clip-1"), plan.newClipIds)
        assertEquals(0, plan.skippedClips)
        assertEquals(0, plan.skippedClaims)
    }

    /** Review 0.5.2: a merge must not bring back a claim the rider deleted since the backup. */
    @Test
    fun `a claim the rider deleted on this device is skipped and counted as such`() {
        val plan = RestorePlan.of(
            manifest(claims = listOf(claim("claim-1", "clip-1", "session-1"), claim("claim-2", "clip-1", "session-1"))),
            RestorePlan.Existing(deletedClaims = setOf("claim-1")),
        )

        assertEquals(listOf("claim-2"), plan.newClaims.map { it.id })
        assertEquals(1, plan.skippedDeletedClaims)
        assertEquals(0, plan.skippedClaims, "not a claim with something missing")
    }

    @Test
    fun `a clip whose source video is not in the manifest or on the device is dropped`() {
        val plan = RestorePlan.of(
            manifest(clips = listOf(clip("clip-1", "src-1"), clip("clip-2", "src-missing"))),
            RestorePlan.Existing(),
        )

        assertEquals(listOf("clip-1"), plan.clips.map { it.id })
        assertEquals(1, plan.skippedClips)
    }

    @Test
    fun `a clip whose source video is already on the device is kept`() {
        val plan = RestorePlan.of(
            manifest(sourceVideos = emptyList()),
            RestorePlan.Existing(sourceVideos = setOf("src-1")),
        )

        assertEquals(listOf("clip-1"), plan.clips.map { it.id })
        assertEquals(0, plan.skippedClips)
    }

    @Test
    fun `a claim whose clip was dropped is dropped with it`() {
        val plan = RestorePlan.of(
            manifest(clips = emptyList(), sourceVideos = emptyList()),
            RestorePlan.Existing(),
        )

        assertTrue(plan.claims.isEmpty())
        assertEquals(1, plan.skippedClaims)
    }

    @Test
    fun `a claim whose session is missing is dropped`() {
        val plan = RestorePlan.of(manifest(sessions = emptyList()), RestorePlan.Existing())

        assertTrue(plan.claims.isEmpty())
        assertEquals(1, plan.skippedClaims)
    }

    @Test
    fun `rows already on the device are not counted as new`() {
        val plan = RestorePlan.of(
            manifest(),
            RestorePlan.Existing(
                sourceVideos = setOf("src-1"),
                clips = setOf("clip-1"),
                sessions = setOf("session-1"),
                claims = setOf("claim-1"),
            ),
        )

        assertTrue(plan.newClipIds.isEmpty())
        assertTrue(plan.newSourceVideos.isEmpty())
        assertTrue(plan.newClaims.isEmpty())
        // Still referentially sound, so nothing counts as skipped.
        assertEquals(0, plan.skippedClips)
        assertEquals(0, plan.skippedClaims)
    }

    private fun spot(id: String, editedLocally: Boolean, updatedAt: Long) = ManifestSpot(
        id = id,
        name = "Flo Skatepark",
        precision = 5,
        updatedAt = updatedAt,
        seedVersion = 3,
        editedLocally = editedLocally,
    )

    @Test
    fun `a backup's edited seeded spot replaces the pristine seed row this install just wrote`() {
        val plan = RestorePlan.of(
            manifest().copy(spots = listOf(spot("flo-derby", editedLocally = true, updatedAt = 100))),
            RestorePlan.Existing(
                spots = mapOf(
                    "flo-derby" to RestorePlan.ExistingSpot(editedLocally = false, updatedAt = 0),
                ),
            ),
        )

        assertEquals(listOf("flo-derby"), plan.newSpots.map { it.id })
    }

    @Test
    fun `a backup's unedited seeded spot does not replace the seed row`() {
        val plan = RestorePlan.of(
            manifest().copy(spots = listOf(spot("flo-derby", editedLocally = false, updatedAt = 100))),
            RestorePlan.Existing(
                spots = mapOf(
                    "flo-derby" to RestorePlan.ExistingSpot(editedLocally = false, updatedAt = 0),
                ),
            ),
        )

        assertTrue(plan.newSpots.isEmpty())
    }

    @Test
    fun `an edit made on this device survives an older backup, and loses to a newer one`() {
        val here = RestorePlan.Existing(
            spots = mapOf("flo-derby" to RestorePlan.ExistingSpot(editedLocally = true, updatedAt = 200)),
        )

        val older = RestorePlan.of(
            manifest().copy(spots = listOf(spot("flo-derby", editedLocally = true, updatedAt = 100))),
            here,
        )
        assertTrue(older.newSpots.isEmpty(), "the row this install is using is the one the rider edited last")

        val newer = RestorePlan.of(
            manifest().copy(spots = listOf(spot("flo-derby", editedLocally = true, updatedAt = 300))),
            here,
        )
        assertEquals(listOf("flo-derby"), newer.newSpots.map { it.id })
    }

    @Test
    fun `a spot the device has never seen comes back whether it was edited or not`() {
        val plan = RestorePlan.of(
            manifest().copy(spots = listOf(spot("bank-behind-tesco", editedLocally = false, updatedAt = 0))),
            RestorePlan.Existing(),
        )

        assertEquals(listOf("bank-behind-tesco"), plan.newSpots.map { it.id })
    }

    @Test
    fun `a claim whose sport, outcome or visibility the build does not know is not inserted`() {
        val unknowns = listOf(
            claim("claim-sport", "clip-1", "session-1").copy(sport = "unicycle"),
            claim("claim-outcome", "clip-1", "session-1").copy(outcome = "SEND_IT"),
            claim("claim-visibility", "clip-1", "session-1").copy(visibility = "EVERYONE"),
        )

        val plan = RestorePlan.of(
            manifest(claims = unknowns + claim("claim-1", "clip-1", "session-1")),
            RestorePlan.Existing(),
        )

        assertEquals(listOf("claim-1"), plan.newClaims.map { it.id })
        assertEquals(3, plan.skippedClaims, "the restore has to be able to say what it left out")
    }

    @Test
    fun `a new clip whose media never arrived takes its claims with it`() {
        val plan = RestorePlan.of(manifest(), RestorePlan.Existing())
        val landed = plan.withArrivedMedia(emptySet())

        assertTrue(landed.newClips.isEmpty())
        assertTrue(landed.newClaims.isEmpty())
        assertEquals(1, landed.skippedClips)
        assertEquals(1, landed.skippedClaims)
    }

    @Test
    fun `a new clip whose media did arrive is kept`() {
        val landed = RestorePlan.of(manifest(), RestorePlan.Existing()).withArrivedMedia(setOf("clip-1"))

        assertEquals(listOf("clip-1"), landed.newClips.map { it.id })
        assertEquals(listOf("claim-1"), landed.newClaims.map { it.id })
        assertEquals(0, landed.skippedClips)
    }
}

/**
 * Trains, on the way back in (§15, review round 2).
 *
 * The same referential rule the rest of the plan uses: a train needs the
 * source video and session it names, a segment needs its train. A train row
 * pointing at nothing draws a chapter bar over a video that is not there.
 */
class RestoreTrainsTest {

    private fun manifest(
        trains: List<ManifestTrain> = emptyList(),
        segments: List<ManifestTrainSegment> = emptyList(),
        sourceVideos: List<ManifestSourceVideo> = emptyList(),
        sessions: List<ManifestSession> = emptyList(),
    ) = ScrapbookManifest(
        exportedAt = 1,
        sourceVideos = sourceVideos,
        sessions = sessions,
        trains = trains,
        trainSegments = segments,
    )

    private fun sourceVideo(id: String) =
        ManifestSourceVideo(id = id, sha256 = "a".repeat(64), durationMs = 1, width = 1, height = 1)

    private fun session(id: String) = ManifestSession(id = id, date = "2026-09-07", createdAt = 1)

    private fun train(id: String, sourceVideoId: String, sessionId: String) = ManifestTrain(
        id = id,
        sourceVideoId = sourceVideoId,
        sport = "skate",
        contextId = "ledge",
        sessionId = sessionId,
        createdAt = 1,
    )

    private fun segment(id: String, trainId: String) = ManifestTrainSegment(
        id = id,
        trainId = trainId,
        startMs = 0,
        endMs = 1_000,
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "",
        outcome = "LANDED",
        state = "OWN",
    )

    @Test
    fun `a train with its source video and session comes back`() {
        val plan = RestorePlan.of(
            manifest(
                trains = listOf(train("t1", "sv1", "s1")),
                segments = listOf(segment("seg1", "t1")),
                sourceVideos = listOf(sourceVideo("sv1")),
                sessions = listOf(session("s1")),
            ),
            RestorePlan.Existing(),
        )
        assertEquals(1, plan.newTrains.size)
        assertEquals(1, plan.newTrainSegments.size)
    }

    @Test
    fun `a train whose source video is missing is dropped, and its segments with it`() {
        val plan = RestorePlan.of(
            manifest(
                trains = listOf(train("t1", "gone", "s1")),
                segments = listOf(segment("seg1", "t1")),
                sessions = listOf(session("s1")),
            ),
            RestorePlan.Existing(),
        )
        assertEquals(0, plan.newTrains.size)
        assertEquals(0, plan.newTrainSegments.size)
        assertEquals(1, plan.skippedTrains)
    }

    @Test
    fun `a segment naming no train is not a segment`() {
        val plan = RestorePlan.of(
            manifest(
                segments = listOf(segment("seg1", "nowhere")),
                sourceVideos = listOf(sourceVideo("sv1")),
                sessions = listOf(session("s1")),
            ),
            RestorePlan.Existing(),
        )
        assertEquals(0, plan.newTrainSegments.size)
    }

    @Test
    fun `a train already on the device is not added twice`() {
        val plan = RestorePlan.of(
            manifest(
                trains = listOf(train("t1", "sv1", "s1")),
                sourceVideos = listOf(sourceVideo("sv1")),
                sessions = listOf(session("s1")),
            ),
            RestorePlan.Existing(trains = setOf("t1")),
        )
        assertEquals(0, plan.newTrains.size)
    }

    @Test
    fun `a train pointing at a clip that never arrived comes back with no clip`() {
        val clip = ManifestClip(
            id = "clip-1",
            sourceVideoId = "sv1",
            trimStartMs = 0,
            trimEndMs = 1,
            stickerFrameMs = 0,
            stickerCropX = 0f,
            stickerCropY = 0f,
            stickerCropSize = 0.6f,
            sha256 = "b".repeat(64),
            createdAt = 1,
        )
        val plan = RestorePlan.of(
            manifest(
                trains = listOf(train("t1", "sv1", "s1").copy(clipId = "clip-1")),
                segments = listOf(segment("seg1", "t1").copy(clipId = "clip-1")),
                sourceVideos = listOf(sourceVideo("sv1")),
                sessions = listOf(session("s1")),
            ).copy(clips = listOf(clip)),
            RestorePlan.Existing(),
        )

        val landed = plan.withArrivedMedia(emptySet())

        assertEquals(null, landed.newTrains.single().clipId, "no chapter bar over a video that is not there")
        assertEquals(null, landed.newTrainSegments.single().clipId)
    }
}

/**
 * A game of SKATE by post, on the way back in (§19).
 *
 * `GameDao.all`, `GameMoveDao.all` and `GameAngleRequestDao.all` were each
 * "for the export" and read by nothing until now -- the same rule
 * [RestoreTrainsTest] holds trains to: a move or an angle request naming no
 * game in the manifest and none on the device is not restored.
 */
class RestoreGamesTest {

    private fun manifest(
        games: List<ManifestGame> = emptyList(),
        moves: List<ManifestGameMove> = emptyList(),
        angleRequests: List<ManifestGameAngleRequest> = emptyList(),
        deletedGames: List<ManifestDeletedGame> = emptyList(),
    ) = ScrapbookManifest(
        exportedAt = 1,
        games = games,
        gameMoves = moves,
        gameAngleRequests = angleRequests,
        deletedGames = deletedGames,
    )

    private fun game(id: String) = ManifestGame(
        id = id,
        challengerPubkey = "b".repeat(64),
        opponentPubkey = "c".repeat(64),
        sport = "skate",
        letters = "SKATE",
        tries = 3,
        mode = "any",
        createdAt = 1,
        receivedAt = 1,
        mine = true,
    )

    private fun move(gameId: String, claimAddress: String, index: Int) = ManifestGameMove(
        gameId = gameId,
        claimAddress = claimAddress,
        moveIndex = index,
        riderPubkey = "b".repeat(64),
        role = "set",
        mode = "collection",
        sport = "skate",
        trickId = "kickflip",
        contextId = "ledge",
        modifierIds = "",
        label = "Kickflip",
        outcome = "landed",
        createdAt = 1,
    )

    private fun angleRequest(gameId: String, index: Int) =
        ManifestGameAngleRequest(gameId = gameId, moveIndex = index, askerPubkey = "c".repeat(64), createdAt = 1)

    private fun deletedGame(gameId: String) = ManifestDeletedGame(gameId = gameId, deletedAt = 1)

    @Test
    fun `a game with its move and its angle request comes back`() {
        val plan = RestorePlan.of(
            manifest(
                games = listOf(game("g1")),
                moves = listOf(move("g1", "30580:${"b".repeat(64)}:claim-1", 0)),
                angleRequests = listOf(angleRequest("g1", 0)),
            ),
            RestorePlan.Existing(),
        )
        assertEquals(1, plan.newGames.size)
        assertEquals(1, plan.newGameMoves.size)
        assertEquals(1, plan.newGameAngleRequests.size)
    }

    @Test
    fun `a move naming no game is not restored`() {
        val plan = RestorePlan.of(
            manifest(moves = listOf(move("nowhere", "30580:${"b".repeat(64)}:claim-1", 0))),
            RestorePlan.Existing(),
        )
        assertEquals(0, plan.newGameMoves.size)
    }

    @Test
    fun `an angle request naming no game is not restored`() {
        val plan = RestorePlan.of(
            manifest(angleRequests = listOf(angleRequest("nowhere", 0))),
            RestorePlan.Existing(),
        )
        assertEquals(0, plan.newGameAngleRequests.size)
    }

    @Test
    fun `a move naming a game already on the device comes back`() {
        val plan = RestorePlan.of(
            manifest(moves = listOf(move("g1", "30580:${"b".repeat(64)}:claim-1", 0))),
            RestorePlan.Existing(games = setOf("g1")),
        )
        assertEquals(1, plan.newGameMoves.size)
    }

    @Test
    fun `a game already on the device is not added twice`() {
        val plan = RestorePlan.of(
            manifest(games = listOf(game("g1"))),
            RestorePlan.Existing(games = setOf("g1")),
        )
        assertEquals(0, plan.newGames.size)
    }

    @Test
    fun `a move already on the device, at its own gameId and claimAddress, is not added twice`() {
        val address = "30580:${"b".repeat(64)}:claim-1"
        val plan = RestorePlan.of(
            manifest(games = listOf(game("g1")), moves = listOf(move("g1", address, 0))),
            RestorePlan.Existing(gameMoves = setOf(RestorePlan.gameMoveKey("g1", address))),
        )
        assertEquals(0, plan.newGameMoves.size)
    }

    /**
     * §35 session 4, item 7c: a game this device already deleted must not
     * come back just because an older backup's copy of it still has the row.
     */
    @Test
    fun `a game already tombstoned on this device is not restored, moves and all`() {
        val plan = RestorePlan.of(
            manifest(
                games = listOf(game("g1")),
                moves = listOf(move("g1", "30580:${"b".repeat(64)}:claim-1", 0)),
                angleRequests = listOf(angleRequest("g1", 0)),
            ),
            RestorePlan.Existing(deletedGames = setOf("g1")),
        )
        assertEquals(0, plan.newGames.size)
        assertEquals(0, plan.newGameMoves.size)
        assertEquals(0, plan.newGameAngleRequests.size)
    }

    /** The same, when the tombstone travels in the very backup being restored. */
    @Test
    fun `a game tombstoned by the backup itself is not restored`() {
        val plan = RestorePlan.of(
            manifest(
                games = listOf(game("g1")),
                deletedGames = listOf(deletedGame("g1")),
            ),
            RestorePlan.Existing(),
        )
        assertEquals(0, plan.newGames.size)
    }

    @Test
    fun `a tombstone the backup carries is added`() {
        val plan = RestorePlan.of(manifest(deletedGames = listOf(deletedGame("g1"))), RestorePlan.Existing())
        assertEquals(1, plan.newDeletedGames.size)
    }

    @Test
    fun `a tombstone already on the device is not added twice`() {
        val plan = RestorePlan.of(
            manifest(deletedGames = listOf(deletedGame("g1"))),
            RestorePlan.Existing(deletedGames = setOf("g1")),
        )
        assertEquals(0, plan.newDeletedGames.size)
    }
}


/** §32: the rider's own saved YouTube links come back from a backup, cleaned again. */
class RestoreTutorialLinksTest {

    private fun link(
        id: String = "t1",
        url: String = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
        sport: String = "skate",
        title: String = "How to ollie",
    ) = ManifestTutorialLink(
        id = id, ownerPubkey = "a".repeat(64), url = url, kind = "VIDEO", title = title, sport = sport,
        trickId = "ollie", contextId = "flat", modifierIds = "", shared = false, createdAt = 1, updatedAt = 1,
    )

    private fun plan(vararg links: ManifestTutorialLink, existing: RestorePlan.Existing = RestorePlan.Existing()) =
        RestorePlan.of(ScrapbookManifest(exportedAt = 1, tutorialLinks = links.toList()), existing)

    @Test
    fun `a saved link comes back`() {
        assertEquals(listOf("t1"), plan(link()).newTutorialLinks.map { it.id })
    }

    @Test
    fun `a url in the file is cleaned again, and one that is refused is not restored`() {
        val plan = plan(
            link(id = "ok", url = "http://youtu.be/dQw4w9WgXcQ?si=tracker&t=1m30s"),
            link(id = "evil", url = "https://evil.example/watch?v=dQw4w9WgXcQ"),
            link(id = "scheme", url = "javascript:alert(1)"),
        )

        assertEquals(listOf("ok"), plan.newTutorialLinks.map { it.id })
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90", plan.newTutorialLinks.single().url)
    }

    @Test
    fun `a link in a sport this build does not know is not restored`() {
        assertEquals(emptyList(), plan(link(sport = "quidditch")).newTutorialLinks)
    }

    @Test
    fun `a playlist keeps its kind`() {
        val restored = plan(link(url = "https://www.youtube.com/playlist?list=PLabcdefghij")).newTutorialLinks.single()

        assertEquals("PLAYLIST", restored.kind)
    }

    @Test
    fun `a row whose id or variant would make a rumor nobody accepts is not restored`() {
        val plan = plan(
            link(id = "ok"),
            link(id = "has,comma"),
            link(id = "has|bar"),
            link(id = "x".repeat(65)),
            link(id = "blank-trick").copy(trickId = ""),
            link(id = "bad-context").copy(contextId = "fl,at"),
            link(id = "bad-modifier").copy(modifierIds = "fakie,a|b"),
        )

        assertEquals(listOf("ok"), plan.newTutorialLinks.map { it.id })
    }

    @Test
    fun `an owner that is not a pubkey is not restored`() {
        assertEquals(emptyList(), plan(link().copy(ownerPubkey = "somebody")).newTutorialLinks)
        assertEquals(emptyList(), plan(link().copy(ownerPubkey = "A".repeat(64))).newTutorialLinks)
    }

    @Test
    fun `times are held to a day past now, and an update is never before its save`() {
        val now = 1_760_000_000L
        val far = link().copy(createdAt = now + 90 * 86_400L, updatedAt = now + 90 * 86_400L)
        val backwards = link().copy(createdAt = 500, updatedAt = 100)
        val negative = link().copy(createdAt = -5, updatedAt = -1)

        val kept = listOf(far, backwards, negative).map { RestorePlan.readable(it, now)!! }

        assertEquals(now + 86_400, kept[0].createdAt)
        assertEquals(now + 86_400, kept[0].updatedAt)
        assertEquals(500, kept[1].createdAt)
        assertEquals(500, kept[1].updatedAt, "never earlier than the save it updates")
        assertEquals(0, kept[2].createdAt)
        assertEquals(0, kept[2].updatedAt)
    }

    @Test
    fun `a link already here keeps the row it has`() {
        val existing = RestorePlan.Existing(tutorialLinks = setOf(RestorePlan.tutorialLinkKey("a".repeat(64), "t1")))

        assertEquals(emptyList(), plan(link(), existing = existing).newTutorialLinks)
    }
}

/** §25o: a rider's lines come back from a backup, and only where what they point at is there. */
class RestoreLinesTest {

    private val source = ManifestSourceVideo(id = "src-1", sha256 = "a".repeat(64), durationMs = 9_000, width = 1, height = 1)
    private val session = ManifestSession(id = "session-1", date = "2026-09-05", createdAt = 1)

    private fun clip(id: String) = ManifestClip(
        id = id, sourceVideoId = "src-1", trimStartMs = 0, trimEndMs = 1, stickerFrameMs = 0,
        stickerCropX = 0f, stickerCropY = 0f, stickerCropSize = 0.6f, sha256 = "b".repeat(64), createdAt = 1,
    )

    private fun claim(id: String, clipId: String, lineId: String? = null) = ManifestClaim(
        id = id, sport = "skate", trickId = "ollie", contextId = "flat", modifierIds = "",
        variantKey = "skate|ollie|flat|", label = "Ollie", clipId = clipId, sessionId = "session-1",
        performedAt = 1, claimedAt = 1, visibility = "PRIVATE", outcome = "LANDED", lineId = lineId,
    )

    private fun line(id: String = "line-1", sport: String = "skate", sourceVideoId: String = "src-1") = ManifestLine(
        id = id, sport = sport, sourceVideoId = sourceVideoId, sessionId = "session-1", createdAt = 1,
    )

    private fun segment(id: String, lineId: String = "line-1", index: Int = 0, claimId: String? = null, clipId: String? = null) =
        ManifestLineSegment(
            id = id, lineId = lineId, index = index, startMs = index * 2_000L, endMs = index * 2_000L + 1_500,
            trickId = "ollie", contextId = "flat", modifierIds = "", outcome = "LANDED", claimId = claimId, clipId = clipId,
        )

    private fun manifest(
        lines: List<ManifestLine> = listOf(line()),
        segments: List<ManifestLineSegment> = listOf(
            segment("s0", claimId = "claim-0", clipId = "clip-0"),
            segment("s1", index = 1, claimId = "claim-1", clipId = "clip-1"),
        ),
        claims: List<ManifestClaim> = listOf(
            claim("claim-0", "clip-0", lineId = "line-1"),
            claim("claim-1", "clip-1", lineId = "line-1"),
        ),
    ) = ScrapbookManifest(
        exportedAt = 1,
        sourceVideos = listOf(source),
        clips = listOf(clip("clip-0"), clip("clip-1")),
        sessions = listOf(session),
        claims = claims,
        lines = lines,
        lineSegments = segments,
    )

    @Test
    fun `a line and its tricks come back, and its claims still say they are part of it`() {
        val plan = RestorePlan.of(manifest(), RestorePlan.Existing())

        assertEquals(listOf("line-1"), plan.newLines.map { it.id })
        assertEquals(listOf("s0", "s1"), plan.newLineSegments.map { it.id })
        assertEquals(setOf("line-1"), plan.claims.mapNotNull { it.lineId }.toSet())
    }

    @Test
    fun `a line whose source video or session is not there is not restored, nor are its tricks`() {
        val noSource = RestorePlan.of(manifest(lines = listOf(line(sourceVideoId = "gone"))), RestorePlan.Existing())

        assertEquals(emptyList(), noSource.newLines)
        assertEquals(emptyList(), noSource.newLineSegments)
        assertEquals(emptyList(), RestorePlan.of(manifest(lines = listOf(line(sport = "quidditch"))), RestorePlan.Existing()).newLines)
    }

    @Test
    fun `a claim naming a line that was not restored is part of no line`() {
        val plan = RestorePlan.of(manifest(lines = listOf(line(sourceVideoId = "gone"))), RestorePlan.Existing())

        assertTrue(plan.claims.all { it.lineId == null })
        assertEquals(2, plan.claims.size, "the claims themselves are still the rider's")
    }

    @Test
    fun `a trick whose claim did not come back is outstanding again`() {
        val plan = RestorePlan.of(
            manifest(claims = listOf(claim("claim-0", "clip-0", lineId = "line-1"))),
            RestorePlan.Existing(),
        )

        assertEquals("claim-0", plan.newLineSegments.single { it.id == "s0" }.claimId)
        assertEquals(null, plan.newLineSegments.single { it.id == "s1" }.claimId)
    }

    @Test
    fun `a clip file that never arrived takes its trick's claim and clip links with it`() {
        val plan = RestorePlan.of(manifest(), RestorePlan.Existing()).withArrivedMedia(setOf("clip-0"))

        val s1 = plan.newLineSegments.single { it.id == "s1" }
        assertEquals(null, s1.clipId)
        assertEquals(null, s1.claimId)
        assertEquals("claim-0", plan.newLineSegments.single { it.id == "s0" }.claimId)
    }

    @Test
    fun `a line already here keeps the row it has`() {
        val plan = RestorePlan.of(
            manifest(),
            RestorePlan.Existing(lines = setOf("line-1"), lineSegments = setOf("s0")),
        )

        assertEquals(emptyList(), plan.newLines)
        assertEquals(listOf("s1"), plan.newLineSegments.map { it.id })
    }
}

/** §29a: the rider's own uploaded tutorials come back from a backup, held to what a share could carry. */
class RestoreTutorialVideosTest {

    private val hash = "c".repeat(64)
    private val key = """{"v":1,"alg":"AES-256-GCM","x":"$hash","key":"${"d".repeat(64)}","chunk":65536}"""

    private fun video(
        id: String = "v1",
        sport: String = "skate",
        title: String = "How to ollie",
        durationMs: Long = 60_000,
        blob: Boolean = true,
    ) = ManifestTutorialVideo(
        id = id, ownerPubkey = "a".repeat(64), title = title, sport = sport, trickId = "ollie", contextId = "flat",
        durationMs = durationMs, width = 720, height = 1280,
        blobHash = hash.takeIf { blob }, blobUrl = "https://blossom.example/$hash".takeIf { blob },
        contentKey = key.takeIf { blob }, blobServer = "https://upload.example".takeIf { blob }, shared = true,
        createdAt = 1, updatedAt = 1,
    )

    private fun plan(vararg videos: ManifestTutorialVideo, existing: RestorePlan.Existing = RestorePlan.Existing()) =
        RestorePlan.of(ScrapbookManifest(exportedAt = 1, tutorialVideos = videos.toList()), existing)

    @Test
    fun `an upload is restored with its blob and its key`() {
        val restored = plan(video()).newTutorialVideos.single()

        assertEquals(hash, restored.blobHash)
        assertEquals(key, restored.contentKey)
        assertEquals("https://upload.example", restored.blobServer, "where it is asked about and deleted")
    }

    @Test
    fun `a blob's server goes with the blob, and only as an http(s) base`() {
        assertNull(plan(video().copy(shared = false)).newTutorialVideos.single().blobServer)
        assertNull(plan(video().copy(blobServer = "file:///data")).newTutorialVideos.single().blobServer)
        assertEquals(hash, plan(video().copy(blobServer = null)).newTutorialVideos.single().blobHash, "the url's host stands in")
    }

    @Test
    fun `an upload that could not have been sent is not restored`() {
        assertEquals(emptyList(), plan(video(sport = "quidditch")).newTutorialVideos)
        assertEquals(emptyList(), plan(video(title = " ​ ")).newTutorialVideos)
        assertEquals(emptyList(), plan(video(durationMs = 180_001)).newTutorialVideos)
        assertEquals(emptyList(), plan(video(durationMs = 0)).newTutorialVideos)
        assertEquals(emptyList(), plan(video().copy(ownerPubkey = "somebody")).newTutorialVideos)
        assertEquals(emptyList(), plan(video().copy(width = 720, height = null)).newTutorialVideos)
        assertEquals(emptyList(), plan(video(id = "a,b")).newTutorialVideos)
    }

    @Test
    fun `an id that could leave the tutorials directory is not restored`() {
        for (bad in listOf("../x", "a/b", "a\\b", "..")) {
            assertEquals(emptyList(), plan(video(id = bad)).newTutorialVideos, bad)
        }
    }

    @Test
    fun `a broken blob is dropped and the tutorial kept`() {
        for (broken in listOf(
            video().copy(blobUrl = "http://blossom.example/$hash"),
            video().copy(blobHash = "e".repeat(64)),
            video().copy(contentKey = "not a key"),
            video().copy(blobUrl = null),
        )) {
            val restored = plan(broken).newTutorialVideos.single()
            assertEquals(Triple(null, null, null), Triple(restored.blobHash, restored.blobUrl, restored.contentKey))
        }
    }

    @Test
    fun `an unshared upload comes back without a blob`() {
        val restored = plan(video().copy(shared = false)).newTutorialVideos.single()

        assertEquals(Triple(null, null, null), Triple(restored.blobHash, restored.blobUrl, restored.contentKey))
    }

    @Test
    fun `times are held to a day past now`() {
        val far = RestorePlan.readable(video().copy(createdAt = 9_999_999_999, updatedAt = 9_999_999_999), nowSeconds = 1_000)!!

        assertEquals(1_000 + 86_400, far.createdAt)
        assertEquals(1_000 + 86_400, far.updatedAt)
    }

    @Test
    fun `an upload already here keeps the row it has`() {
        val existing = RestorePlan.Existing(tutorialVideos = setOf(RestorePlan.tutorialVideoKey("a".repeat(64), "v1")))

        assertEquals(emptyList(), plan(video(), existing = existing).newTutorialVideos)
    }

    @Test
    fun `an upload with no video is not restored, and is counted`() {
        val base = plan(video(id = "v1"), video(id = "v2"))
        val landed = base.withArrivedTutorials(setOf("v1"))

        assertEquals(listOf("v1"), landed.newTutorialVideos.map { it.id })
        assertEquals(1, landed.skippedTutorials)
        assertEquals(setOf("v1", "v2"), base.newTutorialIds)
    }
}
