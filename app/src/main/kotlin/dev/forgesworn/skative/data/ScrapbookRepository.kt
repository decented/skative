package dev.forgesworn.skative.data

import androidx.room.withTransaction
import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.ClaimEvidence
import dev.forgesworn.skative.core.ClaimFact
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SessionWindow
import dev.forgesworn.skative.core.SourceOrigin
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotVocabulary
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.core.Visibility
import dev.forgesworn.skative.data.db.ClaimWithMedia
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.SpotEntity
import dev.forgesworn.skative.data.db.TrickGoalEntity
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toDomainOrNull
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.media.roll.TakeChoice
import dev.forgesworn.skative.social.ClipOfferState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File
import java.util.UUID

/** A claim with everything needed to draw it: its clip, that clip's source and its session. */
data class ClaimDetail(
    val claim: Claim,
    val clip: Clip?,
    val source: SourceVideo?,
    val session: Session?,
    /** The spot the claim itself names, resolved in the directory (§20c). */
    val spot: Spot? = null,
) {
    /**
     * Where this clip says it was.
     *
     * The claim's own spot first and the session's name only as a fallback,
     * because §20c places a clip on the map by its own tag: a clip with no
     * spot of its own, in a session that has one, must not read as being at
     * that park on one screen and as "no spot" on another.
     */
    val spotLabel: String? get() = spot?.name ?: session?.spotName

    /** The facts the in-the-bag rule works from. */
    fun evidence(): ClaimEvidence = ClaimEvidence(
        claimId = claim.id,
        sourceSha256 = source?.sha256 ?: clip?.sha256 ?: claim.clipId,
        capturedAt = claim.performedAt,
        sessionId = claim.sessionId,
        outcome = claim.outcome,
    )

    /** What [dev.forgesworn.skative.core.Recommendations] and [dev.forgesworn.skative.core.Milestones] need. */
    fun toFact(): ClaimFact = ClaimFact(
        claimId = claim.id,
        trickId = claim.trickId,
        contextId = claim.contextId,
        modifierIds = claim.modifierIds,
        sessionId = claim.sessionId,
        spotId = claim.spotId,
        spotName = session?.spotName,
        evidence = evidence(),
    )
}

/** A "working on it" marker for a base trick, independent of any clip (decisions-v0.2 §3). */
data class TrickGoal(
    val id: String,
    val sport: Sport,
    val trickId: String,
    val contextId: String,
    val createdAt: Long,
)

/** Everything the add-clip flow gathered, ready to become rows. */
data class NewClipRequest(
    val source: SourceVideo,
    val clip: Clip,
    val sport: Sport,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String>,
    val label: String,
    val outcome: Outcome,
    val performedAt: Long,
    /** A spot picked from the directory. Wins over [spotName], which is the fallback. */
    val spotId: String? = null,
    val spotName: String? = null,
    /**
     * The rider's own coarse location, held for this save alone (§12).
     *
     * Passed on to [ScrapbookRepository.spotIdFor] so a spot the rider names
     * gets a real coordinate instead of none -- the map of their tricks (§20c)
     * can only draw a pin it has been given one for. Never written onto the
     * claim itself (§4): this stamps the *spot*, a place, not the claim's own
     * precision on the wire.
     */
    val here: String? = null,
    val caption: String? = null,
    val filmedByPubkey: String? = null,
    /** The train this clip was cut from, when it came out of one (§15). */
    val trainId: String? = null,
    /** The clip offer this claim was made by accepting (§15). */
    val offerId: String? = null,
    /**
     * The train segment this claim answers, when the save came from a train.
     *
     * Named here rather than written afterwards because the claim id has to
     * land on the segment **inside the same transaction as the claim itself**.
     * Two writes meant a crash between them left a claim nothing pointed at
     * and a segment [dev.forgesworn.skative.social.TrainSavePlan] still called
     * outstanding -- so the rider's Retry made a second claim of the same
     * trick, and the bag counted it twice towards in-the-bag.
     */
    val trainSegmentId: String? = null,
    /**
     * The line this claim is one trick of, and the line segment it answers
     * (decisions-v0.2 §25o). The claim id lands on the segment inside the
     * same transaction as the claim, for [trainSegmentId]'s reason.
     */
    val lineId: String? = null,
    val lineSegmentId: String? = null,
    /**
     * The session this claim belongs to, when the caller already knows.
     *
     * A train mints its session before any of its segments has been cut
     * (§15), so re-deriving one here from the same `performedAt` was asking
     * the same question twice and getting a different answer the second time:
     * the train's own session had no claims in it to be matched against, so a
     * second session was made for the same afternoon and the train's clips
     * went into it while the train stayed in the first.
     *
     * Null everywhere else, which is the ordinary path: an imported clip gets
     * the session its capture time falls in.
     */
    val sessionId: String? = null,
    /**
     * The tier the claim starts at. Private for every path there is, and named
     * here only so a caller cannot silently get something else by accident.
     */
    val visibility: Visibility = Visibility.PRIVATE,
    /** The brands the rider tagged on the tag step (§17). */
    val brandIds: List<String> = emptyList(),
)

/**
 * The local scrapbook. Everything is private to the device (decisions-v0.2 §4);
 * nothing here talks to a relay.
 */
class ScrapbookRepository(
    private val db: SkativeDatabase,
    private val deleteClipFiles: (Clip) -> Unit = {},
    /**
     * Where a take's file belongs, for §25m's reclaim on delete: when the clip
     * being deleted *is* a kept take, it goes back to being one rather than
     * being deleted. Null in a test that does not care.
     */
    private val takeFileFor: ((String) -> File)? = null,
    /**
     * Told, once the write has committed, that the rider landed a variant:
     * from [saveNewClip] with a landed outcome, and from [updateClaim] when a
     * claim becomes landed (or moves to another variant while landed). Never
     * from [clearGoal], so "Stop working on this" is silent. Friends who
     * suggested the trick hear about it from this (§36b).
     *
     * The arguments are the sport, the trick, the context (blank for none)
     * and the sorted modifier ids. A failure here is swallowed: the clip is
     * saved either way.
     */
    private val onLanded: suspend (Sport, String, String, List<String>) -> Unit = { _, _, _, _ -> },
) {

    fun observeClaims(sport: Sport): Flow<List<ClaimDetail>> =
        db.claimDao().observeBySport(sport.id).map { rows -> rows.mapNotNull { it.toDetailOrNull() } }

    /** Across every sport, for the timeline and search (spec §18, §34). */
    fun observeAllClaims(): Flow<List<ClaimDetail>> =
        db.claimDao().observeAll().map { rows -> rows.mapNotNull { it.toDetailOrNull() } }

    fun observeVariant(key: TrickVariantKey): Flow<List<ClaimDetail>> =
        db.claimDao().observeByVariant(key.storageKey()).map { rows -> rows.mapNotNull { it.toDetailOrNull() } }

    fun observeClaim(claimId: String): Flow<ClaimDetail?> =
        db.claimDao().observeById(claimId).map { it?.toDetailOrNull() }

    fun observeClips(): Flow<List<Clip>> =
        db.clipDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    fun observeSessions(): Flow<List<Session>> =
        db.sessionDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    fun observeSpots(): Flow<List<Spot>> =
        db.spotDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    /** The rider's own clips landed at one spot, for the spot screen (decisions-v0.2 §12). */
    fun observeClaimsAtSpot(spotId: String): Flow<List<ClaimDetail>> =
        db.claimDao().observeBySpot(spotId).map { rows -> rows.mapNotNull { it.toDetailOrNull() } }

    /**
     * One spot, by id.
     *
     * A publish needs the spot a claim names and nothing else, and reading it
     * off [observeSpots] meant decoding every row in the rider's directory --
     * a seeded install is thousands of them -- to throw all but one away, once
     * per job, on the queue's thread.
     */
    suspend fun spot(spotId: String): Spot? = db.spotDao().byId(spotId)?.toDomain()

    suspend fun claim(claimId: String): ClaimDetail? = db.claimDao().byId(claimId)?.toDetailOrNull()

    suspend fun sourceBySha256(sha256: String): SourceVideo? =
        db.sourceVideoDao().findBySha256(sha256)?.toDomain()

    suspend fun sourceVideo(id: String): SourceVideo? = db.sourceVideoDao().byId(id)?.toDomain()

    /**
     * A kept roll, registered the moment it is written rather than when it is
     * tagged: §16's shelf is a list of footage the rider has and has not done
     * anything with yet, which is the whole point of keeping it.
     */
    suspend fun saveSourceVideo(source: SourceVideo) {
        db.sourceVideoDao().upsert(source.toEntity())
    }

    /**
     * Where a source video's file is now (§25m).
     *
     * The row is not re-registered: only the pointer moves, when a take is
     * copied into the rider's gallery or when the clip cut from it turned out
     * to be the take's own file. Its sha256 still describes the same bytes.
     */
    suspend fun setSourceContentUri(id: String, contentUri: String?) {
        db.sourceVideoDao().setContentUri(id, contentUri)
    }

    /**
     * Forgets where a source video's file was, but only if it is still said to
     * be [file] (§25m).
     *
     * The sweep deletes takes, and a row pointing at a deleted file draws a
     * tile on the shelf that will never open. Checked rather than cleared
     * outright, because the rider may have asked for that take to be copied
     * into their gallery in the meantime -- in which case the row points at
     * the gallery and the file in `takes` was only ever the leftovers.
     */
    suspend fun clearSourceFile(id: String, file: File) {
        val row = db.sourceVideoDao().byId(id) ?: return
        if (TakeChoice.fileAt(row.contentUri)?.absolutePath == file.absolutePath) {
            db.sourceVideoDao().setContentUri(id, null)
        }
    }

    /** The "Your rolls" shelf, newest first (§16). */
    fun observeRolls(limit: Int = ROLL_SHELF_LIMIT): Flow<List<SourceVideo>> =
        db.sourceVideoDao().observeByOrigin(dev.forgesworn.skative.core.SourceOrigin.ROLL, limit)
            .map { rows -> rows.map { it.toDomain() } }

    /**
     * Records a take kept with **Keep & roll on** (decisions-v0.2 §38): the
     * row and the roll it was kept in, in one write, so there is no moment at
     * which the take is in the scrapbook but not yet waiting to be sorted.
     */
    suspend fun saveQuickKeep(source: SourceVideo, rollId: String): SourceVideo = db.withTransaction {
        // Byte-identical footage already in the scrapbook is that row, not a
        // second one (review 2026-09-23): the clip flow looks sources up by
        // sha256, so a twin would sit in To sort for ever, untaggable.
        db.sourceVideoDao().findBySha256(source.sha256)?.takeIf { it.id != source.id }?.let {
            return@withTransaction it.toDomain()
        }
        db.sourceVideoDao().upsert(source.toEntity().copy(quickKeepRoll = rollId))
        source
    }

    /** To sort (§38b): the quick keeps nothing has been done with, newest first. */
    fun observeToSort(): Flow<List<QuickKeepRow>> =
        db.sourceVideoDao().observeToSort().map { rows ->
            rows.map { QuickKeepRow(source = it.toDomain(), rollId = it.quickKeepRoll.orEmpty()) }
        }

    /** The ids [observeToSort] would list, once: what the §25m sweep leaves alone (§38c). */
    suspend fun toSortIds(): Set<String> = db.sourceVideoDao().toSortIds().toSet()

    /** The trick the newest claim cut from [sourceVideoId] was tagged as, if any (§38b). */
    suspend fun latestTrickCutFrom(sourceVideoId: String): String? =
        db.sourceVideoDao().latestTrickCutFrom(sourceVideoId)

    /**
     * Writes a freshly imported clip: the source video (reused if the same file
     * was imported before), the trimmed clip, its spot, the session it falls
     * into, and the claim itself. Returns the new claim id.
     */
    suspend fun saveNewClip(request: NewClipRequest, now: Long = System.currentTimeMillis()): String {
        val claimId = saveNewClipInTransaction(request, now)
        if (request.outcome == Outcome.LANDED) {
            notifyLanded(request.sport, request.trickId, request.contextId, request.modifierIds)
        }
        return claimId
    }

    private suspend fun saveNewClipInTransaction(request: NewClipRequest, now: Long): String =
        db.withTransaction {
            // A trick of a line that was deleted while its cut ran has nothing
            // to attach to, and the delete's orphan sweep has already removed
            // its clip: writing the clip row and a claim back would leave a
            // claim in the Bag with no files behind it (review P3-2). Throwing
            // rolls the whole write back, so the saver reports that one trick
            // as failed and nothing of it survives.
            if (request.lineSegmentId != null && db.lineSegmentDao().byId(request.lineSegmentId) == null) {
                error("the line was deleted")
            }
            val existingSource = db.sourceVideoDao().findBySha256(request.source.sha256)
            val sourceId = existingSource?.id ?: request.source.id
            if (existingSource == null) {
                db.sourceVideoDao().upsert(request.source.toEntity())
            }
            db.clipDao().upsert(request.clip.copy(sourceVideoId = sourceId).toEntity())

            val spotId = spotIdFor(request.spotId, request.spotName, request.here)

            val spotName = request.spotName?.takeIf { it.isNotBlank() }
                ?: spotId?.let { db.spotDao().byId(it)?.name }
            // A caller that already minted a session says so; anything else
            // is asked the same question twice. Checked rather than trusted,
            // because a claim naming a session that is not there is a claim
            // the bag cannot draw.
            val sessionId = request.sessionId?.takeIf { db.sessionDao().byId(it) != null }
                ?: assignSession(request.performedAt, spotName, spotId, now)

            val claim = Claim(
                id = UUID.randomUUID().toString(),
                sport = request.sport,
                trickId = request.trickId,
                contextId = request.contextId,
                modifierIds = request.modifierIds,
                label = request.label,
                clipId = request.clip.id,
                sessionId = sessionId,
                performedAt = request.performedAt,
                claimedAt = now,
                publishedAt = null,
                visibility = request.visibility,
                spotId = spotId,
                filmedByPubkey = request.filmedByPubkey,
                caption = request.caption,
                outcome = request.outcome,
                trainId = request.trainId,
                offerId = request.offerId,
                lineId = request.lineId,
                brandIds = request.brandIds,
            )
            db.claimDao().upsert(claim.toEntity())
            // Inside the transaction, so the claim and the segment that owns
            // it commit together or not at all.
            request.trainSegmentId?.let { segmentId ->
                db.trainSegmentDao().byId(segmentId)?.let { row ->
                    db.trainSegmentDao().upsert(
                        row.copy(claimId = claim.id, clipId = request.clip.id, lastError = null),
                    )
                }
            }
            request.lineSegmentId?.let { segmentId ->
                db.lineSegmentDao().byId(segmentId)?.let { row ->
                    db.lineSegmentDao().upsert(
                        row.copy(claimId = claim.id, clipId = request.clip.id, lastError = null),
                    )
                }
            }
            // §35 session 3: landing a trick clears its "working on" mark,
            // wherever it was set -- not just hidden from the Bag's row by
            // now having a claim of its own, which left the trick page's
            // toggle stuck on and the mark itself still there to reappear if
            // the claim was later deleted.
            if (claim.outcome == Outcome.LANDED) clearGoal(claim.sport, claim.trickId, claim.contextId)
            claim.id
        }

    /**
     * The spot a clip should be filed under.
     *
     * A spot picked in the directory is used as it is. A name typed free-hand
     * still works and still becomes a real spot -- the rider's own, kind
     * street, with no location -- because a name is often all somebody has for
     * the bank behind the supermarket.
     *
     * Public because a train needs the same answer before any of its segments
     * has become a claim, and two copies of this rule would be two chances for
     * a train and its own clips to end up at different places.
     *
     * [here] is the rider's own coarse-location geohash, when a caller has one
     * ([NewClipRequest.here]). A brand-new spot of the rider's own is stamped
     * with it on the spot -- the missing half of the map-of-your-tricks fix
     * (bug sweep 2026-09-15, §1): without a coordinate [dev.forgesworn.skative.core.TricksMap]
     * has nothing to draw a pin at, no matter how many clips land on the spot.
     * A rider-created spot this resolves to that has *no* coordinate yet is
     * stamped the same way -- the back-fill (§2): the rider is standing there
     * again, right now, which is the one moment this app can put that right
     * without guessing. Only on this resolution, never in the background: a
     * spot the rider is not currently at keeps whatever it already has, wrong
     * or absent, until the next time they tag a clip there.
     */
    suspend fun spotIdFor(spotId: String?, spotName: String?, here: String? = null): String? {
        // The phone's fix, never finer than a district once it is in a row (§4).
        @Suppress("NAME_SHADOWING") val here = DeviceCell.storable(here)
        val byId = spotId?.takeIf { it.isNotBlank() }?.let { db.spotDao().byId(it) }
        if (byId != null) {
            backfillIfBare(byId, here)
            return byId.id
        }
        val name = spotName?.takeIf { it.isNotBlank() } ?: return null
        val byName = db.spotDao().byName(name)
        if (byName != null) {
            backfillIfBare(byName, here)
            return byName.id
        }
        val hash = here?.takeIf { it.isNotBlank() }
        val id = UUID.randomUUID().toString()
        db.spotDao().upsert(
            Spot(
                id = id,
                name = name,
                geohash = hash,
                // Spots.kt:486 derives it the same way: every character of a
                // geohash narrows the cell, so the length is the precision.
                precision = hash?.length ?: 0,
                kind = "street",
                source = SpotVocabulary.SOURCE_USER,
            ).toEntity(),
        )
        return id
    }

    /**
     * Stamps a coordinate onto a rider's own spot that has never had one.
     *
     * Guarded to the rider's own spots: a directory row (§12's OSM seed) has
     * a coordinate that means something -- the park's real location -- and a
     * rider standing somewhere else when they happen to tag it must never
     * overwrite that with where *they* are.
     */
    private suspend fun backfillIfBare(spot: SpotEntity, here: String?) {
        if (spot.source != SpotVocabulary.SOURCE_USER) return
        if (!spot.geohash.isNullOrBlank()) return
        val hash = DeviceCell.storable(here) ?: return
        db.spotDao().upsert(spot.copy(geohash = hash, precision = hash.length))
    }

    /**
     * Saves an edit to a claim: the tags, the caption, the spot consent.
     *
     * A targeted update rather than a write of the whole row, because the row
     * knows things the domain [Claim] does not -- what was published, where
     * the blob went, which key opens it -- and a rider re-tagging a clip has
     * said nothing about any of that. Writing the row back from the domain
     * type blanked it, which is how an unpublish lost the ability to name its
     * own video.
     */
    suspend fun updateClaim(claim: Claim) {
        val row = claim.toEntity()
        val before = db.claimDao().byId(row.id)?.claim
        db.claimDao().updateTags(
            id = row.id,
            trickId = row.trickId,
            contextId = row.contextId,
            modifierIds = row.modifierIds,
            variantKey = row.variantKey,
            label = row.label,
            outcome = row.outcome,
            caption = row.caption,
            spotId = row.spotId,
            filmedByPubkey = row.filmedByPubkey,
            showSpotPublicly = row.showSpotPublicly,
            notForU18 = row.notForU18,
            postToNostrFeed = row.postToNostrFeed,
            brandIds = row.brandIds,
        )
        // §35 session 3: "Mark as landed" is a re-tag through this same path,
        // and it clears the trick's "working on" mark exactly as landing it
        // fresh does.
        if (claim.outcome == Outcome.LANDED) clearGoal(claim.sport, claim.trickId, claim.contextId)
        // Only a claim that has just become landed (or moved to another
        // variant while landed): a caption edit on a claim that was already
        // landed is not news, and an edit to a claim that has since been
        // deleted is nothing at all.
        if (claim.outcome == Outcome.LANDED &&
            before != null && (before.outcome != Outcome.LANDED.name || before.variantKey != row.variantKey)
        ) {
            notifyLanded(claim.sport, claim.trickId, claim.contextId, row.modifierIds.split(',').filter { it.isNotBlank() })
        }
    }

    private suspend fun notifyLanded(sport: Sport, trickId: String, contextId: String, modifierIds: List<String>) {
        try {
            onLanded(sport, trickId, contextId, modifierIds.distinct().sorted())
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The clip is saved; a friend not hearing about it is not a reason to say it failed.
        }
    }

    /**
     * Assigns, changes or removes the spot on one claim (§20c).
     *
     * The same resolution the add-clip flow uses -- a spot picked in the
     * directory as it is, a name typed free-hand becoming a spot of the
     * rider's own -- so a clip placed afterwards lands on exactly the pin it
     * would have landed on had the rider known the park's name at the time.
     * Both null takes the clip off the map, which is a real answer: a rider
     * who tagged the wrong park should be able to say so.
     *
     * Returns the spot id the claim now carries. In a transaction because a
     * name that has to become a spot is two writes, and a crash between them
     * would leave a claim pointing at a spot row that was never made.
     *
     * [here] carries the same stamp/back-fill benefit [spotIdFor] gives the
     * add-clip flow: a re-tag is a tag, and a rider standing at their own bare
     * spot when they fix its name is the same "next tag at it" moment §2 of
     * the bug sweep (2026-09-15) rules on.
     */
    suspend fun setClaimSpot(claimId: String, spotId: String?, spotName: String?, here: String? = null): String? =
        db.withTransaction {
            // The fallback matters: a spot id already on the claim whose
            // directory row has gone -- a seed rolled back, a record deleted
            // -- is kept rather than quietly dropped. "No spot" is something
            // the rider says, not something a missing row decides for them.
            val resolved = spotIdFor(spotId, spotName, here) ?: spotId?.takeIf { it.isNotBlank() }
            db.claimDao().updateSpot(claimId, resolved)
            resolved
        }

    suspend fun updateClip(clip: Clip) {
        db.clipDao().update(clip.toEntity())
    }

    /**
     * Deletes the claim, and everything that existed only to hold it up.
     *
     * The claim's queued network work goes with it, in the same transaction: a
     * publish job for a claim that no longer exists can only fail, and the
     * failure would show on a screen the rider has already left. Asking the
     * relays to drop what was already published is a separate job that
     * [dev.forgesworn.skative.social.Publisher.deleteClaim] queues afterwards,
     * carrying what it needs in its own payload.
     *
     * Then the rows that were only ever scaffolding for it, in order:
     *
     * - the **clip** and its files, when no other claim uses them;
     * - the **source video** behind that clip, when nothing is left cut from
     *   it -- unless it is a roll, because a roll is the rider's own footage
     *   and the "Your rolls" shelf is where they keep it, claim or no claim;
     * - the **session**, when that was its last claim. A session is a grouping
     *   rather than a thing anybody made, and an emptied one is a dated
     *   heading on the scrapbook that nothing will ever fill again;
     * - the **offer** the claim was made by accepting, back to DECLINED with
     *   its claim id and its content key cleared. Not a fourth state, because
     *   the rider deleting the clip is the same outcome as never having taken
     *   it: no claim, and this device no longer holding what opens the blob.
     *   Left as it was, the row pointed at a claim that is gone and kept the
     *   key for a clip nothing renders.
     *
     * The publication columns live on the claim row, so they go with it. Vouch
     * rows are left alone: they are somebody's word about something that did
     * happen, and nothing renders them once the claim they name is gone.
     */
    suspend fun deleteClaim(claimId: String, inSameTransaction: suspend () -> Unit = {}) {
        val orphan = db.withTransaction {
            val detail = db.claimDao().byId(claimId) ?: return@withTransaction null
            val clipId = detail.claim.clipId
            val sessionId = detail.claim.sessionId
            db.claimDao().delete(claimId)
            // Remembered, so a merge restore of an older backup does not
            // bring it back with its stale "published" state.
            db.deletedClaimDao().upsert(dev.forgesworn.skative.data.db.DeletedClaimEntity(claimId, System.currentTimeMillis()))
            db.deletedClaimDao().trim()
            // Withdrawals stay, and any that gave up are tried again: they may
            // hold the only copy of an older blob's handle (review 0.5.2, M11).
            db.outboxDao().deleteAllButWithdrawalsForClaim(claimId)
            db.outboxDao().reviveWithdrawalsForClaim(claimId, System.currentTimeMillis())
            // The caller's own withdrawal, queued in the same transaction, so
            // a process death between the two cannot leave a deleted claim
            // with nothing queued to take it off the relays.
            inSameTransaction()
            // A train segment pointing at a claim that is gone would have the
            // train view saying "in your bag" about a clip that is not (§15).
            db.trainSegmentDao().clearClaim(claimId)
            // Likewise a line's trick (§25o): outstanding again, so a Retry can cut it.
            db.lineSegmentDao().clearClaim(claimId)
            // A move of a game of SKATE goes with its clip, but only if it
            // never went out (§19). Deleting the claim cancels the job that
            // would have delivered it, so the row left behind was a move this
            // phone counted and the opponent would never receive: one side
            // showing "their turn" and the other "your turn", with no forfeit
            // in §19 to break it. A delivered move stays -- the opponent has
            // it, and both phones must go on reading the same game.
            db.gameMoveDao().byClaim(claimId)?.let { move ->
                if (detail.claim.publishedAt == null) {
                    db.gameMoveDao().delete(move.gameId, move.claimAddress)
                }
            }
            db.clipOfferDao().byClaim(claimId).forEach { offer ->
                offer.stickerPath?.let { path -> runCatching { File(path).delete() } }
                db.clipOfferDao().setState(offer.id, ClipOfferState.DECLINED.name, null, null)
                db.clipOfferDao().setStickerPath(offer.id, null)
            }
            // A train is filed under its session too (§15): the heading stays
            // while either kind of thing is still under it, which is the same
            // test SessionMove applies when it tidies the session a clip left.
            val sessionEmpty = db.claimDao().countInSession(sessionId) == 0 &&
                db.trainDao().countInSession(sessionId) == 0 &&
                db.lineDao().countInSession(sessionId) == 0
            if (sessionEmpty) db.sessionDao().delete(sessionId)
            val remaining = db.claimDao().forClip(clipId)
            if (remaining.isEmpty()) {
                val clip = db.clipDao().byId(clipId)?.toDomain()
                val sourceId = clip?.sourceVideoId
                db.clipDao().delete(clipId)
                if (sourceId != null && db.clipDao().countForSource(sourceId) == 0) {
                    val source = db.sourceVideoDao().byId(sourceId)
                    // A roll stays: it is footage the rider kept, and the shelf
                    // is theirs to clear. An import was only ever registered so
                    // that this clip had something to be cut from.
                    // A line or a train that names it keeps it too: it is
                    // still to be finished or shared from that video.
                    if (source != null && source.origin != SourceOrigin.ROLL && !namedByLineOrTrain(sourceId)) {
                        db.sourceVideoDao().delete(sourceId)
                    }
                }
                clip
            } else {
                null
            }
        }
        orphan?.let { clip ->
            // §25m: first, because a whole-take clip's file is also the take
            // the "Your rolls" shelf offers, and [deleteClipFiles] would take
            // the rider's saved take off the shelf along with the one claim
            // that happened to be cut from it. Once it has moved, the delete
            // below finds no video file and takes only the thumbnail and the
            // sticker, which belong to the clip alone.
            reclaimTake(clip)
            deleteClipFiles(clip)
        }
    }

    /**
     * Gives a deleted clip's file back to the rolls shelf as a take, when a
     * source video row still points at it (§25m).
     *
     * Only ever the whole-take case: a clip trimmed out of a take is its own
     * file and its source points somewhere else, so nothing here touches it.
     * The row follows the file, and from then on it is the take sweep's --
     * nothing is cut from it any more, so it goes in a few days unless the
     * rider comes back for it.
     */
    private suspend fun reclaimTake(clip: Clip) {
        val takeFor = takeFileFor ?: return
        val source = db.sourceVideoDao().byId(clip.sourceVideoId) ?: return
        if (source.origin != SourceOrigin.ROLL) return
        val clipFile = File(clip.filePath)
        if (TakeChoice.fileAt(source.contentUri)?.absolutePath != clipFile.absolutePath) return
        val take = takeFor(source.id)
        val moved = runCatching { TakeChoice.reclaim(clipFile, take) }.getOrDefault(false)
        db.sourceVideoDao().setContentUri(source.id, if (moved) TakeChoice.uriOf(take) else null)
    }

    /**
     * Clears out source rows that no longer stand for anything (§16).
     *
     * Two kinds, and they are dead for different reasons. An **import** is
     * registered only alongside the clip cut from it, so one with no clips is
     * the leftovers of a delete from before [deleteClaim] tidied up after
     * itself. A **roll** is the rider's own library and stays as long as its
     * file does -- but the file lives in the phone's gallery, where the rider
     * can delete it from another app entirely, and the row left behind puts a
     * broken tile on the "Your rolls" shelf that no amount of tapping will
     * open.
     *
     * [stillThere] is passed in rather than resolved here so the rule can be
     * exercised without a ContentResolver;
     * [dev.forgesworn.skative.media.roll.RollLibrary.stillThere] is what the
     * app hands it. It is asked only about rolls with no clips: a source with
     * clips is never touched, because `clips` cascades on `source_videos` and
     * deleting the parent would take the rider's trimmed clips -- and their
     * claims' video -- with it.
     *
     * A source that a line or a train names is never dead, whatever its clips
     * say: it is registered before the first cut, so "no clips" can mean "not cut
     * yet", and the line or train cannot be finished or shared without the row.
     *
     * Returns how many rows went, so a caller can say so.
     */
    suspend fun removeDeadSources(stillThere: (String?) -> Boolean = { true }): Int {
        val named = db.lineDao().sourceVideoIds().toSet() + db.trainDao().sourceVideoIds()
        val candidates = db.sourceVideoDao().withoutClips().filter { it.id !in named }
        val dead = candidates.filter { it.origin != SourceOrigin.ROLL || !stillThere(it.contentUri) }
        dead.forEach { db.sourceVideoDao().delete(it.id) }
        return dead.size
    }

    /**
     * Takes a roll off the "Your rolls" shelf, at the rider's own tap (§35
     * session 3, review).
     *
     * Only ever a source with no clips: the same guard [removeDeadSources]
     * keeps, for the reason its own note gives -- `clips` cascades on
     * `source_videos`, and a claim's own clip going with it is not what
     * "remove this roll" asked for. The footage is the rider's gallery file
     * and is never touched; this only forgets the scrapbook's own row.
     * Returns whether it actually removed anything, so a caller can tell a
     * stale tap (the roll gained a clip while the confirmation was open)
     * from an ordinary success.
     */
    suspend fun removeRoll(sourceId: String): Boolean = db.withTransaction {
        // The check and the delete have to be one unit (review 2026-09-23):
        // a clip cut from this exact roll between the two, on another
        // coroutine, must not be able to slip a source out from under it.
        if (db.sourceVideoDao().byId(sourceId) == null) return@withTransaction false
        if (db.clipDao().countForSource(sourceId) > 0) return@withTransaction false
        // A line or a train waiting for its first cut has no clips yet either.
        if (namedByLineOrTrain(sourceId)) return@withTransaction false
        db.sourceVideoDao().delete(sourceId)
        true
    }

    private suspend fun namedByLineOrTrain(sourceId: String): Boolean =
        sourceId in db.lineDao().sourceVideoIds() || sourceId in db.trainDao().sourceVideoIds()

    /**
     * The session a performance at [performedAt] belongs to, creating one if
     * there is nothing within the window (decisions-v0.2 §3).
     *
     * Public because a train needs a session before any of its segments have
     * become claims -- the train view groups by it, and asking for it here
     * rather than inventing a second grouping is what keeps a train's clips in
     * the same session as everything else filmed that afternoon.
     */
    suspend fun sessionFor(
        performedAt: Long,
        spotName: String?,
        spotId: String?,
        now: Long = System.currentTimeMillis(),
    ): String = db.withTransaction { assignSession(performedAt, spotName, spotId, now) }

    private suspend fun assignSession(
        performedAt: Long,
        spotName: String?,
        spotId: String?,
        now: Long,
    ): String {
        val date = SessionGrouper.localDate(performedAt)
        val sameDay = db.sessionDao().onDate(date)
        val captureTimes = if (sameDay.isEmpty()) {
            emptyList()
        } else {
            db.sessionDao().captureTimes(sameDay.map { it.id })
        }
        val windows = sameDay.map { session ->
            SessionWindow(
                sessionId = session.id,
                date = session.date,
                captureTimes = captureTimes.filter { it.sessionId == session.id }.map { it.capturedAt },
                createdAt = session.createdAt,
            )
        }
        val joined = SessionGrouper.assign(performedAt, windows)
        if (joined != null) {
            val session = sameDay.first { it.id == joined }
            if (session.spotName == null && spotName != null) {
                db.sessionDao().upsert(session.copy(spotName = spotName, spotId = spotId))
            }
            return joined
        }
        val session = Session(
            id = UUID.randomUUID().toString(),
            date = date,
            spotId = spotId,
            spotName = spotName,
            createdAt = now,
        )
        db.sessionDao().upsert(session.toEntity())
        return session.id
    }

    /**
     * The sessions a clip filmed at [performedAt] could plausibly be moved
     * into: the day it was filmed and the day either side (§3).
     *
     * A day either side rather than the same day only, because a session that
     * starts at ten at night ends on tomorrow's date, and that is exactly the
     * session a clip at 00:30 is most likely to belong to. Wider than that and
     * the list stops being a list of *this* session's neighbours.
     */
    suspend fun sessionsAround(performedAt: Long): List<Session> {
        val day = 24L * 60 * 60 * 1000
        val dates = listOf(performedAt - day, performedAt, performedAt + day)
            .map { SessionGrouper.localDate(it) }
            .distinct()
        return db.sessionDao().onDates(dates).map { it.toDomain() }
    }

    /** How many claims a session holds, for the "move to another session" sheet. */
    suspend fun claimCountInSession(sessionId: String): Int = db.claimDao().countInSession(sessionId)

    /**
     * Moves one claim into another session, or out into a new one of its own
     * (decisions-v0.2 §3: sessions are editable).
     *
     * Grouping by time is a guess, and it is wrong often enough to matter: two
     * evenings at the same park run together, or a clip filmed on the way home
     * is counted as part of the session. Neither was something the rider could
     * argue with, and a session is what the timeline draws.
     *
     * A null [targetSessionId] means "start a new one", built from the claim's
     * own date and the spot it names -- what the grouper would have produced
     * had this clip arrived alone. What happens to the session the claim
     * leaves is [SessionMove]'s decision, which is the part worth reasoning
     * about on its own. Returns the session the claim ended up in, or null if
     * there is no such claim or no such target.
     */
    suspend fun moveClaimToSession(
        claimId: String,
        targetSessionId: String?,
        now: Long = System.currentTimeMillis(),
    ): String? = db.withTransaction {
        val claim = db.claimDao().byId(claimId)?.claim ?: return@withTransaction null
        val from = claim.sessionId
        val plan = SessionMove.plan(
            currentSessionId = from,
            targetSessionId = targetSessionId,
            targetExists = targetSessionId == null || db.sessionDao().byId(targetSessionId) != null,
            claimsInCurrentSession = db.claimDao().countInSession(from),
            // A line is filed under its session like a train is (§25o).
            trainsInCurrentSession = db.trainDao().countInSession(from) + db.lineDao().countInSession(from),
        )
        when (plan) {
            SessionMove.Plan.AlreadyThere -> from
            SessionMove.Plan.NoSuchSession -> null
            is SessionMove.Plan.Move -> {
                val to = plan.targetSessionId ?: newSessionFor(claim.performedAt, claim.spotId, from, now)
                // A targeted UPDATE: a claim row replaced wholesale would take
                // its publication row and its vouches down with it.
                db.claimDao().setSessionId(claimId, to)
                plan.emptiedSessionId?.let { emptied ->
                    db.sessionAttendeeDao().deleteForSession(emptied)
                    db.sessionDao().delete(emptied)
                }
                to
            }
        }
    }

    /** The session a clip pulled out on its own lands in. */
    private suspend fun newSessionFor(
        performedAt: Long,
        spotId: String?,
        previousSessionId: String,
        now: Long,
    ): String {
        val previous = db.sessionDao().byId(previousSessionId)
        val session = Session(
            id = UUID.randomUUID().toString(),
            date = SessionGrouper.localDate(performedAt),
            spotId = spotId ?: previous?.spotId,
            spotName = previous?.spotName,
            createdAt = now,
        )
        db.sessionDao().upsert(session.toEntity())
        return session.id
    }

    /** The base tricks the rider has marked as "working on" (trick detail's toggle, the bag's Working on section). */
    fun observeGoals(sport: Sport): Flow<List<TrickGoal>> =
        db.trickGoalDao().observeBySport(sport.id).map { rows -> rows.map { it.toGoal() } }

    suspend fun setGoal(
        sport: Sport,
        trickId: String,
        contextId: String,
        now: Long = System.currentTimeMillis(),
    ) {
        if (db.trickGoalDao().find(sport.id, trickId, contextId) != null) return
        db.trickGoalDao().upsert(
            TrickGoalEntity(
                id = UUID.randomUUID().toString(),
                sport = sport.id,
                trickId = trickId,
                contextId = contextId,
                createdAt = now,
            ),
        )
    }

    suspend fun clearGoal(sport: Sport, trickId: String, contextId: String) {
        db.trickGoalDao().find(sport.id, trickId, contextId)?.let { db.trickGoalDao().delete(it.id) }
    }

    private fun TrickGoalEntity.toGoal(): TrickGoal = TrickGoal(
        id = id,
        sport = Sport.fromId(sport),
        trickId = trickId,
        contextId = contextId,
        createdAt = createdAt,
    )

    private companion object {
        /** Enough rolls for a shelf; the rest are in the gallery. */
        const val ROLL_SHELF_LIMIT = 12
    }

    /**
     * One row and its media, or null if this build cannot read the claim.
     *
     * Nullable, and every list here uses `mapNotNull`, because a single row
     * naming a sport this build has never heard of -- out of a hand-edited zip
     * -- used to throw on every read of the whole table and leave the rider
     * with a Bag that would not open and no way to remove the row.
     */
    private fun ClaimWithMedia.toDetailOrNull(): ClaimDetail? {
        val readable = claim.toDomainOrNull() ?: return null
        return ClaimDetail(
            claim = readable,
            clip = clip?.clip?.toDomain(),
            source = clip?.source?.toDomain(),
            session = session?.toDomain(),
            spot = spot?.toDomain(),
        )
    }
}

/** One take waiting in To sort (decisions-v0.2 §38b), and the roll it was kept in. */
data class QuickKeepRow(val source: SourceVideo, val rollId: String)
