package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.core.CleanResult
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.core.YouTubeLinks
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.TutorialLink
import dev.forgesworn.skative.protocol.TutorialVideo

/**
 * What of a backup zip can actually be inserted, worked out before anything is
 * written.
 *
 * A zip can be truncated by a failed copy, hand-edited, or written by a build
 * that had a bug. Restoring it row by row and hoping leaves the scrapbook with
 * claims pointing at clips that are not there and clips pointing at source
 * videos that are not there -- a bag that renders as blank cards and cannot be
 * fixed from inside the app.
 *
 * So the manifest is checked for referential integrity first: a clip needs its
 * source video, a claim needs its clip and its session, each either in the
 * manifest or already on the device. What does not hold up is counted and
 * reported rather than inserted. [withArrivedMedia] then applies the second
 * half of the same rule once the zip has been read: a new clip whose video file
 * never arrived is not a clip, and its claims go with it.
 *
 * Deliberately pure -- no database, no Android -- so the rules can be tested
 * without either.
 */
data class RestorePlan(
    val sourceVideos: List<ManifestSourceVideo>,
    val spots: List<ManifestSpot>,
    val sessions: List<ManifestSession>,
    val clips: List<ManifestClip>,
    val claims: List<ManifestClaim>,
    val goals: List<ManifestGoal>,
    val trains: List<ManifestTrain> = emptyList(),
    val trainSegments: List<ManifestTrainSegment> = emptyList(),
    /** A game of SKATE by post, and its moves and angle requests (§19). */
    val games: List<ManifestGame> = emptyList(),
    val gameMoves: List<ManifestGameMove> = emptyList(),
    val gameAngleRequests: List<ManifestGameAngleRequest> = emptyList(),
    /** Both riders' bag snapshots for a both-bags game (§19a). */
    val gameBags: List<ManifestGameBag> = emptyList(),
    val friends: List<ManifestFriend> = emptyList(),
    val remoteClaims: List<ManifestRemoteClaim> = emptyList(),
    val vouches: List<ManifestVouch> = emptyList(),
    val sponsorships: List<ManifestSponsorship> = emptyList(),
    /** The offers inbox and who was at a session, neither of which a relay holds. */
    val clipOffers: List<ManifestClipOffer> = emptyList(),
    val sessionAttendees: List<ManifestSessionAttendee> = emptyList(),
    /** A friend's trains (§35 session 4, item 7a): a relay cannot hand this back either. */
    val remoteTrains: List<ManifestRemoteTrain> = emptyList(),
    /** Tombstones for a game deleted outright (§35 session 4, item 7c). */
    val deletedGames: List<ManifestDeletedGame> = emptyList(),
    /** The rider's own saved YouTube links (§32, §35 session 11), already cleaned. */
    val tutorialLinks: List<ManifestTutorialLink> = emptyList(),
    /** The rider's own uploaded tutorial videos (§29a, §35 session 14), already checked. */
    val tutorialVideos: List<ManifestTutorialVideo> = emptyList(),
    val parts: List<dev.forgesworn.skative.data.db.PartEntity> = emptyList(),
    val remoteParts: List<dev.forgesworn.skative.data.db.RemotePartEntity> = emptyList(),
    val partWithdrawals: List<ManifestPartWithdrawal> = emptyList(),
    /** The rider's lines and their tricks (§25o). */
    val lines: List<ManifestLine> = emptyList(),
    val lineSegments: List<ManifestLineSegment> = emptyList(),
    private val existing: Existing,
    /** Clips dropped because what they reference is not there. */
    val skippedClips: Int,
    /** Claims dropped because their clip or session is not there. */
    val skippedClaims: Int,
    /** Trains dropped because their source video or session is not there. */
    val skippedTrains: Int = 0,
    /** Tutorial videos dropped because their file never arrived (see [withArrivedTutorials]). */
    val skippedTutorials: Int = 0,
    val skippedParts: Int = 0,
    /** Claims the rider has deleted on this device since the backup, left out (not counted in [skippedClaims]). */
    val skippedDeletedClaims: Int = 0,
) {
    /** Ids of the rows this restore would add, as opposed to ones already held. */
    val newSourceVideos: List<ManifestSourceVideo> get() = sourceVideos.filter { it.id !in existing.sourceVideos }
    /**
     * The spots this restore writes, which is the one table where "add what is
     * new" is not enough.
     *
     * Every other id in the manifest is minted by the rider, so a row already
     * here is a row this install is actually using and the backup's copy is
     * the older one. Spots are different: `ensureSeeded` writes the whole
     * seeded directory under its permanent ids on first launch, so a fresh
     * install already holds a pristine copy of every park the rider ever
     * edited -- and dropping the backup's row means the correction they made
     * to the opening hours is silently binned by the factory copy.
     *
     * So an edited row in the backup wins over an unedited one here (the seed
     * copy is not something the rider chose), and loses to an edit made on
     * this device unless it is the newer of the two. An unedited backup row
     * never overwrites anything.
     */
    val newSpots: List<ManifestSpot> get() = spots.filter { backup ->
        val here = existing.spots[backup.id]
        when {
            here == null -> true
            !backup.editedLocally -> false
            !here.editedLocally -> true
            else -> backup.updatedAt > here.updatedAt
        }
    }
    val newSessions: List<ManifestSession> get() = sessions.filter { it.id !in existing.sessions }
    val newClips: List<ManifestClip> get() = clips.filter { it.id !in existing.clips }
    val newClaims: List<ManifestClaim> get() = claims.filter { it.id !in existing.claims }
    val newGoals: List<ManifestGoal> get() = goals.filter { it.id !in existing.goals }
    val newTrains: List<ManifestTrain> get() = trains.filter { it.id !in existing.trains }
    val newTrainSegments: List<ManifestTrainSegment>
        get() = trainSegments.filter { it.id !in existing.trainSegments }
    val newLines: List<ManifestLine> get() = lines.filter { it.id !in existing.lines }
    val newLineSegments: List<ManifestLineSegment>
        get() = lineSegments.filter { it.id !in existing.lineSegments }

    /**
     * A game of SKATE by post, added and never overwritten -- like a friend's
     * row, a game already on this device is the one the rider is actually
     * playing, and an older backup's copy of it must not replace a turn that
     * has since been taken.
     */
    val newGames: List<ManifestGame> get() = games.filter { it.id !in existing.games }
    val newGameMoves: List<ManifestGameMove>
        get() = gameMoves.filter { gameMoveKey(it.gameId, it.claimAddress) !in existing.gameMoves }
    val newGameAngleRequests: List<ManifestGameAngleRequest>
        get() = gameAngleRequests.filter {
            gameAngleRequestKey(it.gameId, it.moveIndex, it.askerPubkey) !in existing.gameAngleRequests
        }
    val newGameBags: List<ManifestGameBag>
        get() = gameBags.filter { gameBagKey(it.gameId, it.ownerPubkey) !in existing.gameBags }

    /**
     * The friends door, added and never overwritten.
     *
     * A friend already on this device is left exactly as they are: their row
     * holds the shared secret this install derived, and a backup's older copy
     * of it must not replace what the rider is currently using. Same for a
     * mirrored claim -- the content key on the row here is the one that works.
     */
    val newFriends: List<ManifestFriend> get() = friends.filter { it.pubkey !in existing.friends }
    val newRemoteClaims: List<ManifestRemoteClaim>
        get() = remoteClaims.filter { it.address !in existing.remoteClaims }
    val newVouches: List<ManifestVouch> get() = vouches.filter { it.id !in existing.vouches }

    /**
     * The offers inbox, added and never overwritten (§15).
     *
     * The friends door's rule, and here it decides something sharper than
     * usual: the row on this device carries the answer the rider already gave,
     * and an older backup's copy saying PENDING would put a clip they have
     * already accepted back in the inbox to be accepted a second time.
     */
    val newClipOffers: List<ManifestClipOffer> get() = clipOffers.filter { it.id !in existing.clipOffers }

    /** Who was at a session (§5): a note that exists on no relay anywhere. */
    val newSessionAttendees: List<ManifestSessionAttendee>
        get() = sessionAttendees.filter {
            sessionAttendeeKey(it.sessionId, it.pubkey) !in existing.sessionAttendees
        }
    val newSponsorships: List<ManifestSponsorship>
        get() = sponsorships.filter { sponsorshipKey(it.riderPubkey, it.brandId) !in existing.sponsorships }

    /** A friend's trains, added and never overwritten, [newFriends]' reason. */
    val newRemoteTrains: List<ManifestRemoteTrain> get() = remoteTrains.filter { it.id !in existing.remoteTrains }

    /**
     * Tombstones this restore adds.
     *
     * Additive, like every other row here: a tombstone already on this device
     * is one it wrote itself and needs nothing from the backup. [games] has
     * already excluded anything named by either set, in [of], so these rows
     * only ever *add* to what this device refuses to revive -- never remove
     * from it.
     */
    val newDeletedGames: List<ManifestDeletedGame> get() = deletedGames.filter { it.gameId !in existing.deletedGames }

    /** Saved links this restore adds. Additive, [newFriends]' reason: a link already here keeps its row. */
    val newTutorialLinks: List<ManifestTutorialLink>
        get() = tutorialLinks.filter { tutorialLinkKey(it.ownerPubkey, it.id) !in existing.tutorialLinks }

    /** Uploaded tutorials this restore adds. Additive, [newFriends]' reason: one already here keeps its row. */
    val newTutorialVideos: List<ManifestTutorialVideo>
        get() = tutorialVideos.filter { tutorialVideoKey(it.ownerPubkey, it.id) !in existing.tutorialVideos }

    /** The tutorials whose video files this restore needs out of the zip. */
    val newTutorialIds: Set<String> get() = newTutorialVideos.mapTo(mutableSetOf()) { it.id }
    val newParts get() = parts.filter { it.id !in existing.parts }
    val newPartIds get() = newParts.mapTo(mutableSetOf()) { it.id }
    val newRemoteParts get() = remoteParts.filter { it.address !in existing.remoteParts }
    fun withArrivedParts(ids: Set<String>) = copy(
        parts = parts.filter { it.id in existing.parts || it.id in ids },
        skippedParts = skippedParts + newParts.count { it.id !in ids },
    )

    /**
     * The plan again, with the new tutorials whose video never turned up
     * removed: a tutorial with no file behind it is a row that plays nothing,
     * [withArrivedMedia]'s reason for clips.
     */
    fun withArrivedTutorials(arrivedTutorialIds: Set<String>): RestorePlan {
        val lost = newTutorialIds - arrivedTutorialIds
        if (lost.isEmpty()) return this
        return copy(
            tutorialVideos = tutorialVideos.filter { it.id !in lost },
            skippedTutorials = skippedTutorials + lost.size,
        )
    }

    /** The clips whose media files this restore needs out of the zip. */
    val newClipIds: Set<String> get() = newClips.mapTo(mutableSetOf()) { it.id }

    /**
     * The plan again, with the clips whose media never turned up removed.
     *
     * A clip row with no video file behind it is worse than no row at all: the
     * bag draws a card that plays nothing and the rider cannot tell whether
     * their footage is gone or the app is broken.
     */
    fun withArrivedMedia(arrivedClipIds: Set<String>): RestorePlan {
        val lost = newClipIds - arrivedClipIds
        if (lost.isEmpty()) return this
        val keptClips = clips.filter { it.id !in lost }
        val keptClipIds = keptClips.mapTo(mutableSetOf()) { it.id } + existing.clips
        val keptClaims = claims.filter { it.clipId in keptClipIds }
        val keptClaimIds = keptClaims.mapTo(mutableSetOf()) { it.id } + existing.claims
        // A train points at its whole-run clip and a segment at the piece cut
        // from it. Left pointing at a clip that never arrived, the train view
        // draws a chapter bar over a video that is not there -- the same
        // reason the claims go.
        return copy(
            clips = keptClips,
            claims = keptClaims,
            trains = trains.map { if (it.clipId in lost) it.copy(clipId = null) else it },
            trainSegments = trainSegments.map { if (it.clipId in lost) it.copy(clipId = null) else it },
            // The same for a line's tricks (§25o), and a trick whose claim went
            // with its clip is outstanding again rather than "in the bag".
            lineSegments = lineSegments.map { segment ->
                segment.copy(
                    clipId = segment.clipId.takeUnless { it in lost },
                    claimId = segment.claimId?.takeIf { it in keptClaimIds },
                )
            },
            skippedClips = skippedClips + lost.size,
            skippedClaims = skippedClaims + (claims.size - keptClaims.size),
        )
    }

    /** The ids already in this install's database, so a merge knows what is new. */
    data class Existing(
        val sourceVideos: Set<String> = emptySet(),
        val clips: Set<String> = emptySet(),
        val sessions: Set<String> = emptySet(),
        /**
         * The spot rows this install holds, by id -- more than ids, because a
         * seeded install holds a copy of every park already and [newSpots] has
         * to know whose copy each one is.
         */
        val spots: Map<String, ExistingSpot> = emptyMap(),
        val claims: Set<String> = emptySet(),
        /** Claims the rider deleted here ([dev.forgesworn.skative.data.db.DeletedClaimEntity]): never brought back. */
        val deletedClaims: Set<String> = emptySet(),
        val goals: Set<String> = emptySet(),
        val trains: Set<String> = emptySet(),
        val trainSegments: Set<String> = emptySet(),
        val lines: Set<String> = emptySet(),
        val lineSegments: Set<String> = emptySet(),
        val games: Set<String> = emptySet(),
        /** `<gameId>|<claimAddress>`, the move row's own composite primary key. */
        val gameMoves: Set<String> = emptySet(),
        /** `<gameId>|<moveIndex>|<askerPubkey>`, likewise. */
        val gameAngleRequests: Set<String> = emptySet(),
        /** `<gameId>|<ownerPubkey>`, the bag row's own composite primary key. */
        val gameBags: Set<String> = emptySet(),
        val friends: Set<String> = emptySet(),
        val remoteClaims: Set<String> = emptySet(),
        val vouches: Set<String> = emptySet(),
        /** `<rider>|<brand>`, because a sponsorship row is keyed on the pair. */
        val sponsorships: Set<String> = emptySet(),
        val clipOffers: Set<String> = emptySet(),
        /** `<sessionId>|<pubkey>`, the attendee row's own composite primary key. */
        val sessionAttendees: Set<String> = emptySet(),
        val remoteTrains: Set<String> = emptySet(),
        /**
         * Every game id this device already refuses to revive -- its own
         * tombstones, read back before the restore starts, so [of] can keep a
         * backup's stale copy of an already-deleted game from being inserted.
         */
        val deletedGames: Set<String> = emptySet(),
        /** `<owner>|<id>`, a saved link's own key: the rider's own saves only. */
        val tutorialLinks: Set<String> = emptySet(),
        /** `<owner>|<id>`, an uploaded tutorial's own key: the rider's own uploads only. */
        val tutorialVideos: Set<String> = emptySet(),
        val parts: Set<String> = emptySet(),
        val remoteParts: Set<String> = emptySet(),
        /**
         * `(owner, address) -> withdrawnAt` for every tombstone this device holds (§54): parts, friends'
         * claims and trains. A restore drops a backed-up row at or before its tombstone, as live ingest does.
         */
        val withdrawals: Map<Pair<String, String>, Long> = emptyMap(),
    )

    /** What [newSpots] needs to know about a spot row that is already here. */
    data class ExistingSpot(val editedLocally: Boolean, val updatedAt: Long)

    companion object {

        /** How a sponsorship row is named, since its key is a pair. */
        fun sponsorshipKey(riderPubkey: String, brandId: String): String = "$riderPubkey|$brandId"

        /** How an attendee row is named, matching [SessionAttendeeEntity]'s own primary key. */
        fun sessionAttendeeKey(sessionId: String, pubkey: String): String = "$sessionId|$pubkey"

        /** How a saved link is named: it is the owner's own, so the key is the owner and its id. */
        fun tutorialLinkKey(ownerPubkey: String, id: String): String = "$ownerPubkey|$id"

        /** How an uploaded tutorial is named: it is the owner's own, so the key is the owner and its id. */
        fun tutorialVideoKey(ownerPubkey: String, id: String): String = "$ownerPubkey|$id"

        /**
         * An uploaded tutorial out of a file the rider chose, or null when it
         * cannot be kept; [readable] for a saved link, held to what a share
         * could carry. The title is tidied, the parts must be fit to send, the
         * length must be a tutorial's, the size both dimensions or neither, and
         * the times are held to `[0, nowSeconds + a day]`.
         *
         * The blob fields are all or nothing: a url that is not https, a key
         * that does not parse, or one that disagrees with the hash drops the
         * three together, and a shared tutorial restored without a blob uploads
         * again on its next edit rather than sending a rumor no friend can open.
         * An unshared row drops them too: by the withdrawal's own rule it holds
         * no blob, and one a backup caught before the withdrawal ran may since
         * have been deleted. A shared row's are checked against Blossom before
         * the next share reuses them. A restore sends nothing either way. The
         * server the blob went to stays with them when it is an http(s) base,
         * and is dropped otherwise, which reads as the url's host.
         */
        internal fun readable(
            video: ManifestTutorialVideo,
            nowSeconds: Long = System.currentTimeMillis() / 1000,
        ): ManifestTutorialVideo? {
            if (Sport.fromIdOrNull(video.sport) == null || !OWNER_HEX.matches(video.ownerPubkey)) return null
            // The id names the file in the zip and on disk, so nothing that could leave the directory.
            if (video.id.any { it == '/' || it == '\\' } || ".." in video.id) return null
            val modifiers = video.modifierIds.split(',').filter { it.isNotBlank() }
            if (!TutorialLink.fitsWire(video.id, video.sport, video.trickId, video.contextId.orEmpty(), modifiers)) return null
            val title = TutorialLink.tidyTitle(video.title)
            if (title.isEmpty() || video.durationMs !in 1..TutorialVideo.MAX_SECONDS * 1000L) return null
            if ((video.width == null) != (video.height == null)) return null
            if (video.width != null && (video.width <= 0 || video.height!! <= 0)) return null
            val key = video.contentKey?.let(ClipCrypto.ClipKey::parse)
            val blobUsable = video.shared && key != null && video.blobHash.equals(key.blobHash, ignoreCase = true) &&
                video.blobUrl?.startsWith("https://", ignoreCase = true) == true && video.blobUrl.length <= TutorialLink.MAX_URL
            val latest = nowSeconds + 86_400
            val created = video.createdAt.coerceIn(0, latest)
            return video.copy(
                title = title,
                createdAt = created,
                updatedAt = video.updatedAt.coerceIn(created, latest),
                blobHash = video.blobHash.takeIf { blobUsable },
                blobUrl = video.blobUrl.takeIf { blobUsable },
                contentKey = video.contentKey.takeIf { blobUsable },
                blobServer = video.blobServer.takeIf { server ->
                    blobUsable && server != null && server.length <= TutorialLink.MAX_URL &&
                        (server.startsWith("https://", ignoreCase = true) || server.startsWith("http://", ignoreCase = true))
                },
            )
        }

        /**
         * A saved link out of a file the rider chose, or null when it cannot be
         * kept. The URL is cleaned again, as one off the wire is: a backup is a
         * file somebody may have edited, and what is stored is what is opened.
         * The parts are held to what a share could carry (a row restored
         * `shared` with a `,` in its id would make a rumor every receiver
         * rejects), the owner has to be a pubkey, and the times are held to
         * `[0, nowSeconds + a day]`, so a far-future one cannot make every later
         * edit look older than itself.
         */
        internal fun readable(link: ManifestTutorialLink, nowSeconds: Long = System.currentTimeMillis() / 1000): ManifestTutorialLink? {
            val clean = YouTubeLinks.clean(link.url) as? CleanResult.Ok ?: return null
            if (Sport.fromIdOrNull(link.sport) == null || !OWNER_HEX.matches(link.ownerPubkey)) return null
            val modifiers = link.modifierIds.split(',').filter { it.isNotBlank() }
            if (!TutorialLink.fitsWire(link.id, link.sport, link.trickId, link.contextId, modifiers)) return null
            val latest = nowSeconds + 86_400
            val created = link.createdAt.coerceIn(0, latest)
            return link.copy(
                url = clean.url,
                kind = clean.kind.name,
                title = TutorialLink.tidyTitle(link.title),
                createdAt = created,
                updatedAt = link.updatedAt.coerceIn(created, latest),
            )
        }

        private val OWNER_HEX = Regex("^[0-9a-f]{64}$")

        /** How a move row is named, matching [GameMoveEntity]'s own composite primary key. */
        fun gameMoveKey(gameId: String, claimAddress: String): String = "$gameId|$claimAddress"

        /** How an angle request row is named, matching [GameAngleRequestEntity]'s own primary key. */
        fun gameAngleRequestKey(gameId: String, moveIndex: Int, askerPubkey: String): String =
            "$gameId|$moveIndex|$askerPubkey"

        /** How a bag snapshot row is named, matching [dev.forgesworn.skative.data.db.GameBagEntity]'s primary key. */
        fun gameBagKey(gameId: String, ownerPubkey: String): String = "$gameId|$ownerPubkey"

        /**
         * Whether this build knows what a claim's three vocabulary words mean.
         *
         * A manifest's `sport`, `visibility` and `outcome` are plain strings
         * out of a file the rider chose, and a row carrying a word this build
         * has never heard of is not a claim it can draw. Refused here rather
         * than inserted and read defensively later: a row nothing can render
         * and nothing can delete is worse than a row that never arrived, and
         * the restore has a place to say so.
         */
        internal fun readable(claim: ManifestClaim): Boolean =
            Sport.fromIdOrNull(claim.sport) != null &&
                Visibility.entries.any { it.name == claim.visibility } &&
                Outcome.entries.any { it.name == claim.outcome }

        /**
         * A friend's claim the backup says arrived signed and public: its event has to be one,
         * by its author, or it is a row a crafted file wrote. One out of a gift wrap has no
         * signature to check (its seal was checked when it arrived) and is kept as it is.
         */
        internal fun readableRemoteClaim(claim: ManifestRemoteClaim): Boolean {
            val eventId = claim.eventId ?: return true
            return runCatching {
                val event = dev.forgesworn.skative.protocol.NostrEvent.fromJson(ScrapbookZip.json.parseToJsonElement(claim.eventJson))
                event.id.equals(eventId, ignoreCase = true) &&
                    event.pubkey.equals(claim.authorPubkey, ignoreCase = true) &&
                    dev.forgesworn.skative.protocol.Events.verify(event)
            }.getOrDefault(false)
        }

        internal fun readablePart(part: dev.forgesworn.skative.data.db.PartEntity): Boolean = runCatching {
            if (!Regex("^[A-Za-z0-9_-]{1,128}$").matches(part.id) || !OWNER_HEX.matches(part.ownerPubkey)) return false
            if (!OWNER_HEX.matches(part.renderSha256) || part.chapters.length > 48_000) return false
            if (Sport.fromIdOrNull(part.sport) == null || part.title.isBlank() || part.title.length > 200 ||
                part.durationMs !in 1..86_400_000L || part.width !in 1..16384 || part.height !in 1..16384 ||
                part.visibility !in setOf("PRIVATE", "FRIENDS", "PUBLIC")) return false
            val chapters = kotlinx.serialization.json.Json.decodeFromString<List<dev.forgesworn.skative.data.PartSourceChapter>>(part.chapters)
            if (part.revision < 0 || part.lastEventAt < 0 || part.publishedTier?.let { it !in setOf("FRIENDS", "PUBLIC") } == true) return false
            if (listOfNotNull(part.blobHash, part.posterHash, part.contentKeyHex, part.manifestEventId).any { !OWNER_HEX.matches(it) }) return false
            if (listOfNotNull(part.blobUrl, part.posterUrl, part.blobServer).any { !it.startsWith("https://") || it.length > 2048 }) return false
            chapters.isNotEmpty() && chapters.size <= 60 && chapters.zipWithNext().all { (a, b) -> a.startMs <= b.startMs } && chapters.all {
                Regex("^[A-Za-z0-9_-]{1,128}$").matches(it.claimId) && it.startMs >= 0 && it.endMs > it.startMs &&
                    it.endMs <= part.durationMs + 1000 && it.label.isNotBlank() && it.label.length <= 200 && Regex("^[A-Za-z0-9_-]{1,128}$").matches(it.trickId) && Sport.fromIdOrNull(it.sport) != null
            } && part.videoEventIds.let { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it).all(OWNER_HEX::matches) }
        }.getOrDefault(false)

        internal fun readableRemotePart(part: dev.forgesworn.skative.data.db.RemotePartEntity): Boolean = runCatching {
            if (dev.forgesworn.skative.protocol.SkativePart.address(part.authorPubkey, part.partId) != part.address) return false
            val tier = if (part.contentKeyHex == null) dev.forgesworn.skative.protocol.Visibility.PUBLIC else dev.forgesworn.skative.protocol.Visibility.FRIENDS
            val wire = dev.forgesworn.skative.protocol.SkativePart(part.partId, part.title, part.sport, tier,
                dev.forgesworn.skative.protocol.Nip71Video.Imeta(part.clipUrl, "video/mp4", part.clipHash, part.imageUrl, durationSeconds = part.durationMs / 1000.0),
                dev.forgesworn.skative.protocol.SkativePart.decodeChapters(part.chapters, part.authorPubkey),
                notForU18 = part.notForU18,
                key = part.contentKeyHex?.let { dev.forgesworn.skative.protocol.ClipCrypto.ClipKey(part.clipHash, it) })
            dev.forgesworn.skative.protocol.SkativePart.parse(wire.toUnsigned(part.createdAt), part.authorPubkey) != null
        }.getOrDefault(false)

        fun of(manifest: ScrapbookManifest, existing: Existing): RestorePlan {
            val sourceVideoIds = manifest.sourceVideos.mapTo(mutableSetOf()) { it.id } + existing.sourceVideos
            val clips = manifest.clips.filter { it.sourceVideoId in sourceVideoIds }

            val sessionIds = manifest.sessions.mapTo(mutableSetOf()) { it.id } + existing.sessions
            val clipIds = clips.mapTo(mutableSetOf()) { it.id } + existing.clips
            // A claim the rider deleted here since the backup stays deleted:
            // merged back, it would return with its stale "published" state.
            val deletedClaims = manifest.claims.count { it.id in existing.deletedClaims && it.id !in existing.claims }
            val claims = manifest.claims
                .filter { it.id !in existing.deletedClaims || it.id in existing.claims }
                .filter { readable(it) }
                .filter { it.clipId in clipIds && it.sessionId in sessionIds }

            // A train needs the source video it was cut from and the session
            // it belongs to; a segment needs its train. A train row pointing
            // at nothing draws a chapter bar over a video that is not there.
            val trains = manifest.trains.filter {
                Sport.fromIdOrNull(it.sport) != null &&
                    it.sourceVideoId in sourceVideoIds &&
                    it.sessionId in sessionIds
            }
            val trainIds = trains.mapTo(mutableSetOf()) { it.id } + existing.trains
            val trainSegments = manifest.trainSegments.filter { it.trainId in trainIds }

            // A line needs the source video it was cut from and the session it
            // is filed under, as a train does; a trick needs its line (§25o).
            val lines = manifest.lines.filter {
                Sport.fromIdOrNull(it.sport) != null &&
                    it.sourceVideoId in sourceVideoIds &&
                    it.sessionId in sessionIds
            }
            val lineIds = lines.mapTo(mutableSetOf()) { it.id } + existing.lines
            val claimIds = claims.mapTo(mutableSetOf()) { it.id } + existing.claims
            val lineSegments = manifest.lineSegments.filter { it.lineId in lineIds }.map { segment ->
                // A trick whose claim did not come back is outstanding again,
                // not "in the bag" about a claim that is not.
                if (segment.claimId != null && segment.claimId !in claimIds) segment.copy(claimId = null) else segment
            }
            // A claim naming a line that was not restored is part of no line.
            val linkedClaims = claims.map { if (it.lineId != null && it.lineId !in lineIds) it.copy(lineId = null) else it }

            // A game id already tombstoned -- by this device, or by the
            // backup itself -- is retired for good (§35 session 4, item 7c):
            // filtered out here, before `newGames` ever gets a chance to see
            // it as "not yet held" and insert it, and its moves and angle
            // requests go with it by the same `gameIds` filter below.
            val retiredGameIds = existing.deletedGames +
                manifest.deletedGames.mapTo(mutableSetOf()) { it.gameId }
            val games = manifest.games.filter { it.id !in retiredGameIds }

            // Left alone on purpose (review round 1, P3): this only keeps a
            // tombstoned id from being *inserted*. It does not walk `games`
            // backed by `existing.games` and delete a row this device
            // already holds live just because the backup being restored
            // carries a tombstone for that same id. Every id is a fresh UUID
            // ([DeletedGameEntity]'s own doc comment), so the only way a live
            // row here and a tombstone in the same backup can name the same
            // id at all is restoring a backup that is not this device's own
            // continuous history -- a friend's file, or one far enough out of
            // order that it disagrees with what is on the phone right now.
            // Deleting an active game -- possibly one the rider is mid-turn
            // on -- on the strength of a merge from a file like that is the
            // one destructive move in an otherwise purely additive restore
            // (every other table here already follows "existing wins, never
            // overwritten"), and it is not reversible the way leaving a row
            // alone is. So it is left standing, and this restore is one that
            // cannot fully honour a tombstone against state it did not
            // itself produce.

            // A move or an angle request naming a game that is in neither the
            // zip nor already on the device is one this restore cannot place
            // -- the same "drop rather than insert a dangling row" rule every
            // other section here follows.
            val gameIds = games.mapTo(mutableSetOf()) { it.id } + existing.games
            val gameMoves = manifest.gameMoves.filter { it.gameId in gameIds }
            val gameAngleRequests = manifest.gameAngleRequests.filter { it.gameId in gameIds }
            val gameBags = manifest.gameBags.filter { it.gameId in gameIds }

            // An attendee is a note about a session, so it needs the session
            // to exist -- the same rule a claim is held to, and for the same
            // reason: a row naming nothing is a row nothing will ever draw.
            val sessionAttendees = manifest.sessionAttendees.filter { it.sessionId in sessionIds }

            // The latest withdrawal of (owner, address) that this device holds or the backup itself carries.
            fun withdrawnAt(owner: String, address: String): Long = maxOf(
                existing.withdrawals[owner to address] ?: Long.MIN_VALUE,
                manifest.partWithdrawals.filter { it.address == address && it.owner == owner }.maxOfOrNull { it.withdrawnAt } ?: Long.MIN_VALUE,
            )

            return RestorePlan(
                friends = manifest.friends,
                // A friend's clip they have since withdrawn must not come back with its key from an older backup.
                remoteClaims = manifest.remoteClaims
                    .filter { readableRemoteClaim(it) }
                    .filter { row -> row.createdAt >= withdrawnAt(row.authorPubkey, row.address) },
                vouches = manifest.vouches,
                sponsorships = manifest.sponsorships,
                sourceVideos = manifest.sourceVideos,
                spots = manifest.spots,
                sessions = manifest.sessions,
                clips = clips,
                claims = linkedClaims,
                goals = manifest.goals,
                trains = trains,
                trainSegments = trainSegments,
                games = games,
                gameMoves = gameMoves,
                gameAngleRequests = gameAngleRequests,
                gameBags = gameBags,
                clipOffers = manifest.clipOffers,
                sessionAttendees = sessionAttendees,
                remoteTrains = manifest.remoteTrains.filter { row ->
                    // Live ingest drops strictly older rows only; a tie is a re-share in the same second and is kept.
                    row.createdAt >= withdrawnAt(row.authorPubkey, dev.forgesworn.skative.social.FriendTrains.address(row.id))
                },
                deletedGames = manifest.deletedGames,
                tutorialLinks = manifest.tutorialLinks.mapNotNull { readable(it) },
                tutorialVideos = manifest.tutorialVideos.mapNotNull { readable(it) },
                parts = manifest.parts.filter { readablePart(it) }.map { it.copy(filePath = "", posterPath = it.posterPath?.let { "" },
                    createdAt = it.createdAt.coerceIn(0, System.currentTimeMillis() + 86400_000L),
                    lastEventAt = it.lastEventAt.coerceAtMost(System.currentTimeMillis() / 1000 + 86400)) },
                skippedParts = manifest.parts.count { !readablePart(it) },
                remoteParts = manifest.remoteParts.filter { readableRemotePart(it) }
                    .filter { row -> row.createdAt > withdrawnAt(row.authorPubkey, row.address) }
                    .map { it.copy(arrivedPublic = false) },
                partWithdrawals = manifest.partWithdrawals.filter { dev.forgesworn.skative.protocol.SkativePart.parseAddress(it.address)?.first == it.owner && it.withdrawnAt >= 0 && it.recordedAt >= 0 },
                lines = lines,
                lineSegments = lineSegments,
                existing = existing,
                skippedClips = manifest.clips.size - clips.size,
                skippedClaims = manifest.claims.size - claims.size - deletedClaims,
                skippedDeletedClaims = deletedClaims,
                skippedTrains = manifest.trains.size - trains.size,
            )
        }
    }
}
